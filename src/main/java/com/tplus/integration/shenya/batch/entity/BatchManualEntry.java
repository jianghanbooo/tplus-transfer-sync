package com.tplus.integration.shenya.batch.entity;

import lombok.Data;

import javax.persistence.Column;
import javax.persistence.Entity;
import javax.persistence.Id;
import javax.persistence.Table;
import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 批次补录数据
 * <p>
 * 按批号保存一次，后续每天生成时复用。值为null表示"未补录"，
 * 生成批次单时对空值按0(数值)或空字符串(文本)处理。
 * </p>
 */
@Data
@Entity
@Table(name = "shenya_batch_manual")
public class BatchManualEntry {

    /** 批号 */
    @Id
    @Column(name = "batch_no", length = 64, nullable = false)
    private String batchNo;

    /** 运输费 ysF */
    @Column(name = "transport_fee", precision = 18, scale = 4)
    private BigDecimal transportFee;

    /** 掉秤奖 dcj */
    @Column(name = "weight_award", precision = 18, scale = 4)
    private BigDecimal weightAward;

    /** 介绍费 jsf */
    @Column(name = "referral_fee", precision = 18, scale = 4)
    private BigDecimal referralFee;

    /** 其他开支 qtkz */
    @Column(name = "other_expense", precision = 18, scale = 4)
    private BigDecimal otherExpense;

    /** 死/急宰 sjz */
    @Column(name = "dead_pigs", precision = 18, scale = 4)
    private BigDecimal deadPigs;

    /** 支付方式 zffs */
    @Column(name = "pay_method", length = 64)
    private String payMethod;

    /** 开票日期 kprq */
    @Column(name = "invoice_date", length = 20)
    private String invoiceDate;

    /** 始发地 sfd(进货单取不到时手填) */
    @Column(name = "origin_place", length = 200)
    private String originPlace;

    /** 公里数 gls(进货单取不到时手填) */
    @Column(name = "mileage", precision = 18, scale = 4)
    private BigDecimal mileage;

    /** 供应商覆盖值 gys */
    @Column(name = "supplier_name", length = 200)
    private String supplierName;

    /** 车牌号覆盖值 cph */
    @Column(name = "plate_no", length = 64)
    private String plateNo;

    /** 头数覆盖值 jhts */
    @Column(name = "heads", precision = 18, scale = 4)
    private BigDecimal heads;

    /** 购进重量覆盖值 gjzl */
    @Column(name = "purchase_weight", precision = 18, scale = 4)
    private BigDecimal purchaseWeight;

    /** 购进单价覆盖值 gjdj */
    @Column(name = "purchase_price", precision = 18, scale = 6)
    private BigDecimal purchasePrice;

    /** 分割后总重量覆盖值 zzlfgh */
    @Column(name = "finished_weight", precision = 18, scale = 4)
    private BigDecimal finishedWeight;

    /** 白条销售额覆盖值 btxsje */
    @Column(name = "white_bar_amount", precision = 18, scale = 4)
    private BigDecimal whiteBarAmount;

    /** 最后更新时间 */
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;
}
