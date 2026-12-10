package com.tplus.integration.shenya.batch.service;

import com.tplus.integration.shenya.batch.model.BatchPushResult;
import com.tplus.integration.shenya.batch.model.BatchRow;
import com.tplus.integration.shenya.batch.repository.BatchPushLogRepository;
import com.tplus.integration.shenya.config.ShenyaProperties;
import com.tplus.integration.shenya.entity.WeighRecord;
import com.tplus.integration.shenya.repository.WeighRecordRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 批次单定时生成
 * <p>
 * 每天10:00扫描尚未推送的批号，逐个判断批次是否完成:
 * 进货单头数 = 销货单头数 + 调拨单头数。
 * 只有完成的批次才执行生成(以及 auto-push=true 时的推送)；
 * 销货/调拨头数取数不完整时不判完成，避免提前出单。
 * 待检批号超过单次上限时按游标轮转，不会只查最新的一批。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BatchScheduler {

    private final BatchVoucherService voucherService;
    private final WeighRecordRepository weighRecordRepository;
    private final BatchPushLogRepository pushLogRepository;
    private final ShenyaProperties properties;
    private final AtomicBoolean running = new AtomicBoolean(false);
    /** 上次检查到的批号，下一轮从它之后继续，避免待检批号超过单次上限时只查最新的一批 */
    private volatile String cursorBatchNo;

    @Scheduled(cron = "${shenya.batch.cron:0 0 10 * * ?}")
    public void scheduledGenerate() {        ShenyaProperties.Batch config = properties.getBatch();
        if (!config.isEnabled()) {
            return;
        }
        if (!running.compareAndSet(false, true)) {
            log.warn("上一轮批次生成尚未结束，本次跳过");
            return;
        }
        try {
            LocalDate today = LocalDate.now();
            int lookbackDays = Math.max(1, config.getCompletionLookbackDays());
            int maxBatches = Math.max(1, config.getCompletionMaxBatches());
            LocalDate since = today.minusDays(lookbackDays);
            Set<String> pushed = new HashSet<String>(pushLogRepository.findSuccessBatchNos());

            List<String> pending = new ArrayList<String>();
            for (Object[] row : weighRecordRepository.summarizeByBatch()) {
                String batchNo = row[0] == null ? "" : String.valueOf(row[0]).trim();
                if (batchNo.isEmpty() || pushed.contains(batchNo)) {
                    continue;
                }
                LocalDateTime lastWeigh = toDateTime(row[3]);
                if (lastWeigh != null && lastWeigh.toLocalDate().isBefore(since)) {
                    continue;
                }
                pending.add(batchNo);
            }
            List<String> candidates = rotate(pending, maxBatches);

            log.info("========== 批次完成检查开始 {} ==========", today);
            log.info("待检批次: {}个(回看{}天，已推送跳过{}个)，本轮检查{}个",
                    pending.size(), lookbackDays, pushed.size(), candidates.size());
            if (candidates.isEmpty()) {
                log.info("没有待检查的批次");
                return;
            }
            cursorBatchNo = candidates.get(candidates.size() - 1);

            // auto-push 关闭时只需判完成，跳过产成品入库取数以减少调用；
            // 开启自动推送则必须取全量数据，避免推送缺列的单据。
            List<BatchRow> rows = config.isAutoPush()
                    ? voucherService.buildBatchRows(candidates, today, false)
                    : voucherService.buildBatchRowsForCompletionCheck(candidates, today, false);
            List<BatchRow> completed = new ArrayList<BatchRow>();
            for (BatchRow row : rows) {
                if (Boolean.TRUE.equals(row.getCompleted())) {
                    completed.add(row);
                }
                log.debug("批次{}: 批号={}, {}",
                        Boolean.TRUE.equals(row.getCompleted()) ? "已完成" : "未完成",
                        row.getBatchNo(), row.getCompletionMessage());
            }
            log.info("本轮完成 {}/{}，逐批明细见上方汇总表", completed.size(), rows.size());

            cleanupOrphans(rows, config);

            if (config.isAutoPush() && !completed.isEmpty()) {
                BatchPushResult result = voucherService.pushRows(completed, today, false);
                log.info("批次单自动推送完成: 总数={}, 成功={}, 失败={}, 跳过={}",
                        result.getTotal(), result.getSuccess(), result.getFailed(), result.getSkipped());
            } else if (!config.isAutoPush()) {
                log.info("批次检查完成: 候选={}, 完成={}, auto-push=false 未写T+",
                        rows.size(), completed.size());
            }
        } catch (Exception e) {
            log.error("批次完成检查异常: {}", e.getMessage(), e);
        } finally {
            running.set(false);
            log.info("========== 批次完成检查结束 ==========");
        }
    }

    public boolean isRunning() {
        return running.get();
    }

    /**
     * 从上次检查位置之后取最多 max 个批号，不足时绕回开头，保证待检批号多时也能轮转检查。
     */
    private List<String> rotate(List<String> pending, int max) {
        List<String> result = new ArrayList<String>();
        if (pending.isEmpty()) {
            return result;
        }
        int start = 0;
        if (cursorBatchNo != null) {
            int index = pending.indexOf(cursorBatchNo);
            if (index >= 0) {
                start = (index + 1) % pending.size();
            }
        }
        int take = Math.min(max, pending.size());
        for (int i = 0; i < take; i++) {
            result.add(pending.get((start + i) % pending.size()));
        }
        return result;
    }

    /**
     * 清除"进货单里找不到"的称重数据:
     * 进货单取数可靠且确认未匹配到该批号，且称重记录入库已满宽限天数 -> 删除该批号全部称重记录。
     * 取数失败/超预算(purchaseReliable=false)时本轮不清理，避免误删。
     */
    private void cleanupOrphans(List<BatchRow> rows, ShenyaProperties.Batch config) {
        if (!config.isOrphanCleanupEnabled()) {
            return;
        }
        int graceDays = Math.max(1, config.getOrphanCleanupGraceDays());
        LocalDateTime threshold = LocalDateTime.now().minusDays(graceDays);
        List<String> removed = new ArrayList<String>();
        for (BatchRow row : rows) {
            if (!Boolean.TRUE.equals(row.getPurchaseReliable())
                    || Boolean.TRUE.equals(row.getPurchaseMatched())) {
                continue;
            }
            String batchNo = row.getBatchNo();
            if (batchNo == null || batchNo.trim().isEmpty()) {
                continue;
            }
            List<WeighRecord> records = weighRecordRepository.findByBatchNoOrderByWeighTimeAsc(batchNo);
            if (records.isEmpty()) {
                continue;
            }
            LocalDateTime latestReceived = null;
            LocalDateTime firstWeigh = null;
            LocalDateTime lastWeigh = null;
            BigDecimal netWeight = BigDecimal.ZERO;
            String plateNo = null;
            for (WeighRecord record : records) {
                LocalDateTime received = record.getReceivedAt() != null
                        ? record.getReceivedAt() : record.getWeighTime();
                if (received != null && (latestReceived == null || received.isAfter(latestReceived))) {
                    latestReceived = received;
                }
                if (record.getWeighTime() != null) {
                    if (firstWeigh == null || record.getWeighTime().isBefore(firstWeigh)) {
                        firstWeigh = record.getWeighTime();
                    }
                    if (lastWeigh == null || record.getWeighTime().isAfter(lastWeigh)) {
                        lastWeigh = record.getWeighTime();
                    }
                }
                if (record.getNetWeight() != null) {
                    netWeight = netWeight.add(record.getNetWeight());
                }
                if (record.getPlateNo() != null && !record.getPlateNo().trim().isEmpty()) {
                    plateNo = record.getPlateNo().trim();
                }
            }
            if (latestReceived == null || !latestReceived.isBefore(threshold)) {
                continue;
            }
            log.warn("清除进货单找不到的称重批号: 批号={}, 记录数={}, 车牌={}, 净重={}, 过磅={}~{}, 最后入库={}",
                    batchNo, records.size(), plateNo, netWeight, firstWeigh, lastWeigh, latestReceived);
            weighRecordRepository.deleteByBatchNo(batchNo);
            removed.add(batchNo);
        }
        if (!removed.isEmpty()) {
            log.warn("本轮清除无进货单匹配的称重批号 {} 个: {}（请核对是否批号录错，重录后需重新补进货单）",
                    removed.size(), removed);
        }
    }

    private static LocalDateTime toDateTime(Object value) {
        if (value instanceof LocalDateTime) {
            return (LocalDateTime) value;
        }
        if (value instanceof Timestamp) {
            return ((Timestamp) value).toLocalDateTime();
        }
        if (value instanceof Date) {
            return new Timestamp(((Date) value).getTime()).toLocalDateTime();
        }
        return null;
    }
}
