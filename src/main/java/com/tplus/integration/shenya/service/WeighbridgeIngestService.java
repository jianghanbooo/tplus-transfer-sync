package com.tplus.integration.shenya.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tplus.integration.shenya.entity.WeighRecord;
import com.tplus.integration.shenya.model.WeighRecordDto;
import com.tplus.integration.shenya.model.WeighUploadRequest;
import com.tplus.integration.shenya.model.WeighUploadResult;
import com.tplus.integration.shenya.repository.WeighRecordRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 称重数据入库服务
 * <p>
 * 按 recordId 幂等upsert: 新记录插入，已有记录更新业务字段(保留首次入库时间)。
 * 同一批猪会在毛重、皮重两次过磅后各推送一次，recordId不变，因此不会重复。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WeighbridgeIngestService {

    private final WeighRecordRepository repository;

    private final ObjectMapper objectMapper = new ObjectMapper();

    private static final DateTimeFormatter FMT_DATETIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter FMT_DATETIME_T =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    /**
     * 批量入库
     *
     * @param request 上传请求
     * @return 入库统计
     */
    @Transactional
    public WeighUploadResult ingest(WeighUploadRequest request) {
        if (request == null || request.getRecords() == null || request.getRecords().isEmpty()) {
            return new WeighUploadResult(0, 0, 0);
        }

        String source = isBlank(request.getSource()) ? "weight20" : request.getSource().trim();
        LocalDateTime now = LocalDateTime.now();
        int accepted = 0;
        int updatedCount = 0;
        int skipped = 0;

        List<WeighRecordDto> records = request.getRecords();
        for (WeighRecordDto dto : records) {
            if (dto == null) {
                skipped++;
                continue;
            }
            String recordId = resolveRecordId(dto);
            if (recordId == null) {
                skipped++;
                log.warn("称重记录缺少可识别的标识，已跳过: 批号={}, 车号={}, 毛重时间={}",
                        dto.getBatchNo(), dto.getPlateNo(), dto.getWeighTime());
                continue;
            }

            WeighRecord entity = repository.findById(recordId).orElse(null);
            boolean isNew = entity == null;
            if (isNew) {
                entity = new WeighRecord();
                entity.setRecordId(recordId);
                entity.setReceivedAt(now);
                entity.setSource(source);
            }

            applyDto(entity, dto, source);
            entity.setUpdatedAt(now);

            if (isNew) {
                repository.save(entity);
                accepted++;
            } else {
                repository.save(entity);
                updatedCount++;
            }
        }

        log.info("称重数据入库完成: 来源={}, 收到={}, 新增={}, 更新={}, 跳过={}",
                source, records.size(), accepted, updatedCount, skipped);
        return new WeighUploadResult(accepted, updatedCount, skipped);
    }

    /**
     * 将DTO字段写入实体(空字段不覆盖原值，避免只推送部分字段时丢数据)
     */
    private void applyDto(WeighRecord entity, WeighRecordDto dto, String source) {
        if (!isBlank(dto.getBatchNo())) {
            entity.setBatchNo(dto.getBatchNo().trim());
        }
        if (!isBlank(dto.getPlateNo())) {
            entity.setPlateNo(dto.getPlateNo().trim());
        }
        if (!isBlank(dto.getWeighType())) {
            entity.setWeighType(dto.getWeighType().trim());
        }
        if (dto.getGrossWeight() != null) {
            entity.setGrossWeight(dto.getGrossWeight());
        }
        if (dto.getTareWeight() != null) {
            entity.setTareWeight(dto.getTareWeight());
        }
        if (dto.getNetWeight() != null) {
            entity.setNetWeight(dto.getNetWeight());
        }
        if (dto.getDeductWeight() != null) {
            entity.setDeductWeight(dto.getDeductWeight());
        }
        if (dto.getActualWeight() != null) {
            entity.setActualWeight(dto.getActualWeight());
        }
        if (!isBlank(dto.getGoodsName())) {
            entity.setGoodsName(dto.getGoodsName().trim());
        }
        if (!isBlank(dto.getSenderName())) {
            entity.setSenderName(dto.getSenderName().trim());
        }
        if (!isBlank(source)) {
            entity.setSource(source);
        }

        LocalDateTime weighTime = parseDateTime(dto.getWeighTime());
        if (weighTime != null) {
            entity.setWeighTime(weighTime);
        }
        if (entity.getWeighTime() == null) {
            entity.setWeighTime(LocalDateTime.now());
        }

        try {
            entity.setRawJson(objectMapper.writeValueAsString(dto));
        } catch (Exception e) {
            log.debug("序列化称重记录原始JSON失败: {}", e.getMessage());
        }
    }

    /**
     * 确定记录ID: 优先使用采集器给出的流水号标识，缺失时按业务字段生成内容哈希
     */
    private String resolveRecordId(WeighRecordDto dto) {
        if (!isBlank(dto.getRecordId())) {
            return dto.getRecordId().trim();
        }

        String canonical = nullSafe(dto.getBatchNo()) + "|" + nullSafe(dto.getPlateNo()) + "|"
                + nullSafe(dto.getGrossWeight()) + "|" + nullSafe(dto.getTareWeight()) + "|"
                + nullSafe(dto.getNetWeight()) + "|" + nullSafe(dto.getWeighTime());
        if (canonical.replace("|", "").isEmpty()) {
            return null;
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(canonical.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder("H-");
            for (int i = 0; i < 16; i++) {
                sb.append(Character.forDigit((digest[i] >> 4) & 0xF, 16));
                sb.append(Character.forDigit(digest[i] & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 兼容多种时间格式解析
     */
    public static LocalDateTime parseDateTime(String text) {
        if (isBlank(text)) {
            return null;
        }
        String value = text.trim().replace('/', '-');
        try {
            if (value.length() >= 19) {
                String base = value.substring(0, 19);
                return base.contains("T")
                        ? LocalDateTime.parse(base, FMT_DATETIME_T)
                        : LocalDateTime.parse(base, FMT_DATETIME);
            }
            if (value.length() == 10) {
                return java.time.LocalDate.parse(value).atStartOfDay();
            }
        } catch (Exception e) {
            log.warn("无法解析称重时间: {}", text);
        }
        return null;
    }

    private static String nullSafe(Object o) {
        return o == null ? "" : (o instanceof BigDecimal
                ? ((BigDecimal) o).stripTrailingZeros().toPlainString()
                : String.valueOf(o).trim());
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }
}
