package com.tplus.integration.shenya.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

import java.util.List;

/**
 * 采集器批量上传请求
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class WeighUploadRequest {

    /** 数据来源，如 weight20 */
    private String source;

    /** 称重记录列表 */
    private List<WeighRecordDto> records;
}
