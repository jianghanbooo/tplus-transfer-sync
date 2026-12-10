package com.tplus.integration.shenya.batch.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tplus.integration.client.TplusTransferClient;
import com.tplus.integration.shenya.batch.BatchFieldCodes;
import com.tplus.integration.shenya.batch.entity.BatchManualEntry;
import com.tplus.integration.shenya.batch.entity.BatchPushLog;
import com.tplus.integration.shenya.batch.model.BatchData;
import com.tplus.integration.shenya.batch.model.BatchPushResult;
import com.tplus.integration.shenya.batch.model.BatchRow;
import com.tplus.integration.shenya.batch.repository.BatchManualEntryRepository;
import com.tplus.integration.shenya.batch.repository.BatchPushLogRepository;
import com.tplus.integration.shenya.config.ShenyaProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 批次单生成与推送
 * <p>
 * 一个批号生成一张TOPVchPCC批次单，表头单据日期=生成日期，
 * 明细一行35个字段。已成功推送的批号默认跳过。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BatchVoucherService {

    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter CODE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final String STATUS_SUCCESS = "SUCCESS";
    private static final String STATUS_FAILED = "FAILED";

    private final BatchAggregationService aggregationService;
    private final BatchTplusEnrichmentService enrichmentService;
    private final BatchFormulaCalculator calculator;
    private final BatchManualEntryRepository manualRepository;
    private final BatchPushLogRepository pushLogRepository;
    private final TplusTransferClient tplusClient;
    private final ShenyaProperties properties;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * 生成指定日期的批次行(含T+取数、补录、公式)
     */
    public List<BatchRow> buildRows(LocalDate bizDate) {
        return buildRows(bizDate, null, null, false);
    }

    /**
     * 生成批次行，可手工覆盖 T+ 取数日期范围(补历史批次/测试用)；
     * 为空则由批号推断(批号含yyyyMM取该月，否则取称重日期并按配置前后扩展)
     */
    public List<BatchRow> buildRows(LocalDate bizDate, LocalDate queryFrom, LocalDate queryTo) {
        return buildRows(bizDate, queryFrom, queryTo, false);
    }

    /**
     * @param refresh true=忽略取数缓存，强制重查T+
     */
    public List<BatchRow> buildRows(LocalDate bizDate, LocalDate queryFrom, LocalDate queryTo,
                                    boolean refresh) {
        List<BatchData> batches = aggregationService.aggregate(bizDate);
        if (batches.isEmpty()) {
            return new ArrayList<BatchRow>();
        }

        enrichmentService.enrich(batches, queryFrom, queryTo, refresh);

        Map<String, BatchManualEntry> manual = new HashMap<String, BatchManualEntry>();
        for (BatchManualEntry entry : manualRepository.findAll()) {
            manual.put(entry.getBatchNo(), entry);
        }

        List<BatchRow> rows = new ArrayList<BatchRow>();
        for (BatchData data : batches) {
            BatchRow row = calculator.calculate(data, manual.get(data.getBatchNo()));
            row.getWarnings().addAll(data.getNotes());
            applyPushStatus(row, bizDate);
            applyCompletion(row, data);
            rows.add(row);
        }
        logSummary("批次取数汇总 " + bizDate, rows);
        return rows;
    }

    private void applyPushStatus(BatchRow row, LocalDate bizDate) {
        Optional<BatchPushLog> success = pushLogRepository
                .findTopByBatchNoAndBizDateAndStatusOrderByIdDesc(row.getBatchNo(), bizDate, STATUS_SUCCESS);
        if (success.isPresent()) {
            row.setPushStatus(STATUS_SUCCESS);
            row.setPushedVoucherCode(success.get().getVoucherCode());
            row.setPushMessage(success.get().getMessage());
            return;
        }
        List<BatchPushLog> logs = pushLogRepository.findByBizDateOrderByIdAsc(bizDate);
        for (int i = logs.size() - 1; i >= 0; i--) {
            BatchPushLog log = logs.get(i);
            if (log.getBatchNo() != null && log.getBatchNo().equals(row.getBatchNo())) {
                row.setPushStatus(log.getStatus());
                row.setPushMessage(log.getMessage());
                break;
            }
        }
    }

    /**
     * 按批号回填推送状态(不限生成日期，批号是唯一业务键)
     */
    private void applyBatchPushStatus(BatchRow row) {
        Optional<BatchPushLog> success = pushLogRepository
                .findTopByBatchNoAndStatusOrderByIdDesc(row.getBatchNo(), STATUS_SUCCESS);
        if (success.isPresent()) {
            row.setPushStatus(STATUS_SUCCESS);
            row.setPushedVoucherCode(success.get().getVoucherCode());
            row.setPushMessage(success.get().getMessage());
            return;
        }
        Optional<BatchPushLog> latest = pushLogRepository
                .findTopByBatchNoOrderByIdDesc(row.getBatchNo());
        if (latest.isPresent()) {
            row.setPushStatus(latest.get().getStatus());
            row.setPushMessage(latest.get().getMessage());
        }
    }

    /**
     * 批次完成判断: 进货单头数 = 销货单头数 + 调拨单头数。
     * 销货/调拨头数取数不完整时一律视为未完成，避免提前生成单据。
     */
    private void applyCompletion(BatchRow row, BatchData data) {
        BigDecimal purchaseHeads = data.getHeads();
        BigDecimal saleHeads = data.getSaleHeads() == null ? BigDecimal.ZERO : data.getSaleHeads();
        BigDecimal transferHeads = data.getTransferHeads() == null
                ? BigDecimal.ZERO : data.getTransferHeads();

        row.setPurchaseHeads(purchaseHeads);
        row.setPurchaseMatched(data.isPurchaseMatched());
        row.setPurchaseReliable(data.isPurchaseReliable());
        row.setSaleHeads(data.getSaleHeads());
        row.setTransferHeads(data.getTransferHeads());

        boolean reliable = data.isSaleHeadsReliable() && data.isTransferReliable();
        boolean complete = purchaseHeads != null
                && purchaseHeads.compareTo(BigDecimal.ZERO) > 0
                && reliable
                && purchaseHeads.compareTo(saleHeads.add(transferHeads)) == 0;
        row.setCompleted(complete);

        StringBuilder message = new StringBuilder();
        if (purchaseHeads == null) {
            message.append("未完成: 进货头数为空");
        } else {
            message.append("进货").append(plain(purchaseHeads)).append("头 = 销货")
                    .append(plain(saleHeads)).append("头 + 调拨")
                    .append(plain(transferHeads)).append("头");
            if (!complete && reliable && purchaseHeads.compareTo(BigDecimal.ZERO) > 0) {
                message.append("，差").append(plain(purchaseHeads.subtract(saleHeads).subtract(transferHeads)))
                        .append("头");
            }
            message.insert(0, complete ? "已完成: " : "未完成: ");
        }
        if (!data.isSaleHeadsReliable()) {
            message.append("；销货头数取数不完整");
        }
        if (!data.isTransferReliable()) {
            message.append("；调拨单取数不完整");
        }
        if (!complete) {
            if (saleHeads.compareTo(BigDecimal.ZERO) == 0) {
                if (data.getSaleMatchedRows() > 0) {
                    message.append("；销货命中").append(data.getSaleMatchedRows())
                            .append("行但折不出头数(")
                            .append(data.getSaleUnitSample() == null ? "单位未知" : data.getSaleUnitSample())
                            .append(")");
                } else {
                    message.append("；销货窗口内未命中该批号明细");
                }
            }
            if (transferHeads.compareTo(BigDecimal.ZERO) == 0) {
                if (data.getTransferMatchedRows() > 0) {
                    message.append("；调拨命中").append(data.getTransferMatchedRows())
                            .append("行但折不出头数(")
                            .append(data.getTransferUnitSample() == null ? "单位未知" : data.getTransferUnitSample())
                            .append(")");
                } else {
                    message.append("；调拨窗口内未命中该批号明细");
                }
            }
        }
        row.setCompletionMessage(message.toString());
        if (!complete) {
            row.getWarnings().add(message.toString());
        }
    }

    private static String plain(BigDecimal value) {
        return value == null ? "" : value.stripTrailingZeros().toPlainString();
    }

    /** 批号以 yyyyMM 开头时返回该月1号，用于限制单批号检索窗口的回看跨度 */
    private static LocalDate batchMonthStart(String batchNo) {
        if (batchNo == null) {
            return null;
        }
        String text = batchNo.trim();
        if (text.length() < 6) {
            return null;
        }
        try {
            int year = Integer.parseInt(text.substring(0, 4));
            int month = Integer.parseInt(text.substring(4, 6));
            if (year >= 2000 && year <= 2100 && month >= 1 && month <= 12) {
                return LocalDate.of(year, month, 1);
            }
        } catch (NumberFormatException ignored) {
            // 批号不是年月开头，按称重日期锚定
        }
        return null;
    }

    /**
     * 推送批次单到T+
     *
     * @param bizDate    生成日期
     * @param onlyBatch  只推某个批号，空=全部
     * @param force      已成功的也重推
     */
    public BatchPushResult push(LocalDate bizDate, String onlyBatch, boolean force) {
        return push(bizDate, onlyBatch, force, null, null, false, false);
    }

    /**
     * 推送批次单到T+
     *
     * @param bizDate    生成日期
     * @param onlyBatch  只推某个批号，空=全部
     * @param force      已成功的也重推
     * @param queryFrom  T+取数起始日期，可为空
     * @param queryTo    T+取数结束日期，可为空
     */
    public BatchPushResult push(LocalDate bizDate, String onlyBatch, boolean force,
                                LocalDate queryFrom, LocalDate queryTo) {
        return push(bizDate, onlyBatch, force, queryFrom, queryTo, false, false);
    }

    /**
     * @param refresh         true=忽略取数缓存，强制重查T+
     * @param allowIncomplete true=允许推送未完成批次(默认拒绝，仅未完成检查放行)
     */
    public BatchPushResult push(LocalDate bizDate, String onlyBatch, boolean force,
                                LocalDate queryFrom, LocalDate queryTo, boolean refresh,
                                boolean allowIncomplete) {
        List<BatchRow> rows = buildRows(bizDate, queryFrom, queryTo, refresh);
        if (onlyBatch != null && !onlyBatch.trim().isEmpty()) {
            List<BatchRow> filtered = new ArrayList<BatchRow>();
            for (BatchRow row : rows) {
                if (onlyBatch.trim().equals(row.getBatchNo())) {
                    filtered.add(row);
                }
            }
            rows = filtered;
        }
        return pushWithCompletionCheck(rows, bizDate, force, allowIncomplete);
    }

    /**
     * 按批号汇总全部称重记录生成批次行(与日期窗口无关，跨月批次也能一次汇总)
     *
     * @param batchNo  批号
     * @param genDate  单据日期(生成日)
     * @param from     称重日期起，可空
     * @param to       称重日期止，可空
     * @param refresh  true=忽略T+取数缓存
     */
    public List<BatchRow> buildBatchRows(String batchNo, LocalDate genDate,
                                         LocalDate from, LocalDate to, boolean refresh) {
        List<BatchRow> rows = new ArrayList<BatchRow>();
        BatchData data = aggregationService.aggregateBatch(batchNo, from, to);
        if (data == null) {
            return rows;
        }
        List<BatchData> batches = new ArrayList<BatchData>();
        batches.add(data);
        // 单批号查询把窗口末端延伸到今天: 老批次可能跨月后才卖完/调拨，
        // 固定"批次月+后N天"会漏掉窗口外的销货/调拨，导致完成判断误判 0 头。
        LocalDate effectiveFrom = from;
        LocalDate effectiveTo = to != null ? to : LocalDate.now();
        if (effectiveFrom == null) {
            int maxDays = Math.max(30, properties.getBatch().getSingleBatchLookupMaxDays());
            LocalDate floor = effectiveTo.minusDays(maxDays);
            LocalDate monthStart = batchMonthStart(batchNo);
            if (monthStart != null && monthStart.isBefore(floor)) {
                effectiveFrom = floor;
            }
        }
        enrichmentService.enrich(batches, effectiveFrom, effectiveTo, refresh);

        BatchManualEntry entry = manualRepository.findById(data.getBatchNo()).orElse(null);
        BatchRow row = calculator.calculate(data, entry);
        row.getWarnings().addAll(data.getNotes());
        applyBatchPushStatus(row);
        applyCompletion(row, data);
        rows.add(row);
        logSummary("单批次取数汇总 " + batchNo, rows);
        return rows;
    }

    /**
     * 按批号集合汇总并取数(用于定时任务: 一次查询可合并窗口，避免逐批重复调用T+)
     */
    public List<BatchRow> buildBatchRows(List<String> batchNos, LocalDate genDate, boolean refresh) {
        List<BatchData> batches = new ArrayList<BatchData>();
        if (batchNos != null) {
            for (String batchNo : batchNos) {
                BatchData data = aggregationService.aggregateBatch(batchNo, null, null);
                if (data != null) {
                    batches.add(data);
                }
            }
        }
        if (batches.isEmpty()) {
            return new ArrayList<BatchRow>();
        }
        enrichmentService.enrich(batches, null, null, refresh);

        Map<String, BatchManualEntry> manual = new HashMap<String, BatchManualEntry>();
        for (BatchManualEntry entry : manualRepository.findAll()) {
            manual.put(entry.getBatchNo(), entry);
        }

        List<BatchRow> rows = new ArrayList<BatchRow>();
        for (BatchData data : batches) {
            BatchRow row = calculator.calculate(data, manual.get(data.getBatchNo()));
            row.getWarnings().addAll(data.getNotes());
            applyBatchPushStatus(row);
            applyCompletion(row, data);
            rows.add(row);
        }
        logSummary("批次取数汇总 " + rows.size() + " 个批次", rows);
        return rows;
    }

    /**
     * 仅供批次完成检查: 只取头数(跳过产成品入库)，减少T+调用、加快检查。
     */
    public List<BatchRow> buildBatchRowsForCompletionCheck(List<String> batchNos, LocalDate genDate,
                                                           boolean refresh) {
        List<BatchData> batches = new ArrayList<BatchData>();
        if (batchNos != null) {
            for (String batchNo : batchNos) {
                BatchData data = aggregationService.aggregateBatch(batchNo, null, null);
                if (data != null) {
                    batches.add(data);
                }
            }
        }
        if (batches.isEmpty()) {
            return new ArrayList<BatchRow>();
        }
        enrichmentService.enrich(batches, null, null, refresh, true);

        Map<String, BatchManualEntry> manual = new HashMap<String, BatchManualEntry>();
        for (BatchManualEntry entry : manualRepository.findAll()) {
            manual.put(entry.getBatchNo(), entry);
        }

        List<BatchRow> rows = new ArrayList<BatchRow>();
        for (BatchData data : batches) {
            BatchRow row = calculator.calculate(data, manual.get(data.getBatchNo()));
            row.getWarnings().addAll(data.getNotes());
            applyBatchPushStatus(row);
            applyCompletion(row, data);
            rows.add(row);
        }
        logSummary("批次完成检查 " + rows.size() + " 个批次(仅头数)", rows);
        return rows;
    }

    /**
     * 打印一张对齐的中文汇总表，替代每个接口各刷一行的日志。
     * 只在本包日志级别为 info 时输出；未完成批次在下一行缩进给出原因。
     */
    private void logSummary(String title, List<BatchRow> rows) {
        if (!log.isInfoEnabled() || rows == null || rows.isEmpty()) {
            return;
        }
        StringBuilder sb = new StringBuilder("\n");
        sb.append("┌ ").append(title).append("\n");
        sb.append("│ ")
                .append(padRight("批号", 18))
                .append(padLeft("进货头", 8))
                .append(padLeft("销货头", 8))
                .append(padLeft("调拨头", 8))
                .append(padLeft("白条额", 13))
                .append(padLeft("分割后重", 11))
                .append("  ").append("状态").append("\n");
        sb.append("├───────────────────────────────────────────────────────────────────────────\n");
        for (BatchRow row : rows) {
            boolean done = Boolean.TRUE.equals(row.getCompleted());
            sb.append("│ ")
                    .append(padRight(row.getBatchNo(), 18))
                    .append(padLeft(headsText(row.getPurchaseHeads()), 8))
                    .append(padLeft(headsText(row.getSaleHeads()), 8))
                    .append(padLeft(headsText(row.getTransferHeads()), 8))
                    .append(padLeft(amountText(row.getValues().get("btxsje")), 13))
                    .append(padLeft(amountText(row.getValues().get("zzlfgh")), 11))
                    .append("  ").append(done ? "已完成" : "未完成").append("\n");
            if (!done && row.getCompletionMessage() != null && !row.getCompletionMessage().isEmpty()) {
                sb.append("│   └ ").append(row.getCompletionMessage()).append("\n");
            }
        }
        sb.append("└───────────────────────────────────────────────────────────────────────────");
        log.info(sb.toString());
    }

    private static String headsText(BigDecimal value) {
        if (value == null) {
            return "-";
        }
        return value.stripTrailingZeros().toPlainString();
    }

    private static String amountText(Object value) {
        BigDecimal number = toDecimal(value);
        if (number == null) {
            return "-";
        }
        return number.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    private static BigDecimal toDecimal(Object value) {
        if (value == null) {
            return null;
        }
        try {
            String text = String.valueOf(value).trim().replace(",", "");
            return text.isEmpty() ? null : new BigDecimal(text);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String padRight(String text, int width) {
        String value = text == null ? "" : text;
        StringBuilder sb = new StringBuilder(value);
        while (textWidth(sb.toString()) < width) {
            sb.append(' ');
        }
        return sb.toString();
    }

    private static String padLeft(String text, int width) {
        String value = text == null ? "" : text;
        StringBuilder sb = new StringBuilder();
        while (textWidth(value) + sb.length() < width) {
            sb.append(' ');
        }
        sb.append(value);
        return sb.toString();
    }

    private static int textWidth(String text) {
        int width = 0;
        for (int i = 0; i < text.length(); i++) {
            width += text.charAt(i) > 0x2E7F ? 2 : 1;
        }
        return width;
    }

    /**
     * 按批号生成并推送一张批次单
     */
    public BatchPushResult pushBatch(String batchNo, LocalDate genDate, boolean force,
                                     LocalDate from, LocalDate to, boolean refresh,
                                     boolean allowIncomplete) {
        List<BatchRow> rows = buildBatchRows(batchNo, genDate, from, to, refresh);
        if (rows.isEmpty()) {
            BatchPushResult result = new BatchPushResult();
            result.getMessages().add(batchNo + ": 未找到该批号的称重记录，未推送");
            return result;
        }
        return pushWithCompletionCheck(rows, genDate, force, allowIncomplete);
    }

    /**
     * 手动推送前做完成判定: 未完成默认不推，避免手动接口绕过「进货 = 销货 + 调拨」规则。
     */
    private BatchPushResult pushWithCompletionCheck(List<BatchRow> rows, LocalDate bizDate,
                                                    boolean force, boolean allowIncomplete) {
        if (allowIncomplete) {
            return pushRows(rows, bizDate, force);
        }
        List<BatchRow> completed = new ArrayList<BatchRow>();
        List<String> blocked = new ArrayList<String>();
        for (BatchRow row : rows) {
            if (Boolean.TRUE.equals(row.getCompleted())) {
                completed.add(row);
            } else {
                blocked.add(row.getBatchNo() + ": 未完成，未推送（"
                        + (row.getCompletionMessage() == null ? "进货头数 ≠ 销货头数 + 调拨头数"
                        : row.getCompletionMessage())
                        + "；如确需强制推送加 allow-incomplete=yes）");
            }
        }
        BatchPushResult result = pushRows(completed, bizDate, force);
        result.setTotal(result.getTotal() + blocked.size());
        result.setSkipped(result.getSkipped() + blocked.size());
        result.getMessages().addAll(blocked);
        return result;
    }

    public BatchPushResult pushRows(List<BatchRow> rows, LocalDate bizDate, boolean force) {
        BatchPushResult result = new BatchPushResult();
        result.setTotal(rows.size());

        for (BatchRow row : rows) {
            if (STATUS_SUCCESS.equals(row.getPushStatus()) && !force) {
                result.setSkipped(result.getSkipped() + 1);
                result.getMessages().add(row.getBatchNo() + ": 已成功推送过，跳过("
                        + row.getPushedVoucherCode() + ")");
                continue;
            }
            if (!isReady(row)) {
                result.setSkipped(result.getSkipped() + 1);
                result.getMessages().add(row.getBatchNo()
                        + ": 头数/购进重量/购进单价不完整，未推送，请先补录或等T+取数成功");
                continue;
            }
            try {
                Map<String, Object> payload = buildSavePayload(row, bizDate);
                String requestJson = objectMapper.writeValueAsString(payload);
                Map<String, Object> response = tplusClient.postJson(
                        "/tplus/api/v2/VoucherAPIService/Save", payload);
                String code = BatchTplusEnrichmentService.str(response.get("code"));
                String message = BatchTplusEnrichmentService.str(response.get("message"));
                Map<String, Object> data = BatchTplusEnrichmentService.asMap(response.get("data"));
                String voucherCode = BatchTplusEnrichmentService.str(data.get("Code"));

                boolean ok = "0".equals(code);
                saveLog(bizDate, row.getBatchNo(), externalCode(row, bizDate),
                        voucherCode, ok ? STATUS_SUCCESS : STATUS_FAILED, message,
                        requestJson, objectMapper.writeValueAsString(response));

                if (ok) {
                    result.setSuccess(result.getSuccess() + 1);
                    result.getMessages().add(row.getBatchNo() + ": 成功，单据编号 "
                            + (voucherCode.isEmpty() ? "(未返回)" : voucherCode));
                    log.info("批次单推送成功: 批号={}, 单据编号={}", row.getBatchNo(), voucherCode);
                } else {
                    result.setFailed(result.getFailed() + 1);
                    result.getMessages().add(row.getBatchNo() + ": 失败，code=" + code
                            + ", " + message);
                    log.error("批次单推送失败: 批号={}, code={}, message={}",
                            row.getBatchNo(), code, message);
                }
            } catch (Exception e) {
                result.setFailed(result.getFailed() + 1);
                result.getMessages().add(row.getBatchNo() + ": 异常，" + e.getMessage());
                log.error("批次单推送异常: 批号={}, error={}", row.getBatchNo(), e.getMessage(), e);
                try {
                    saveLog(bizDate, row.getBatchNo(), externalCode(row, bizDate),
                            null, STATUS_FAILED, e.getMessage(), null, null);
                } catch (Exception ignored) {
                    // 日志失败不影响继续推送
                }
            }
        }
        return result;
    }

    /**
     * 组装 VoucherAPIService/Save 请求体
     */
    public Map<String, Object> buildSavePayload(BatchRow row, LocalDate bizDate) {
        ShenyaProperties.Batch config = properties.getBatch();
        Map<String, Object> detail = new LinkedHashMap<String, Object>();
        for (String code : BatchFieldCodes.TITLES.keySet()) {
            Object value = row.getValues().get(code);
            if (value == null) {
                continue;
            }
            if (value instanceof String && ((String) value).trim().isEmpty()) {
                continue;
            }
            if (value instanceof BigDecimal) {
                BigDecimal decimal = (BigDecimal) value;
                detail.put(code, decimal.stripTrailingZeros().toPlainString());
            } else {
                detail.put(code, value);
            }
        }

        Map<String, Object> dto = new LinkedHashMap<String, Object>();
        dto.put("DtoClassName", config.getHeaderDtoClass());
        dto.put("VoucherDate", DATE_FMT.format(bizDate));
        dto.put("deserializationway", "ajaxpro");
        dto.put("IsWeakType", true);
        dto.put("Status", 1);
        dto.put("ExternalCode", externalCode(row, bizDate));
        dto.put(config.getDetailListKey(), java.util.Collections.singletonList(detail));

        Map<String, Object> apiParam = new LinkedHashMap<String, Object>();
        apiParam.put("voucherTypeCode", config.getVoucherTypeCode());
        apiParam.put("dataSource", "openapi");

        Map<String, Object> payload = new LinkedHashMap<String, Object>();
        payload.put("dto", dto);
        payload.put("apiParam", apiParam);
        return payload;
    }

    /**
     * 推送前完整性检查: 头数、购进重量、购进单价必须有正数
     */
    private boolean isReady(BatchRow row) {
        return positive(row.getValues().get("jhts"))
                && positive(row.getValues().get("gjzl"))
                && positive(row.getValues().get("gjdj"));
    }

    private static boolean positive(Object value) {
        if (value instanceof BigDecimal) {
            return ((BigDecimal) value).compareTo(BigDecimal.ZERO) > 0;
        }
        return false;
    }

    /** 外部单据号: SYPC-批号-yyyyMMdd */
    public String externalCode(BatchRow row, LocalDate bizDate) {
        String batch = row.getBatchNo() == null ? "" : row.getBatchNo().trim()
                .replace(" ", "").replace("/", "-");
        return properties.getBatch().getExternalCodePrefix() + "-" + batch + "-"
                + CODE_FMT.format(bizDate);
    }

    private void saveLog(LocalDate bizDate, String batchNo, String externalCode,
                         String voucherCode, String status, String message,
                         String requestJson, String responseJson) {
        BatchPushLog log = new BatchPushLog();
        log.setBizDate(bizDate);
        log.setBatchNo(batchNo);
        log.setExternalCode(externalCode);
        log.setVoucherCode(voucherCode);
        log.setStatus(status);
        log.setMessage(message == null ? null
                : (message.length() > 1000 ? message.substring(0, 1000) : message));
        log.setRequestJson(requestJson);
        log.setResponseJson(responseJson);
        log.setCreatedAt(LocalDateTime.now());
        pushLogRepository.save(log);
    }
}
