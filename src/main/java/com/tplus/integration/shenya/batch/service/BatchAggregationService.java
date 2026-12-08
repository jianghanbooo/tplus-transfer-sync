package com.tplus.integration.shenya.batch.service;

import com.tplus.integration.shenya.batch.model.BatchData;
import com.tplus.integration.shenya.config.ShenyaProperties;
import com.tplus.integration.shenya.entity.WeighRecord;
import com.tplus.integration.shenya.repository.WeighRecordRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 按批号汇总称重记录
 * <p>
 * 统计窗口: (前一天10:00, 当天10:00]，可通过 shenya.batch.window-start-hour 调整。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BatchAggregationService {

    private final WeighRecordRepository repository;
    private final ShenyaProperties properties;

    /** 计算统计窗口: [start, end] */
    public LocalDateTime[] window(LocalDate bizDate) {
        int hour = properties.getBatch().getWindowStartHour();
        LocalDateTime end = bizDate.atTime(hour, 0);
        LocalDateTime start = bizDate.minusDays(1).atTime(hour, 0);
        return new LocalDateTime[]{start, end};
    }

    /**
     * 汇总窗口内称重记录，按批号分组
     */
    public List<BatchData> aggregate(LocalDate bizDate) {
        LocalDateTime[] window = window(bizDate);
        List<WeighRecord> records = repository
                .findByWeighTimeAfterAndWeighTimeLessThanEqualOrderByWeighTimeAsc(window[0], window[1]);

        Map<String, BatchData> grouped = new TreeMap<String, BatchData>();
        Map<String, Map<String, Integer>> plateCounts = new HashMap<String, Map<String, Integer>>();
        Map<String, LocalDate> firstDates = new HashMap<String, LocalDate>();

        int noBatch = 0;
        for (WeighRecord record : records) {
            String batchNo = record.getBatchNo() == null ? "" : record.getBatchNo().trim();
            if (batchNo.isEmpty()) {
                noBatch++;
                continue;
            }

            BatchData data = grouped.get(batchNo);
            if (data == null) {
                data = new BatchData();
                data.setBatchNo(batchNo);
                grouped.put(batchNo, data);
                plateCounts.put(batchNo, new HashMap<String, Integer>());
            }

            data.setGrossWeight(data.getGrossWeight().add(nvl(record.getGrossWeight())));
            data.setTareWeight(data.getTareWeight().add(nvl(record.getTareWeight())));
            data.setLiveWeight(data.getLiveWeight().add(nvl(record.getNetWeight())));

            if (record.getWeighTime() != null) {
                LocalDate day = record.getWeighTime().toLocalDate();
                LocalDate first = firstDates.get(batchNo);
                if (first == null || day.isBefore(first)) {
                    firstDates.put(batchNo, day);
                }
            }

            String plate = record.getPlateNo() == null ? "" : record.getPlateNo().trim();
            if (!plate.isEmpty()) {
                Map<String, Integer> counts = plateCounts.get(batchNo);
                Integer count = counts.get(plate);
                counts.put(plate, count == null ? 1 : count + 1);
            }
        }
        for (BatchData data : grouped.values()) {
            data.setBatchDate(firstDates.get(data.getBatchNo()));
            data.setPlateNo(mostFrequent(plateCounts.get(data.getBatchNo())));
        }

        List<BatchData> result = new ArrayList<BatchData>(grouped.values());
        result.sort(Comparator.comparing(BatchData::getBatchNo));
        log.info("批次汇总: 日期={}, 窗口=({}, {}], 称重记录={}, 批次数={}, 无批号={}",
                bizDate, window[0], window[1], records.size(), result.size(), noBatch);
        return result;
    }

    /**
     * 按批号汇总全部称重记录(与10点窗口无关，支持跨天/跨月批次)
     *
     * @param batchNo 批号
     * @param from    称重日期起(含)，可空
     * @param to      称重日期止(含)，可空
     * @return 无记录时返回 null
     */
    public BatchData aggregateBatch(String batchNo, LocalDate from, LocalDate to) {
        String key = batchNo == null ? "" : batchNo.trim();
        if (key.isEmpty()) {
            return null;
        }
        List<WeighRecord> records = repository.findByBatchNoOrderByWeighTimeAsc(key);
        BatchData data = new BatchData();
        data.setBatchNo(key);
        Map<String, Integer> plateCounts = new HashMap<String, Integer>();
        LocalDate first = null;
        LocalDate last = null;
        int used = 0;
        for (WeighRecord record : records) {
            LocalDate day = record.getWeighTime() == null ? null : record.getWeighTime().toLocalDate();
            if (from != null && (day == null || day.isBefore(from))) {
                continue;
            }
            if (to != null && (day == null || day.isAfter(to))) {
                continue;
            }
            data.setGrossWeight(data.getGrossWeight().add(nvl(record.getGrossWeight())));
            data.setTareWeight(data.getTareWeight().add(nvl(record.getTareWeight())));
            data.setLiveWeight(data.getLiveWeight().add(nvl(record.getNetWeight())));
            if (day != null) {
                if (first == null || day.isBefore(first)) {
                    first = day;
                }
                if (last == null || day.isAfter(last)) {
                    last = day;
                }
            }
            String plate = record.getPlateNo() == null ? "" : record.getPlateNo().trim();
            if (!plate.isEmpty()) {
                Integer count = plateCounts.get(plate);
                plateCounts.put(plate, count == null ? 1 : count + 1);
            }
            used++;
        }
        if (used == 0) {
            return null;
        }
        data.setBatchDate(first);
        data.setPlateNo(mostFrequent(plateCounts));
        log.debug("批次按批号汇总: 批号={}, 记录数={}, 首次={}, 末次={}, 净重={}",
                key, used, first, last, data.getLiveWeight());
        return data;
    }

    private static String mostFrequent(Map<String, Integer> counts) {
        if (counts == null || counts.isEmpty()) {
            return null;
        }
        String best = null;
        int bestCount = -1;
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            if (entry.getValue() > bestCount) {
                best = entry.getKey();
                bestCount = entry.getValue();
            }
        }
        return best;
    }

    private static BigDecimal nvl(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }
}
