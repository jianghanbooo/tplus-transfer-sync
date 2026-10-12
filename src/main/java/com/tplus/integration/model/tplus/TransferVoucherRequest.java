package com.tplus.integration.model.tplus;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * T+调拨单创建请求体
 * <p>
 * 对应调拨单创建接口的完整请求体，结构为 {dto: TransferVoucherDTO}。
 * </p>
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class TransferVoucherRequest {

    /** 调拨单DTO */
    @JsonProperty("dto")
    private TransferVoucherDTO dto;
}
