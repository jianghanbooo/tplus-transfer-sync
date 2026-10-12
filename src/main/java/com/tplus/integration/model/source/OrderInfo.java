package com.tplus.integration.model.source;

import lombok.Data;
import java.util.List;

/**
 * 源系统单条订单信息
 * <p>
 * 对应请求单据接口返回的 data 数组中的每个元素。
 * 包含订单基本信息和物资明细列表。
 * </p>
 */
@Data
public class OrderInfo {

    /** 供应商名称 */
    private String supplierName;

    /** 总金额 */
    private double amount;

    /** 到货时间/创建时间(格式: yyyy-MM-dd) */
    private String planReceivingTime;

    /** 订单编码(用于T+调拨单的ExternalCode) */
    private String orderNo;

    /** 实收金额 */
    private double money;

    /** 订单ID */
    private int id;

    /** 物资种类数量 */
    private int matCount;

    /** 下单部门(订单类别) */
    private String dkName;

    /** 订单类型(数值) */
    private double type;

    /** 订单类型(字符) */
    private String type_str;

    /** 物资明细列表 */
    private List<OrderItem> items;
}
