package com.tplus.integration.model.tplus;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * T+调拨单通用编码嵌套对象
 * <p>
 * T+API中多个字段使用 {Code: "xxx} 格式，如:
 * VoucherType, BusiType, OutWarehouse, InWarehouse, Inventory, Department等。
 * 该类统一封装这些以Code为键的嵌套对象。
 * </p>
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class CodeObject {

    /** 编码值 */
    @JsonProperty("Code")
    private String code;

    /**
     * 工厂方法: 通过编码快速构建CodeObject
     *
     * @param code 编码
     * @return CodeObject实例
     */
    public static CodeObject of(String code) {
        return new CodeObject(code);
    }
}
