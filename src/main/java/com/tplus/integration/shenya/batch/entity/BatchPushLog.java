package com.tplus.integration.shenya.batch.entity;

import lombok.Data;

import javax.persistence.Column;
import javax.persistence.Entity;
import javax.persistence.GeneratedValue;
import javax.persistence.GenerationType;
import javax.persistence.Id;
import javax.persistence.Index;
import javax.persistence.Lob;
import javax.persistence.Table;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 批次单推送日志
 * <p>
 * 每个批号每次推送记录一条，成功后可据此跳过重复推送。
 * </p>
 */
@Data
@Entity
@Table(name = "shenya_batch_push_log", indexes = {
        @Index(name = "idx_batch_push_date", columnList = "biz_date"),
        @Index(name = "idx_batch_push_batch", columnList = "batch_no")
})
public class BatchPushLog {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 生成日期(统计窗口的结束日) */
    @Column(name = "biz_date", nullable = false)
    private LocalDate bizDate;

    /** 批号 */
    @Column(name = "batch_no", length = 64, nullable = false)
    private String batchNo;

    /** 外部单据号 */
    @Column(name = "external_code", length = 100)
    private String externalCode;

    /** T+返回的单据编号 */
    @Column(name = "voucher_code", length = 100)
    private String voucherCode;

    /** 状态: SUCCESS / FAILED */
    @Column(name = "status", length = 20)
    private String status;

    /** T+返回信息 */
    @Column(name = "message", length = 1000)
    private String message;

    /** 请求JSON */
    @Lob
    @Column(name = "request_json")
    private String requestJson;

    /** 响应JSON */
    @Lob
    @Column(name = "response_json")
    private String responseJson;

    /** 创建时间 */
    @Column(name = "created_at")
    private LocalDateTime createdAt;
}
