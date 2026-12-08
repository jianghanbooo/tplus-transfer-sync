package com.tplus.integration.shenya.model;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 按批号汇总的称重数据
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class BatchSummary {

    /** 批号 */
    private String batchNo;

    /** 记录条数 */
    private int recordCount;

    /** 毛重合计 */
    private BigDecimal grossWeight;

    /** 皮重合计 */
    private BigDecimal tareWeight;

    /** 净重合计 */
    private BigDecimal netWeight;

    /** 最早过磅时间 */
    private LocalDateTime firstWeighTime;

    /** 最晚过磅时间 */
    private LocalDateTime lastWeighTime;
}
