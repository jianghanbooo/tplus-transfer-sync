package com.tplus.integration.shenya.batch.model;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 单个批次的原始取数结果(称重 + T+查询)，公式计算前使用。
 */
@Data
public class BatchData {

    /** 批号 */
    private String batchNo;

    /** 车牌号(取窗口内出现次数最多的非空车牌) */
    private String plateNo;

    /** 批次日期: 优先进货单日期，否则最早称重日期 */
    private LocalDate batchDate;

    /** 车+猪总重量(称重毛重合计) */
    private BigDecimal grossWeight = BigDecimal.ZERO;

    /** 车辆重量(称重皮重合计) */
    private BigDecimal tareWeight = BigDecimal.ZERO;

    /** 生猪重量(称重净重合计) */
    private BigDecimal liveWeight = BigDecimal.ZERO;

    /** 供应商(进货单) */
    private String supplier;

    /** 始发地(进货单自定义项或补录) */
    private String origin;

    /** 公里数(进货单自定义项或补录) */
    private BigDecimal mileage;

    /** 进货头数 */
    private BigDecimal heads;

    /** 销货单头数(按销货明细单位解析) */
    private BigDecimal saleHeads;

    /** 调拨单头数(按调拨明细单位解析) */
    private BigDecimal transferHeads;

    /** 销货头数取数是否完整(预算/翻页/字段缺失时为 false，不能据此判断批次完成) */
    private boolean saleHeadsReliable;

    /** 调拨单取数是否完整(接口失败/翻页截断/明细无批号时为 false) */
    private boolean transferReliable;

    /** 进货单明细中是否匹配到该批号(用于清理无进货单的称重数据) */
    private boolean purchaseMatched;

    /** 进货单取数是否可靠(接口失败/超时预算时为 false，不能据此清除称重数据) */
    private boolean purchaseReliable = true;

    /** 诊断: 销货明细中命中该批号的行数(用于区分"窗口无行"与"有行但单位非头") */
    private int saleMatchedRows;

    /** 诊断: 命中的销货明细首个单位/数量样例 */
    private String saleUnitSample;

    /** 诊断: 调拨明细中命中该批号的行数 */
    private int transferMatchedRows;

    /** 诊断: 命中的调拨明细首个单位/数量样例 */
    private String transferUnitSample;

    /** 购进重量(kg) */
    private BigDecimal purchaseWeight;

    /** 购进单价 */
    private BigDecimal purchasePrice;

    /** 分割后总重量(产成品入库) */
    private BigDecimal finishedWeight;

    /** 白条销售额(销货单) */
    private BigDecimal whiteBarAmount;

    /** 取数提示 */
    private List<String> notes = new ArrayList<String>();
}
