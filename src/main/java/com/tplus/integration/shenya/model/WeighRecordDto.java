package com.tplus.integration.shenya.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

import java.math.BigDecimal;

/**
 * 采集器上传的单条称重记录
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class WeighRecordDto {

    /** 称重系统流水号 */
    private String recordId;

    /** 批号(称重信息.备用1) */
    private String batchNo;

    /** 车号 */
    private String plateNo;

    /** 过磅类型 */
    private String weighType;

    /** 毛重 */
    private BigDecimal grossWeight;

    /** 皮重 */
    private BigDecimal tareWeight;

    /** 净重 */
    private BigDecimal netWeight;

    /** 扣重 */
    private BigDecimal deductWeight;

    /** 实重 */
    private BigDecimal actualWeight;

    /** 过磅时间(yyyy-MM-dd HH:mm:ss) */
    private String weighTime;

    /** 货名 */
    private String goodsName;

    /** 发货单位 */
    private String senderName;
}
