package com.tplus.integration.model.source;

import lombok.Data;

/**
 * 源系统订单物资明细
 * <p>
 * 对应订单中 items 数组的每个元素。
 * 包含物资编码、名称、单位、数量等关键字段。
 * </p>
 */
@Data
public class OrderItem {

    /** 订单ID */
    private int orderId;

    /** 物资ID */
    private int foodId;

    /** 物资编码(映射到T+存货编码Inventory.Code) */
    private String foodCode;

    /** 是否称重 */
    private boolean is_weigh;

    /** 订单量(映射到T+调拨单Quantity) */
    private double orderCount;

    /** 规格 */
    private String spec;

    /** 物资类别名称 */
    private String foodTypeName;

    /** 物资名称 */
    private String foodName;

    /** 采购单位(映射到T+调拨单Unit.Name) */
    private String unit;

    /** 金额 */
    private double money;

    /** 单价 */
    private double price;

    /** 是否是活物 */
    private boolean is_live;

    /** 明细ID */
    private int id;

    /** 条码 */
    private String barcode;

    /** 验收单位(采购按数量下单,验收时按重量验收) */
    private String unitWeight;
}
