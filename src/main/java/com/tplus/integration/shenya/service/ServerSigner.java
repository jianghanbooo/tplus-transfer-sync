package com.tplus.integration.shenya.service;

import com.tplus.integration.shenya.config.ShenyaProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 称重数据上传的签名校验器
 * <p>
 * 采集器每次上传时附加以下请求头:
 * X-Sy-Client    - 客户端标识(如 weight20-collector)
 * X-Sy-Timestamp - 毫秒时间戳
 * X-Sy-Nonce     - 随机串，服务端缓存去重防重放
 * X-Sy-Sign      - HMAC-SHA256(secret, client + "\n" + timestamp + "\n" + nonce + "\n" + sha256(body)) 的十六进制小写
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ServerSigner {

    private final ShenyaProperties properties;

    /** 已使用的nonce缓存: key=client|nonce, value=收到时间(毫秒) */
    private final Map<String, Long> nonceCache = new ConcurrentHashMap<>();

    /**
     * 校验上传请求签名
     *
     * @param body      原始请求体
     * @param client    客户端标识(X-Sy-Client)
     * @param timestamp 时间戳(X-Sy-Timestamp)
     * @param nonce     随机串(X-Sy-Nonce)
     * @param sign      签名(X-Sy-Sign)
     * @return null=校验通过；否则返回失败原因
     */
    public String verify(byte[] body, String client, String timestamp, String nonce, String sign) {
        ShenyaProperties.Weighbridge cfg = properties.getWeighbridge();

        if (!cfg.isAuthEnabled()) {
            log.debug("称重上传签名校验已关闭(shenya.weighbridge.auth-enabled=false)");
            return null;
        }
        if (cfg.getUploadSecret() == null || cfg.getUploadSecret().trim().isEmpty()) {
            return "服务端未配置 shenya.weighbridge.upload-secret";
        }
        if (isBlank(timestamp) || isBlank(nonce) || isBlank(sign)) {
            return "缺少签名请求头(X-Sy-Timestamp/X-Sy-Nonce/X-Sy-Sign)";
        }

        long ts;
        try {
            ts = Long.parseLong(timestamp.trim());
        } catch (NumberFormatException e) {
            return "时间戳格式错误";
        }
        long now = System.currentTimeMillis();
        long skew = Math.abs(now - ts);
        if (skew > cfg.getMaxClockSkewSeconds() * 1000L) {
            return "请求时间与服务器偏差过大(超过" + cfg.getMaxClockSkewSeconds() + "秒)";
        }

        String clientId = isBlank(client) ? "unknown" : client.trim();
        String canonical = clientId + "\n" + timestamp.trim() + "\n" + nonce.trim()
                + "\n" + sha256Hex(body);
        String expected = hmacSha256Hex(cfg.getUploadSecret(), canonical);

        boolean matched = MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                sign.trim().toLowerCase().getBytes(StandardCharsets.UTF_8));
        if (!matched) {
            return "签名不正确";
        }

        // nonce防重放: 同一client+nonce在缓存时长内只允许出现一次
        pruneNonces(cfg.getNonceCacheMinutes());
        String nonceKey = clientId + "|" + nonce.trim();
        Long previous = nonceCache.putIfAbsent(nonceKey, now);
        if (previous != null) {
            return "重复的请求(nonce已被使用)";
        }
        return null;
    }

    /**
     * 清理超过缓存时长的nonce
     *
     * @param keepMinutes 保留分钟数
     */
    private void pruneNonces(int keepMinutes) {
        long expireBefore = System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(Math.max(1, keepMinutes));
        if (nonceCache.size() < 2000) {
            return;
        }
        Iterator<Map.Entry<String, Long>> it = nonceCache.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Long> entry = it.next();
            if (entry.getValue() < expireBefore) {
                it.remove();
            }
        }
    }

    public static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return toHex(md.digest(data));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256不可用", e);
        }
    }

    public static String hmacSha256Hex(String secret, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return toHex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("HmacSHA256不可用", e);
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }
}
