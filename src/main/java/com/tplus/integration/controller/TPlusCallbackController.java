package com.tplus.integration.controller;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tplus.integration.client.TplusTransferClient;
import com.tplus.integration.config.TplusApiProperties;
import com.tplus.integration.model.tplus.TPlusMessage;
import com.tplus.integration.model.tplus.TPlusMessageType;
import com.tplus.integration.util.EncryptionUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.Map;

/**
 * T+平台消息回调控制器
 * <p>
 * 接收畅捷通T+开放平台推送的消息:
 * - GET / : 验证消息地址(返回HTML页面)
 * - POST / : 接收平台推送的加密消息，解密后提取appTicket
 * </p>
 * <p>
 * 认证流程:
 * 1. T+平台约每10分钟向本地址推送一条appTicket消息
 * 2. 本控制器解密消息并提取appTicket，存入AppTicketHolder
 * 3. TplusTransferClient用appTicket+certificate换取accessToken
 * 4. 后续API调用使用accessToken作为openToken
 * </p>
 * 参照ProductCostCalculatorSystem项目实现。
 */
@Slf4j
@RestController
public class TPlusCallbackController {

    @Autowired
    private TplusApiProperties config;

    @Autowired
    private TplusTransferClient tplusTransferClient;

    /** JSON映射器(忽略未知字段) */
    private static final ObjectMapper objectMapper = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    /**
     * GET / - 验证消息接收地址
     * <p>
     * T+平台配置消息接收地址时会先发送GET请求验证地址可达性。
     * 返回一个简单的HTML页面用于确认服务正常运行。
     * </p>
     *
     * @return HTML页面
     */
    @GetMapping("/")
    public String verifyMessageAddress() {
        log.info("收到GET验证请求 - 根路径");
        return "<!DOCTYPE html><html><head><meta charset='UTF-8'><title>T+调拨单同步系统</title></head><body>" +
               "<h1>T+调拨单数据同步系统</h1>" +
               "<p>系统运行正常，等待T+平台推送appTicket...</p>" +
               "<p><a href='/sync/today'>手动触发今日订单同步</a></p>" +
               "</body></html>";
    }

    /**
     * POST / - 接收T+平台推送的消息
     * <p>
     * 消息体格式: {encryptMsg: "加密消息内容"}
     * 解密后为TPlusMessage JSON，其中包含appTicket。
     * </p>
     *
     * @param request 平台推送的请求体
     * @return 响应(固定返回success)
     */
    @PostMapping("/")
    public Map<String, Object> handlePlatformMessage(@RequestBody Map<String, Object> request) {
        Map<String, Object> response = new HashMap<>();

        if (request.containsKey("encryptMsg")) {
            String encryptMsg = (String) request.get("encryptMsg");
            String decryptedMsg = decryptMessage(encryptMsg);

            if (decryptedMsg != null && !decryptedMsg.equals(encryptMsg)) {
                // 解密成功
                parseAndDispatchMessage(decryptedMsg);
                response.put("decrypted", true);
            } else {
                // 解密失败，尝试直接解析原始消息
                parseAndDispatchMessage(encryptMsg);
                response.put("decrypted", false);
            }
        } else {
            // 非加密消息，直接处理
            parseAndDispatchMessage(request);
            response.put("decrypted", false);
        }

        response.put("result", "success");
        return response;
    }

    /**
     * 解密平台推送的加密消息
     *
     * @param encryptMsg 加密消息
     * @return 解密后的明文，失败返回原始消息
     */
    private String decryptMessage(String encryptMsg) {
        try {
            String certificate = config.getCertificate();
            String messageSecret = config.getMessageSecret();

            log.info("开始解密，消息长度: {} 字符", encryptMsg.length());

            if (messageSecret != null && !messageSecret.isEmpty()) {
                log.info("使用消息秘钥解密，秘钥长度: {} 字符", messageSecret.length());
            }

            String decrypted = EncryptionUtil.decrypt(encryptMsg, certificate, messageSecret);

            if (decrypted != null && !decrypted.equals(encryptMsg)) {
                log.info("解密成功，明文长度: {} 字符", decrypted.length());
            }

            return decrypted;

        } catch (Exception e) {
            log.error("解密消息异常: {}", e.getMessage(), e);
            return encryptMsg;
        }
    }

    /**
     * 解析消息并分发处理
     * <p>
     * 将消息体解析为TPlusMessage对象，根据msgType分发到对应的处理逻辑。
     * 目前仅处理APP_TICKET类型消息(提取appTicket)。
     * </p>
     *
     * @param messageObj 消息对象(String或Map)
     */
    @SuppressWarnings("unchecked")
    private void parseAndDispatchMessage(Object messageObj) {
        try {
            TPlusMessage message;

            if (messageObj instanceof String) {
                String jsonStr = (String) messageObj;
                if (!isValidJson(jsonStr)) {
                    log.warn("消息不是有效的JSON格式，跳过解析");
                    return;
                }
                message = objectMapper.readValue(jsonStr, TPlusMessage.class);
            } else if (messageObj instanceof Map) {
                message = objectMapper.convertValue(messageObj, TPlusMessage.class);
            } else {
                log.warn("不支持的消息类型: {}", messageObj.getClass());
                return;
            }

            dispatchMessage(message);

        } catch (Exception e) {
            log.error("解析消息失败: {}", e.getMessage(), e);
        }
    }

    /**
     * 根据消息类型分发处理
     *
     * @param message T+平台消息
     */
    private void dispatchMessage(TPlusMessage message) {
        if (message == null || message.getMsgType() == null) {
            log.warn("消息或消息类型为空，跳过");
            return;
        }

        String msgType = message.getMsgType();
        log.info("收到T+消息: msgType={}", msgType);

        TPlusMessageType type = TPlusMessageType.fromCode(msgType);

        if (type != null && type == TPlusMessageType.APP_TICKET) {
            // appTicket推送消息
            extractAppTicketFromMessage(message);
            return;
        }

        // 其他类型消息也尝试提取appTicket(兼容格式)
        if (msgType.contains("appTicket")) {
            extractAppTicketFromMessage(message);
        }
    }

    /**
     * 从消息中提取appTicket并存储
     * <p>
     * 提取bizContent中的appTicket字段，存入AppTicketHolder。
     * 收到appTicket后立即尝试获取accessToken。
     * </p>
     *
     * @param message T+平台消息
     */
    private void extractAppTicketFromMessage(TPlusMessage message) {
        Map<String, Object> bizContent = message.getBizContent();
        if (bizContent != null && bizContent.containsKey("appTicket")) {
            String appTicket = String.valueOf(bizContent.get("appTicket"));
            AppTicketHolder.setAppTicket(appTicket);
            log.info("收到appTicket: {}...",
                    appTicket.length() > 15 ? appTicket.substring(0, 15) : appTicket);

            // 收到appTicket后立即尝试获取Token
            try {
                tplusTransferClient.ensureTokenValid();
                log.info("Token获取成功，系统已就绪");
            } catch (Exception e) {
                log.warn("收到appTicket后获取Token失败: {}", e.getMessage());
            }
        } else {
            log.warn("消息中未找到appTicket字段");
        }
    }

    /**
     * 简单判断字符串是否为有效JSON格式
     *
     * @param str 待判断的字符串
     * @return true=有效JSON
     */
    private boolean isValidJson(String str) {
        if (str == null || str.isEmpty()) {
            return false;
        }
        String trimmed = str.trim();
        return (trimmed.startsWith("{") && trimmed.endsWith("}")) ||
               (trimmed.startsWith("[") && trimmed.endsWith("]"));
    }

    /**
     * AppTicket持有者(静态变量存储)
     * <p>
     * T+平台约每10分钟推送一次appTicket，存储在此静态变量中。
     * TplusTransferClient通过getAppTicket()获取后用于换取accessToken。
     * </p>
     */
    public static class AppTicketHolder {

        /** 当前appTicket */
        private static volatile String appTicket;

        /** 最后更新时间戳 */
        private static volatile long updateTime;

        /**
         * 获取当前appTicket
         *
         * @return appTicket字符串，未收到时为null
         */
        public static String getAppTicket() {
            return appTicket;
        }

        /**
         * 更新appTicket
         *
         * @param newAppTicket 新的appTicket
         */
        public static synchronized void setAppTicket(String newAppTicket) {
            appTicket = newAppTicket;
            updateTime = System.currentTimeMillis();
            log.info("AppTicket已更新，时间戳: {}", updateTime);
        }

        /**
         * 获取最后更新时间
         *
         * @return 更新时间戳(毫秒)
         */
        public static long getUpdateTime() {
            return updateTime;
        }
    }
}
