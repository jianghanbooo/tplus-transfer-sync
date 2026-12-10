package com.tplus.integration.shenya.batch.model;

import lombok.Data;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 批次单中的一行明细(35个字段)及生成状态。
 */
@Data
public class BatchRow {

    private String batchNo;

    /** 字段编码 -> 值(按 BatchFieldCodes 顺序) */
    private Map<String, Object> values = new LinkedHashMap<String, Object>();

    /** 取数/计算提示 */
    private List<String> warnings = new ArrayList<String>();

    /** 已成功推送时的T+单据编号 */
    private String pushedVoucherCode;

    /** 推送状态: SUCCESS / FAILED / 空 */
    private String pushStatus;

    /** 推送信息 */
    private String pushMessage;

    /** 进货单头数 */
    private BigDecimal purchaseHeads;

    /** 是否在进货单明细中匹配到该批号(用于清理无进货单的称重数据) */
    private Boolean purchaseMatched;

    /** 进货单取数是否可靠(取数失败时不做清理) */
    private Boolean purchaseReliable;

    /** 销货单头数 */
    private BigDecimal saleHeads;

    /** 调拨单头数 */
    private BigDecimal transferHeads;

    /** 批次是否完成: 进货头数 = 销货头数 + 调拨头数 */
    private Boolean completed;

    /** 完成判断说明(含头数方程与取数是否完整) */
    private String completionMessage;
}
