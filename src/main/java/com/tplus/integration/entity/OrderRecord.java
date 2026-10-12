package com.tplus.integration.entity;

import lombok.Data;
import javax.persistence.*;
import java.time.LocalDateTime;

/**
 * 订单记录实体类
 * <p>
 * 存储接口方推送过来的订单数据。
 * 每条记录包含订单基本信息、物资明细(JSON格式存储)和同步状态。
 * </p>
 */
@Data
@Entity
@Table(name = "order_record")
public class OrderRecord {

    /** 自增主键 */
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 订单编码(唯一,用于去重和T+外部单号) */
    @Column(nullable = false, unique = true, length = 100)
    private String orderNo;

    /** 供应商名称 */
    @Column(length = 200)
    private String supplierName;

    /** 到货时间/创建时间(格式: yyyy-MM-dd) */
    @Column(length = 20)
    private String planReceivingTime;

    /** 下单部门 */
    @Column(length = 100)
    private String dkName;

    /** 物资明细JSON(完整items数组序列化存储) */
    @Column(columnDefinition = "CLOB")
    private String itemsJson;

    /** 同步状态: PENDING=待推送, SYNCED=已推送, FAILED=推送失败 */
    @Column(nullable = false, length = 20)
    private String syncStatus = "PENDING";

    /** 接收时间(接口方推送过来的时间) */
    @Column(nullable = false)
    private LocalDateTime receiveTime;

    /** T+同步时间 */
    private LocalDateTime syncTime;

    /** 同步失败时的错误信息 */
    @Column(length = 500)
    private String errorMsg;
}
