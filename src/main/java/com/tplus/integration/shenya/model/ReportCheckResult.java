package com.tplus.integration.shenya.model;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 称重数据缺数检查结果
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ReportCheckResult {

    /** 查询日期(yyyy-MM-dd) */
    private String date;

    /** 当天称重记录总数 */
    private long recordCount;

    /** 有批号的批次数 */
    private int batchCount;

    /** 按批号汇总 */
    private List<BatchSummary> batches;

    /** 没有批号的记录数 */
    private int noBatchCount;

    /** 没有批号的记录ID(最多列50条) */
    private List<String> noBatchRecordIds;
}
