package com.tplus.integration.shenya.model;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 称重数据入库结果
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class WeighUploadResult {

    /** 新增条数 */
    private int accepted;

    /** 更新条数 */
    private int updated;

    /** 跳过条数 */
    private int skipped;
}
