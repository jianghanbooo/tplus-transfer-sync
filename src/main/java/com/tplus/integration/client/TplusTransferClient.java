package com.tplus.integration.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tplus.integration.config.TplusApiProperties;
import com.tplus.integration.controller.TPlusCallbackController.AppTicketHolder;
import com.tplus.integration.model.tplus.TransferVoucherRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.*;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;

/**
 * 畅捷通T+cloud调拨单HTTP客户端
 * <p>
 * 封装T+API认证和调拨单创建接口的调用。
 * </p>
 * <p>
 * 认证流程(自建应用模式):
 * 1. T+平台通过回调URL推送appTicket(约每10分钟)
 * 2. 本客户端用appTicket + certificate调用generateToken接口换取accessToken
 * 3. accessToken缓存有效期约7200秒，过期后自动重新获取
 * 4. 调用业务API时在请求头中设置appKey/appSecret/openToken(=accessToken)/book-id
 * </p>
 * 参照ProductCostCalculatorSystem项目中的TPlusApiClient实现。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TplusTransferClient {

    private final RestTemplate restTemplate;
    private final TplusApiProperties properties;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /** 盛亚模块OpenAPI调用专用: 带超时, 避免T+无响应时请求线程被长时间占用(不影响调拨单流程) */
    private final RestTemplate openApiRestTemplate = buildOpenApiRestTemplate();

    private static RestTemplate buildOpenApiRestTemplate() {
        org.springframework.http.client.SimpleClientHttpRequestFactory factory =
                new org.springframework.http.client.SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(10000);
        factory.setReadTimeout(60000);
        return new RestTemplate(factory);
    }

    /** 缓存的accessToken(即openToken) */
    private volatile String accessToken;

    /** 缓存的refreshToken */
    private volatile String refreshToken;

    /** Token过期时间 */
    private volatile LocalDateTime tokenExpireTime;

    /**
     * 确保Token有效，过期则重新获取
     * <p>
     * 优先级:
     * 1. 如果accessToken未过期，直接返回
     * 2. 如果有appTicket，用appTicket+certificate换取新Token
     * 3. 如果有refreshToken，用refreshToken刷新
     * </p>
     */
    public void ensureTokenValid() {
        // Token未过期，直接返回
        if (accessToken != null && tokenExpireTime != null
                && LocalDateTime.now().isBefore(tokenExpireTime)) {
            log.debug("Token有效，无需刷新");
            return;
        }

        String appTicket = AppTicketHolder.getAppTicket();

        if (appTicket != null && !appTicket.isEmpty()) {
            // 用appTicket + certificate获取Token
            getAccessTokenByAppTicket(appTicket);
        } else if (refreshToken != null) {
            // 用refreshToken刷新Token
            refreshAccessToken();
        } else {
            log.error("无法获取Token: appTicket为空且无refreshToken，请确保T+平台已推送appTicket");
            throw new RuntimeException("无法获取Token: appTicket为空");
        }
    }

    /**
     * 使用appTicket + certificate获取accessToken
     * <p>
     * 接口: POST /v1/common/auth/selfBuiltApp/generateToken
     * 请求体: {appTicket: "...", certificate: "..."}
     * 请求头: appKey, appSecret
     * 响应体: {value: {accessToken: "...", refreshToken: "...", expiresIn: 7200}}
     * </p>
     *
     * @param appTicket T+平台推送的appTicket
     */
    @SuppressWarnings("unchecked")
    private void getAccessTokenByAppTicket(String appTicket) {
        log.info("========== 获取Token(appTicket方式) ==========");
        log.info("appKey: {}", properties.getAppKey());
        log.info("appTicket: {}...",
                appTicket.length() > 15 ? appTicket.substring(0, 15) : appTicket);

        try {
            // 构建请求体
            Map<String, String> requestBody = new HashMap<>();
            requestBody.put("appTicket", appTicket);
            requestBody.put("certificate", properties.getCertificate());

            // 构建请求头
            HttpHeaders headers = new HttpHeaders();
            headers.set("appKey", properties.getAppKey());
            headers.set("appSecret", properties.getAppSecret());
            headers.setContentType(MediaType.APPLICATION_JSON);

            HttpEntity<Map> request = new HttpEntity<>(requestBody, headers);
            String url = properties.getBaseUrl() + "/v1/common/auth/selfBuiltApp/generateToken";

            ResponseEntity<Map> response = restTemplate.postForEntity(url, request, Map.class);

            if (response != null && response.getStatusCode().is2xxSuccessful()) {
                Map<String, Object> body = response.getBody();

                if (body != null) {
                    Boolean result = (Boolean) body.get("result");
                    if (result != null && result) {
                        Map<String, Object> value = (Map<String, Object>) body.get("value");
                        if (value != null) {
                            accessToken = (String) value.get("accessToken");
                            refreshToken = (String) value.get("refreshToken");

                            Object expiresInObj = value.get("expiresIn");
                            Long expiresIn = expiresInObj != null
                                    ? Long.parseLong(String.valueOf(expiresInObj))
                                    : 7200L;
                            tokenExpireTime = LocalDateTime.now().plusSeconds(expiresIn);

                            log.info("Token获取成功!");
                            log.info("openToken: {}", accessToken);
                            log.info("有效期: {} 秒，过期时间: {}", expiresIn, tokenExpireTime);
                            return;
                        }
                    } else {
                        Map<String, Object> error = (Map<String, Object>) body.get("error");
                        String errorMsg = error != null ? String.valueOf(error.get("msg")) : "未知错误";
                        log.error("Token获取失败: {}", errorMsg);
                        throw new RuntimeException("Token获取失败: " + errorMsg);
                    }
                }
            }

            log.error("Token获取失败: HTTP {}", response != null ? response.getStatusCode() : "无响应");
            throw new RuntimeException("Token获取失败");

        } catch (Exception e) {
            log.error("获取Token异常: {}", e.getMessage());
            throw new RuntimeException("获取Token异常: " + e.getMessage(), e);
        }
    }

    /**
     * 使用refreshToken刷新accessToken
     * <p>
     * 接口: GET /auth/v2/refreshToken?grantType=refresh_token&refreshToken=...
     * 请求头: appKey, appSecret
     * </p>
     */
    @SuppressWarnings("unchecked")
    private void refreshAccessToken() {
        log.info("========== 刷新Token(refreshToken方式) ==========");

        try {
            String url = properties.getBaseUrl() + "/auth/v2/refreshToken"
                    + "?grantType=refresh_token&refreshToken=" + refreshToken;

            HttpHeaders headers = new HttpHeaders();
            headers.set("appKey", properties.getAppKey());
            headers.set("appSecret", properties.getAppSecret());
            headers.setContentType(MediaType.APPLICATION_JSON);

            HttpEntity<Void> request = new HttpEntity<>(headers);
            ResponseEntity<Map> response = restTemplate.exchange(url, HttpMethod.GET, request, Map.class);

            if (response != null && response.getStatusCode().is2xxSuccessful()) {
                Map<String, Object> body = response.getBody();
                if (body != null && "200".equals(String.valueOf(body.get("code")))) {
                    Map<String, Object> result = (Map<String, Object>) body.get("result");
                    if (result != null) {
                        accessToken = (String) result.get("access_token");
                        refreshToken = (String) result.get("refresh_token");

                        Long expiresIn = Long.parseLong(String.valueOf(result.get("expires_in")));
                        tokenExpireTime = LocalDateTime.now().plusSeconds(expiresIn);

                        log.info("Token刷新成功! 有效期: {} 秒", expiresIn);
                        return;
                    }
                }
            }

            log.error("Token刷新失败");
            throw new RuntimeException("Token刷新失败");

        } catch (Exception e) {
            log.error("刷新Token异常: {}", e.getMessage());
            throw new RuntimeException("刷新Token异常", e);
        }
    }

    /**
     * 构建T+API通用请求头
     * <p>
     * 包含: Content-Type, appKey, appSecret, openToken, book-id
     * </p>
     *
     * @return HTTP请求头
     */
    private HttpHeaders buildCommonHeaders() {
        ensureTokenValid();

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("appKey", properties.getAppKey());
        headers.set("appSecret", properties.getAppSecret());
        headers.set("openToken", accessToken);
        if (properties.getBookId() != null && !properties.getBookId().isEmpty()) {
            headers.set("book-id", properties.getBookId());
        }
        return headers;
    }

    /**
     * 创建T+调拨单
     * <p>
     * 调用POST /tplus/api/v2/TransVoucherOpenApi/Create接口，
     * 在T+系统中新增一张调拨单。
     * </p>
     *
     * @param request 调拨单创建请求体(包含dto)
     * @return 创建结果(true=成功, false=失败)
     */
    public boolean createTransferVoucher(TransferVoucherRequest request) {
        String url = properties.getBaseUrl() + "/tplus/api/v2/TransVoucherOpenApi/Create";
        log.info("调用T+调拨单创建接口: {}", url);
        log.debug("调拨单请求体: ExternalCode={}",
                request.getDto() != null ? request.getDto().getExternalCode() : null);

        try {
            HttpHeaders headers = buildCommonHeaders();
            final String requestBodyStr = objectMapper.writeValueAsString(request);

            // 打印完整请求体便于调试
            log.info("T+请求体JSON: {}", requestBodyStr);

            // 使用restTemplate.execute以便更好地控制请求和响应处理
            String responseBody = restTemplate.execute(url, HttpMethod.POST,
                    requestCallback -> {
                        headers.forEach((key, values) -> values.forEach(value ->
                                requestCallback.getHeaders().add(key, value)));
                        java.io.OutputStream out = requestCallback.getBody();
                        out.write(requestBodyStr.getBytes("UTF-8"));
                        out.flush();
                    },
                    response -> {
                        int statusCode = response.getRawStatusCode();
                        String body = org.springframework.util.StreamUtils.copyToString(
                                response.getBody(), java.nio.charset.StandardCharsets.UTF_8);
                        log.info("T+响应: HTTP {}, body={}", statusCode, body);
                        return body;
                    });

            // 判断成功: T+返回code="0"表示成功
            if (responseBody != null) {
                try {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> respMap = objectMapper.readValue(responseBody, Map.class);
                    String code = respMap.get("code") != null ? String.valueOf(respMap.get("code")) : null;
                    if ("0".equals(code)) {
                        log.info("T+调拨单创建成功: ExternalCode={}",
                                request.getDto() != null ? request.getDto().getExternalCode() : null);
                        return true;
                    } else {
                        log.error("T+调拨单创建失败: code={}, message={}",
                                code, respMap.get("message"));
                        return false;
                    }
                } catch (Exception parseEx) {
                    log.error("解析T+响应失败: {}", parseEx.getMessage());
                    return false;
                }
            }
            return false;

        } catch (Exception e) {
            log.error("T+调拨单创建异常: ExternalCode={}, error={}",
                    request.getDto() != null ? request.getDto().getExternalCode() : null,
                    e.getMessage(), e);
            return false;
        }
    }

    /**
     * 调用任意T+ POST接口，返回解析后的JSON
     * <p>
     * 复用现有Token与公共请求头，供批次毛利模块的查询/保存接口使用。
     * </p>
     *
     * @param path 接口路径，如 /tplus/api/v2/VoucherAPIService/Save
     * @param body 请求体，可为Map或任意可序列化对象
     * @return 响应JSON
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> postJson(String path, Object body) {
        String url = path.startsWith("http") ? path : properties.getBaseUrl() + path;
        HttpHeaders headers = buildCommonHeaders();

        try {
            HttpEntity<Object> request = new HttpEntity<>(body, headers);
            ResponseEntity<String> response = openApiRestTemplate.postForEntity(url, request, String.class);
            String responseBody = response.getBody();
            if (responseBody == null || responseBody.trim().isEmpty()) {
                throw new RuntimeException("T+接口无响应内容: " + path);
            }
            log.debug("T+接口 {} 返回: {}", path, responseBody);
            return objectMapper.readValue(responseBody, Map.class);
        } catch (org.springframework.web.client.HttpStatusCodeException e) {
            log.error("T+接口HTTP异常: path={}, status={}, body={}",
                    path, e.getRawStatusCode(), e.getResponseBodyAsString());
            throw new RuntimeException("T+接口HTTP " + e.getRawStatusCode()
                    + ": " + e.getResponseBodyAsString(), e);
        } catch (Exception e) {
            log.error("调用T+接口异常: path={}, error={}", path, e.getMessage());
            throw new RuntimeException("调用T+接口异常: " + e.getMessage(), e);
        }
    }

    /**
     * 检查Token是否有效
     *
     * @return true=Token有效
     */
    public boolean isTokenValid() {
        return accessToken != null && tokenExpireTime != null
                && LocalDateTime.now().isBefore(tokenExpireTime);
    }

    /**
     * 获取当前accessToken(仅供调试用)
     *
     * @return accessToken
     */
    public String getAccessTokenDirect() {
        return accessToken;
    }

    /**
     * 获取Token过期时间(仅供调试用)
     *
     * @return 过期时间
     */
    public LocalDateTime getTokenExpireTime() {
        return tokenExpireTime;
    }
}
