package com.tplus.integration.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 畅捷通T+cloud开放平台配置属性类
 * <p>
 * 对应 application.yml 中 tplus.api 前缀的配置项。
 * 包含T+开放平台的基础地址、认证凭证(appKey/appSecret)、
 * 自建应用证书(certificate/messageSecret)、账套ID(bookId)
 * 以及调拨单的业务参数(业务类型、调出仓库、调入仓库)。
 * </p>
 */
@Data
@Component
@ConfigurationProperties(prefix = "tplus.api")
public class TplusApiProperties {

    /** T+开放平台基础地址 */
    private String baseUrl;

    /** T+开放平台appKey */
    private String appKey;

    /** T+开放平台appSecret */
    private String appSecret;

    /** 账套ID(book-id，调用API时需在请求头中传递) */
    private String bookId;

    /**
     * 自建应用加密证书(certificate)
     * <p>
     * 管理员授权后获取，用于调用generateToken接口换取accessToken。
     * 是一个长字符串。
     * </p>
     */
    private String certificate;

    /**
     * 消息密钥(messageSecret)
     * <p>
     * 16位字符串，在T+开放平台「消息与事件」中配置。
     * 用于AES-128解密平台推送的加密消息。
     * </p>
     */
    private String messageSecret;

    /** 调拨单业务参数 */
    private Transfer transfer = new Transfer();

    /**
     * 调拨单业务参数
     */
    @Data
    public static class Transfer {
        /** 业务类型编码: 26=同价调拨, 27=异价调拨 */
        private String busiTypeCode;

        /** 调出仓库编码 */
        private String outWarehouseCode;

        /** 调入仓库编码 */
        private String inWarehouseCode;
    }
}
