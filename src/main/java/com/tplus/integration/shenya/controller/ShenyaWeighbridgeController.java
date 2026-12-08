package com.tplus.integration.shenya.controller;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tplus.integration.shenya.model.ApiResponse;
import com.tplus.integration.shenya.model.WeighUploadRequest;
import com.tplus.integration.shenya.model.WeighUploadResult;
import com.tplus.integration.shenya.service.ServerSigner;
import com.tplus.integration.shenya.service.WeighbridgeIngestService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.Map;

/**
 * 称重数据接收接口
 * <p>
 * 由称重电脑上的采集器(weight20-collector)定时调用，推送最近的称重记录。
 * POST /shenya/weighbridge/upload - 批量上传(HMAC签名校验)
 * GET  /shenya/weighbridge/ping   - 连通性检查
 * </p>
 */
@Slf4j
@RestController
@RequestMapping("/shenya/weighbridge")
@RequiredArgsConstructor
public class ShenyaWeighbridgeController {

    private final ServerSigner serverSigner;
    private final WeighbridgeIngestService ingestService;

    private static final ObjectMapper objectMapper = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /**
     * 批量上传称重记录
     *
     * @param body      原始请求体
     * @param client    客户端标识
     * @param timestamp 毫秒时间戳
     * @param nonce     随机串
     * @param sign      签名
     * @return 入库统计
     */
    @PostMapping("/upload")
    public ResponseEntity<ApiResponse<?>> upload(
            @RequestBody(required = false) byte[] body,
            @RequestHeader(value = "X-Sy-Client", required = false) String client,
            @RequestHeader(value = "X-Sy-Timestamp", required = false) String timestamp,
            @RequestHeader(value = "X-Sy-Nonce", required = false) String nonce,
            @RequestHeader(value = "X-Sy-Sign", required = false) String sign) {

        if (body == null || body.length == 0) {
            return ResponseEntity.badRequest().body(ApiResponse.fail(400, "请求体为空"));
        }

        String verifyError = serverSigner.verify(body, client, timestamp, nonce, sign);
        if (verifyError != null) {
            log.warn("称重数据上传被拒绝: {}, client={}, bodyLength={}", verifyError, client, body.length);
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(ApiResponse.fail(401, verifyError));
        }

        WeighUploadRequest request;
        try {
            request = objectMapper.readValue(body, WeighUploadRequest.class);
        } catch (Exception e) {
            log.warn("称重数据上传JSON解析失败: {}", e.getMessage());
            return ResponseEntity.badRequest().body(ApiResponse.fail(400, "JSON格式错误: " + e.getMessage()));
        }

        WeighUploadResult result = ingestService.ingest(request);
        return ResponseEntity.ok(ApiResponse.ok(result));
    }

    /**
     * 连通性检查(采集器自检、部署验证用)
     */
    @GetMapping("/ping")
    public ApiResponse<Map<String, Object>> ping() {
        Map<String, Object> data = new HashMap<>();
        data.put("service", "shenya-weighbridge");
        data.put("serverTime", LocalDateTime.now().format(FMT));
        data.put("status", "UP");
        return ApiResponse.ok(data);
    }
}
