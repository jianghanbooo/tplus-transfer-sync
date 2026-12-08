package com.tplus.integration.shenya.entity;

import lombok.Data;

import javax.persistence.Column;
import javax.persistence.Entity;
import javax.persistence.Id;
import javax.persistence.Index;
import javax.persistence.Lob;
import javax.persistence.Table;
import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 称重记录
 * <p>
 * 由称重电脑上的采集器推送，主服务落库。
 * 一条记录对应一次过磅(毛重+皮重+净重)，批次号来自 weight20 的"备用1"。
 * </p>
 */
@Data
@Entity
@Table(name = "shenya_weigh_record", indexes = {
        @Index(name = "idx_shenya_weigh_batch", columnList = "batch_no"),
        @Index(name = "idx_shenya_weigh_time", columnList = "weigh_time")
})
public class WeighRecord {

    /** 称重系统流水号(主键)，缺失时由上游按业务字段生成 */
    @Id
    @Column(name = "record_id", length = 64, nullable = false)
    private String recordId;

    /** 批号，对应 weight20 称重信息.备用1 */
    @Column(name = "batch_no", length = 64)
    private String batchNo;

    /** 车号 */
    @Column(name = "plate_no", length = 64)
    private String plateNo;

    /** 过磅类型(SO/PO等，原样保存) */
    @Column(name = "weigh_type", length = 20)
    private String weighType;

    /** 毛重(车+猪总重量) */
    @Column(name = "gross_weight", precision = 18, scale = 3)
    private BigDecimal grossWeight;

    /** 皮重(车辆重量) */
    @Column(name = "tare_weight", precision = 18, scale = 3)
    private BigDecimal tareWeight;

    /** 净重(生猪重量) */
    @Column(name = "net_weight", precision = 18, scale = 3)
    private BigDecimal netWeight;

    /** 扣重 */
    @Column(name = "deduct_weight", precision = 18, scale = 3)
    private BigDecimal deductWeight;

    /** 实重(净重-扣重) */
    @Column(name = "actual_weight", precision = 18, scale = 3)
    private BigDecimal actualWeight;

    /** 过磅时间(优先毛重时间，其次皮重时间/更新时间) */
    @Column(name = "weigh_time")
    private LocalDateTime weighTime;

    /** 货名 */
    @Column(name = "goods_name", length = 100)
    private String goodsName;

    /** 发货单位 */
    @Column(name = "sender_name", length = 100)
    private String senderName;

    /** 数据来源标识，如 weight20 */
    @Column(name = "source", length = 20)
    private String source;

    /** 原始上传JSON，便于排查 */
    @Lob
    @Column(name = "raw_json")
    private String rawJson;

    /** 首次入库时间 */
    @Column(name = "received_at")
    private LocalDateTime receivedAt;

    /** 最后更新时间 */
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;
}
