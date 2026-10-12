package com.tplus.integration.model.tplus;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;
import java.util.List;

/**
 * T+调拨单DTO
 * <p>
 * 对应调拨单创建接口 POST /tplus/api/v2/TransVoucherOpenApi/Create 的 dto 请求体。
 * 必填字段: ExternalCode(外部单号), BusiType.Code(业务类型),
 * OutWarehouse.Code(调出仓库), InWarehouse.Code(调入仓库), TransDetails(明细列表)
 * </p>
 */
@Data
@JsonInclude(JsonInclude.Include.NON_NULL)
public class TransferVoucherDTO {

    /** 外部单号(必填，需唯一) */
    @JsonProperty("ExternalCode")
    private String externalCode;

    /** 单据日期(格式: yyyy-MM-dd) */
    @JsonProperty("VoucherDate")
    private String voucherDate;

    /** 业务类型(必填) 26:同价调拨 27:异价调拨 */
    @JsonProperty("BusiType")
    private CodeObject busiType;

    /** 调出仓库(必填) */
    @JsonProperty("OutWarehouse")
    private CodeObject outWarehouse;

    /** 调入仓库(必填) */
    @JsonProperty("InWarehouse")
    private CodeObject inWarehouse;

    /** 备注(选填) */
    @JsonProperty("Memo")
    private String memo;

    /** 调拨明细列表(必填) */
    @JsonProperty("TransDetails")
    private List<TransferDetail> transDetails;
}
