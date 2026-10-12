package com.tplus.integration.util;

import lombok.extern.slf4j.Slf4j;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * T+平台消息解密工具类
 * <p>
 * 用于解密畅捷通T+开放平台推送的加密消息。
 * 支持多种解密方式: 原始JSON、UTF-8直读、AES/ECB/PKCS5Padding解密。
 * </p>
 * 参照ProductCostCalculatorSystem项目中的EncryptionUtil实现。
 */
@Slf4j
public class EncryptionUtil {

    private static final String AES = "AES";
    private static final String AES_ECB_PKCS5 = "AES/ECB/PKCS5Padding";

    /**
     * 解密T+平台推送的消息(不含消息密钥)
     *
     * @param encryptMsg 加密消息
     * @param certificate 证书(保留参数，当前实现未使用)
     * @return 解密后的明文消息
     */
    public static String decrypt(String encryptMsg, String certificate) {
        return decrypt(encryptMsg, certificate, null);
    }

    /**
     * 解密T+平台推送的消息
     * <p>
     * 按以下顺序尝试解密:
     * 1. 作为原始JSON直接返回(未加密的消息)
     * 2. Base64解码后作为UTF-8字符串读取
     * 3. 使用messageSecret进行AES/ECB/PKCS5Padding解密
     * </p>
     *
     * @param encryptMsg 加密消息
     * @param certificate 证书(保留参数)
     * @param messageSecret 消息密钥(16位字符，用于AES-128解密)
     * @return 解密后的明文消息
     */
    public static String decrypt(String encryptMsg, String certificate, String messageSecret) {
        if (encryptMsg == null || encryptMsg.isEmpty()) {
            return encryptMsg;
        }

        try {
            String result;

            // 尝试1: 原始JSON(未加密消息)
            result = tryDecryptAsRawJson(encryptMsg);
            if (result != null) {
                return result;
            }

            // Base64解码
            byte[] encryptedData = Base64.getDecoder().decode(encryptMsg);

            // 尝试2: UTF-8直读
            result = tryDecryptAsUtf8(encryptedData);
            if (result != null) {
                return result;
            }

            // 尝试3: AES/ECB/PKCS5Padding解密
            if (messageSecret != null && !messageSecret.isEmpty()) {
                result = tryOfficialAesEcbDecrypt(encryptedData, messageSecret);
                if (result != null) {
                    log.info("消息解密成功");
                    return result;
                }
            }

            log.warn("消息解密失败，返回原始消息");
            return encryptMsg;

        } catch (Exception e) {
            log.error("解密异常: {}", e.getMessage());
            return encryptMsg;
        }
    }

    /**
     * 使用AES/ECB/PKCS5Padding解密
     *
     * @param encryptedData 加密数据(Base64解码后)
     * @param messageSecret 消息密钥(必须16位)
     * @return 解密后的JSON字符串，失败返回null
     */
    private static String tryOfficialAesEcbDecrypt(byte[] encryptedData, String messageSecret) {
        try {
            byte[] keyBytes = messageSecret.getBytes(StandardCharsets.UTF_8);

            // AES密钥必须16字节
            if (keyBytes.length != 16) {
                return null;
            }

            SecretKeySpec keySpec = new SecretKeySpec(keyBytes, AES);
            Cipher cipher = Cipher.getInstance(AES_ECB_PKCS5);
            cipher.init(Cipher.DECRYPT_MODE, keySpec);

            byte[] decrypted = cipher.doFinal(encryptedData);
            String result = new String(decrypted, StandardCharsets.UTF_8).trim();

            return isValidJson(result) ? result : null;

        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 尝试作为原始JSON处理(可能消息未加密)
     */
    private static String tryDecryptAsRawJson(String encryptMsg) {
        if (isValidJson(encryptMsg)) {
            return encryptMsg;
        }

        // 尝试反转义
        String unescaped = encryptMsg.replace("\\\"", "\"");
        return isValidJson(unescaped) ? unescaped : null;
    }

    /**
     * 尝试将Base64解码后的数据作为UTF-8字符串读取
     */
    private static String tryDecryptAsUtf8(byte[] encryptedData) {
        try {
            String result = new String(encryptedData, StandardCharsets.UTF_8).trim();
            return isValidJson(result) ? result : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 简单判断字符串是否为有效JSON格式
     */
    private static boolean isValidJson(String str) {
        if (str == null || str.isEmpty()) {
            return false;
        }
        String trimmed = str.trim();
        return (trimmed.startsWith("{") && trimmed.endsWith("}")) ||
               (trimmed.startsWith("[") && trimmed.endsWith("]"));
    }
}
