package com.tplus.integration.model.tplus;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * T+调拨单明细行
 * <p>
 * 对应调拨单创建接口 TransDetails 数组中的每个元素。
 * 必填字段: Inventory.Code(存货编码), Quantity(数量), Unit.Name(计量单位名称)
 * </p>
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class TransferDetail {

    /** 存货信息(必填) */
    @JsonProperty("Inventory")
    private CodeObject inventory;

    /** 数量(必填，数字类型) */
    @JsonProperty("Quantity")
    private Double quantity;

    /** 计量单位(必填，16.0以上版本安装最新补丁后可不传) */
    @JsonProperty("Unit")
    private UnitObject unit;

    /**
     * 计量单位嵌套对象
     * <p>
     * T+调拨单的计量单位使用 Name 字段而非 Code 字段。
     * </p>
     */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class UnitObject {
        /** 计量单位名称 */
        @JsonProperty("Name")
        private String name;
    }
}
