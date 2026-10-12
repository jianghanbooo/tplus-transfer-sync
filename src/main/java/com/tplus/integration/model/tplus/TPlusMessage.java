package com.tplus.integration.model.tplus;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;
import java.util.Map;

/**
 * T+平台推送的消息结构
 * <p>
 * 对应T+开放平台通过回调URL推送的消息体。
 * 关键字段: msgType(消息类型), bizContent(业务内容，包含appTicket等)
 * </p>
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class TPlusMessage {

    /** 消息ID */
    private String id;

    /** 请求ID */
    private String requestId;

    /** 消息类型(如APP_TICKET、ProductReceiveVoucher_Create等) */
    private String msgType;

    /** 应用ID */
    private String appId;

    /** 应用Key */
    private String appKey;

    /** 源应用ID */
    private String srcAppId;

    /** 唯一标识 */
    private String uniqueId;

    /** 账套编码 */
    private String bookCode;

    /** 业务内容(包含appTicket等关键数据) */
    private Map<String, Object> bizContent;

    /** 组织ID */
    private String orgId;

    /** 消息时间 */
    private String time;
}
