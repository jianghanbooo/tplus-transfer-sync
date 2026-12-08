package com.tplus.integration.shenya.batch.controller;

import com.tplus.integration.client.TplusTransferClient;
import com.tplus.integration.shenya.batch.BatchFieldCodes;
import com.tplus.integration.shenya.batch.entity.BatchManualEntry;
import com.tplus.integration.shenya.batch.entity.BatchPushLog;
import com.tplus.integration.shenya.batch.model.BatchPushResult;
import com.tplus.integration.shenya.batch.model.BatchRow;
import com.tplus.integration.shenya.batch.repository.BatchManualEntryRepository;
import com.tplus.integration.shenya.batch.repository.BatchPushLogRepository;
import com.tplus.integration.shenya.batch.service.BatchAggregationService;
import com.tplus.integration.shenya.batch.service.BatchScheduler;
import com.tplus.integration.shenya.batch.service.BatchTplusEnrichmentService;
import com.tplus.integration.shenya.batch.service.BatchVoucherService;
import com.tplus.integration.shenya.config.ShenyaProperties;
import com.tplus.integration.shenya.model.ApiResponse;
import com.tplus.integration.shenya.repository.WeighRecordRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 批次单生成/补录/推送接口
 * <p>
 * 口令使用 shenya.weighbridge.debug-token。
 * 推送必须带 confirm=yes。
 * </p>
 */
@Slf4j
@RestController
@RequestMapping("/shenya/batch")
@RequiredArgsConstructor
public class ShenyaBatchController {

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final BatchVoucherService voucherService;
    private final BatchAggregationService aggregationService;
    private final BatchTplusEnrichmentService enrichmentService;
    private final BatchScheduler batchScheduler;
    private final BatchManualEntryRepository manualRepository;
    private final BatchPushLogRepository pushLogRepository;
    private final WeighRecordRepository weighRecordRepository;
    private final TplusTransferClient tplusClient;
    private final ShenyaProperties properties;

    // ------------------------------------------------------------------
    // 预览
    // ------------------------------------------------------------------

    @GetMapping("/preview")
    public ResponseEntity<?> preview(
            @RequestParam(required = false) String date,
            @RequestParam(required = false) String token,
            @RequestParam(required = false) String format,
            @RequestParam(required = false) String batch,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(required = false, defaultValue = "false") boolean refresh,
            @RequestHeader(value = "Accept", required = false) String accept) {

        ResponseEntity<?> unauthorized = checkToken(token);
        if (unauthorized != null) {
            return unauthorized;
        }
        LocalDate day = parseDay(date);
        if (day == null) {
            return badRequest("日期格式应为 yyyy-MM-dd");
        }
        LocalDate fromDay;
        LocalDate toDay;
        try {
            fromDay = parseOptionalDate(from);
            toDay = parseOptionalDate(to);
        } catch (Exception e) {
            return badRequest("from/to 日期格式应为 yyyy-MM-dd");
        }

        // 带 batch=批号 时按批号汇总全部称重记录(跨月批次)，否则沿用原按日期窗口
        String batchNo = batch == null ? null : batch.trim();
        boolean batchMode = batchNo != null && !batchNo.isEmpty();
        List<BatchRow> rows = batchMode
                ? voucherService.buildBatchRows(batchNo, day, fromDay, toDay, refresh)
                : voucherService.buildRows(day, fromDay, toDay, refresh);
        boolean asHtml = "html".equalsIgnoreCase(format)
                || (format == null && accept != null && accept.contains("text/html"));
        if (asHtml) {
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType("text/html;charset=UTF-8"))
                    .body(renderPreviewHtml(day, rows, token, from, to, batchNo));
        }

        List<Map<String, Object>> items = new ArrayList<Map<String, Object>>();
        for (BatchRow row : rows) {
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("batchNo", row.getBatchNo());
            item.put("values", row.getValues());
            item.put("warnings", row.getWarnings());
            item.put("pushStatus", row.getPushStatus());
            item.put("pushedVoucherCode", row.getPushedVoucherCode());
            item.put("pushMessage", row.getPushMessage());
            item.put("purchaseHeads", row.getPurchaseHeads());
            item.put("saleHeads", row.getSaleHeads());
            item.put("transferHeads", row.getTransferHeads());
            item.put("completed", row.getCompleted());
            item.put("completionMessage", row.getCompletionMessage());
            items.add(item);
        }
        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("date", day.toString());
        data.put("batchCount", rows.size());
        if (batchMode) {
            data.put("weighRecords", weighRecordRepository.countByBatchNo(batchNo));
        }
        data.put("batches", items);
        return ResponseEntity.ok(ApiResponse.ok(data));
    }

    // ------------------------------------------------------------------
    // 补录
    // ------------------------------------------------------------------

    @GetMapping("/manual")
    public ResponseEntity<?> manual(
            @RequestParam(required = false) String date,
            @RequestParam(required = false) String token,
            @RequestParam(required = false) String saved,
            @RequestParam(required = false) String batch,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(required = false, defaultValue = "false") boolean refresh) {

        ResponseEntity<?> unauthorized = checkToken(token);
        if (unauthorized != null) {
            return unauthorized;
        }
        LocalDate day = parseDay(date);
        if (day == null) {
            return badRequest("日期格式应为 yyyy-MM-dd");
        }
        LocalDate fromDay;
        LocalDate toDay;
        try {
            fromDay = parseOptionalDate(from);
            toDay = parseOptionalDate(to);
        } catch (Exception e) {
            return badRequest("from/to 日期格式应为 yyyy-MM-dd");
        }

        String batchNo = batch == null ? null : batch.trim();
        boolean batchMode = batchNo != null && !batchNo.isEmpty();
        List<BatchRow> rows = batchMode
                ? voucherService.buildBatchRows(batchNo, day, fromDay, toDay, refresh)
                : voucherService.buildRows(day, fromDay, toDay, refresh);
        Map<String, BatchManualEntry> entries = new HashMap<String, BatchManualEntry>();
        for (BatchManualEntry entry : manualRepository.findAll()) {
            entries.put(entry.getBatchNo(), entry);
        }
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("text/html;charset=UTF-8"))
                .body(renderManualHtml(day, rows, entries, "1".equals(saved), token,
                        from, to, batchNo));
    }

    @PostMapping("/manual")
    public ResponseEntity<?> saveManual(
            @RequestParam(required = false) String date,
            @RequestParam(required = false) String token,
            @RequestParam(required = false) String batch,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam Map<String, String> params,
            @RequestHeader(value = "Accept", required = false) String accept) {

        ResponseEntity<?> unauthorized = checkToken(token);
        if (unauthorized != null) {
            return unauthorized;
        }
        LocalDate day = parseDay(date);
        if (day == null) {
            return badRequest("日期格式应为 yyyy-MM-dd");
        }

        Map<String, Map<String, String>> byBatch = new HashMap<String, Map<String, String>>();
        for (Map.Entry<String, String> entry : params.entrySet()) {
            String key = entry.getKey();
            if (!key.startsWith("f_") || key.indexOf("__") < 0) {
                continue;
            }
            String body = key.substring(2);
            int split = body.lastIndexOf("__");
            String batchNo = body.substring(0, split);
            String field = body.substring(split + 2);
            Map<String, String> values = byBatch.get(batchNo);
            if (values == null) {
                values = new HashMap<String, String>();
                byBatch.put(batchNo, values);
            }
            values.put(field, entry.getValue());
        }

        LocalDateTime now = LocalDateTime.now();
        for (Map.Entry<String, Map<String, String>> item : byBatch.entrySet()) {
            Map<String, String> values = item.getValue();
            BatchManualEntry manual = manualRepository.findById(item.getKey())
                    .orElseGet(BatchManualEntry::new);
            manual.setBatchNo(item.getKey());
            manual.setTransportFee(dec(values.get("ysf")));
            manual.setWeightAward(dec(values.get("dcj")));
            manual.setReferralFee(dec(values.get("jsf")));
            manual.setOtherExpense(dec(values.get("qtkz")));
            manual.setDeadPigs(dec(values.get("sjz")));
            manual.setPayMethod(text(values.get("zffs")));
            manual.setInvoiceDate(text(values.get("kprq")));
            manual.setOriginPlace(text(values.get("sfd")));
            manual.setMileage(dec(values.get("gls")));
            manual.setSupplierName(text(values.get("gys")));
            manual.setPlateNo(text(values.get("cph")));
            manual.setHeads(dec(values.get("jhts")));
            manual.setPurchaseWeight(dec(values.get("gjzl")));
            manual.setPurchasePrice(dec(values.get("gjdj")));
            manual.setFinishedWeight(dec(values.get("zzlfgh")));
            manual.setWhiteBarAmount(dec(values.get("btxsje")));
            manual.setUpdatedAt(now);
            manualRepository.save(manual);
        }
        log.info("批次补录保存: 日期={}, 批次数={}", day, byBatch.size());

        if (accept != null && accept.contains("text/html")) {
            String location = "/shenya/batch/manual?date=" + day
                    + "&token=" + url(token) + "&saved=1";
            if (batch != null && !batch.trim().isEmpty()) {
                location += "&batch=" + url(batch.trim());
            }
            if (from != null && !from.trim().isEmpty()) {
                location += "&from=" + url(from);
            }
            if (to != null && !to.trim().isEmpty()) {
                location += "&to=" + url(to);
            }
            return ResponseEntity.status(HttpStatus.FOUND)
                    .header("Location", location)
                    .build();
        }
        return ResponseEntity.ok(ApiResponse.ok("已保存 " + byBatch.size() + " 个批次"));
    }

    // ------------------------------------------------------------------
    // 推送
    // ------------------------------------------------------------------

    /**
     * 查看将要发送给T+的JSON(不实际推送)
     */
    @GetMapping("/payload")
    public ResponseEntity<?> payload(
            @RequestParam(required = false) String date,
            @RequestParam(required = false) String token,
            @RequestParam(required = false) String batch,
            @RequestParam(required = false) String format,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(required = false, defaultValue = "false") boolean refresh,
            @RequestHeader(value = "Accept", required = false) String accept) {

        ResponseEntity<?> unauthorized = checkToken(token);
        if (unauthorized != null) {
            return unauthorized;
        }
        LocalDate day = parseDay(date);
        if (day == null) {
            return badRequest("日期格式应为 yyyy-MM-dd");
        }
        LocalDate fromDay;
        LocalDate toDay;
        try {
            fromDay = parseOptionalDate(from);
            toDay = parseOptionalDate(to);
        } catch (Exception e) {
            return badRequest("from/to 日期格式应为 yyyy-MM-dd");
        }
        List<Object> payloads = new ArrayList<Object>();
        String batchNo = batch == null ? null : batch.trim();
        boolean batchMode = batchNo != null && !batchNo.isEmpty();
        List<BatchRow> rows = batchMode
                ? voucherService.buildBatchRows(batchNo, day, fromDay, toDay, refresh)
                : voucherService.buildRows(day, fromDay, toDay, refresh);
        for (BatchRow row : rows) {
            if (!batchMode && batch != null && !batch.trim().isEmpty()
                    && !batch.trim().equals(row.getBatchNo())) {
                continue;
            }
            payloads.add(voucherService.buildSavePayload(row, day));
        }

        boolean asHtml = "html".equalsIgnoreCase(format)
                || (format == null && accept != null && accept.contains("text/html"));
        if (asHtml) {
            try {
                String json = new com.fasterxml.jackson.databind.ObjectMapper()
                        .writerWithDefaultPrettyPrinter().writeValueAsString(payloads);
                return ResponseEntity.ok()
                        .contentType(MediaType.parseMediaType("text/html;charset=UTF-8"))
                        .body("<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"UTF-8\">"
                                + "<title>批次单请求体 " + day + "</title><style>"
                                + "body{font-family:Consolas,Menlo,monospace;margin:20px;}"
                                + "pre{background:#f6f8fa;padding:14px;border:1px solid #d0d7de;"
                                + "overflow:auto;font-size:12px;line-height:1.6;}</style></head><body>"
                                + "<h2>批次单请求体 " + day + "（不会推送）</h2><pre>"
                                + escape(json) + "</pre></body></html>");
            } catch (Exception e) {
                return badRequest("生成请求体失败: " + e.getMessage());
            }
        }
        return ResponseEntity.ok(ApiResponse.ok(payloads));
    }

    @RequestMapping(value = "/push", method = {org.springframework.web.bind.annotation.RequestMethod.GET,
            org.springframework.web.bind.annotation.RequestMethod.POST})
    public ResponseEntity<?> push(
            @RequestParam(required = false) String date,
            @RequestParam(required = false) String token,
            @RequestParam(required = false) String batch,
            @RequestParam(required = false, defaultValue = "false") boolean force,
            @RequestParam(required = false, defaultValue = "false") boolean allowIncomplete,
            @RequestParam(required = false) String confirm,
            @RequestParam(required = false) String format,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(required = false, defaultValue = "false") boolean refresh,
            @RequestHeader(value = "Accept", required = false) String accept) {

        ResponseEntity<?> unauthorized = checkToken(token);
        if (unauthorized != null) {
            return unauthorized;
        }
        if (!"yes".equalsIgnoreCase(confirm)) {
            return badRequest("推送会写入T+，请加 confirm=yes 确认");
        }
        LocalDate day = parseDay(date);
        if (day == null) {
            return badRequest("日期格式应为 yyyy-MM-dd");
        }
        LocalDate fromDay;
        LocalDate toDay;
        try {
            fromDay = parseOptionalDate(from);
            toDay = parseOptionalDate(to);
        } catch (Exception e) {
            return badRequest("from/to 日期格式应为 yyyy-MM-dd");
        }

        // 带 batch=批号 时按批号汇总全部称重记录后推送(与日期窗口无关)
        // 指定批号是明确的"现在就推这一单"，不受历史推送记录限制，每次都会真正推送；
        // 不指定批号的按日期批量推送仍受 force 保护，避免误推整天造成重复单据。
        String batchNo = batch == null ? null : batch.trim();
        boolean batchSpecified = batchNo != null && !batchNo.isEmpty();
        boolean effectiveForce = force || batchSpecified;
        BatchPushResult result = batchSpecified
                ? voucherService.pushBatch(batchNo, day, effectiveForce, fromDay, toDay, refresh, allowIncomplete)
                : voucherService.push(day, null, effectiveForce, fromDay, toDay, refresh, allowIncomplete);
        boolean asHtml = "html".equalsIgnoreCase(format)
                || (format == null && accept != null && accept.contains("text/html"));
        if (asHtml) {
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType("text/html;charset=UTF-8"))
                    .body(renderPushHtml(day, result, token, from, to, batchNo));
        }
        return ResponseEntity.ok(ApiResponse.ok(result));
    }

    /**
     * 手动触发一次批次完成检查(与每天10:00定时任务同一逻辑)。
     * auto-push=false 时只检查并输出日志，不写T+；需 confirm=yes。
     * 同步执行，耗时取决于候选批次取数，建议轮询日志或稍后看预览。
     */
    @GetMapping("/check")
    public ResponseEntity<?> checkNow(
            @RequestParam(required = false) String token,
            @RequestParam(defaultValue = "no") String confirm) {
        ResponseEntity<?> unauthorized = checkToken(token);
        if (unauthorized != null) {
            return unauthorized;
        }
        if (!"yes".equalsIgnoreCase(confirm)) {
            return badRequest("会扫描并判定批次完成，请加 confirm=yes 确认");
        }
        if (batchScheduler.isRunning()) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(ApiResponse.fail(409, "已有批次检查/取数正在进行中，请稍后再试"));
        }
        batchScheduler.scheduledGenerate();
        return ResponseEntity.ok(ApiResponse.ok(
                "批次完成检查已执行，结果见 logs/tplus-all.log 中「批次完成检查」段落和 /shenya/batch/preview"));
    }

    /**
     * 清除某批号的推送记录，让定时任务重新检查/推送。
     * 用于 T+ 里删除旧单后重新生成，需 confirm=yes。
     */
    @GetMapping("/reset")
    public ResponseEntity<?> resetPushLog(
            @RequestParam(required = false) String token,
            @RequestParam(required = false) String batch,
            @RequestParam(defaultValue = "no") String confirm) {
        ResponseEntity<?> unauthorized = checkToken(token);
        if (unauthorized != null) {
            return unauthorized;
        }
        if (!"yes".equalsIgnoreCase(confirm)) {
            return badRequest("会删除该批号的推送记录，请加 confirm=yes 确认");
        }
        if (batch == null || batch.trim().isEmpty()) {
            return badRequest("请传 batch=批号");
        }
        int deleted = pushLogRepository.deleteByBatchNo(batch.trim());
        return ResponseEntity.ok(ApiResponse.ok("已清除批号 " + batch.trim() + " 的推送记录 "
                + deleted + " 条，定时任务会重新检查该批号"));
    }

    // ------------------------------------------------------------------
    // 诊断
    // ------------------------------------------------------------------

    /**
     * T+接口诊断
     * <p>
     * what=toplist|topfields|columnset|searchitems|purchase|product|sale|transfer|purchasedto|productdto|saledto|transferdto
     * </p>
     */
    @GetMapping("/probe")
    public ResponseEntity<?> probe(
            @RequestParam(required = false) String token,
            @RequestParam(required = false, defaultValue = "toplist") String what,
            @RequestParam(required = false) String bizCode,
            @RequestParam(required = false) String voucherId,
            @RequestParam(required = false) String dateFrom,
            @RequestParam(required = false) String dateTo,
            @RequestParam(required = false) String kind,
            @RequestParam(required = false) String batchKey,
            @RequestParam(required = false) String batch,
            @RequestParam(required = false) String pageIndex,
            @RequestParam(required = false) String pageSize) {

        ResponseEntity<?> unauthorized = checkToken(token);
        if (unauthorized != null) {
            return unauthorized;
        }

        try {
            Map<String, Object> data = new LinkedHashMap<String, Object>();
            if ("toplist".equals(what)) {
                data = tplusClient.postJson("/tplus/api/v2/topvoucher/GetTopVoucherList",
                        new LinkedHashMap<String, Object>());
            } else if ("topfields".equals(what)) {
                data = tplusClient.postJson("/tplus/api/v2/topvoucher/GetTopVoucherFields",
                        new LinkedHashMap<String, Object>());
            } else if ("columnset".equals(what)) {
                data = tplusClient.postJson("/tplus/api/v2/VoucherAPIService/GetColumnSetByBizCode",
                        bizCodeBody(bizCode));
            } else if ("searchitems".equals(what)) {
                data = tplusClient.postJson("/tplus/api/v2/VoucherAPIService/GetSearchItemByBizCode",
                        bizCodeBody(bizCode));
            } else if ("purchase".equals(what)) {
                LocalDate[] range = probeRange(dateFrom, dateTo);
                List<String> ids = enrichmentService.findVoucherIds(
                        properties.getBatch().getPurchaseListPath(), "PurchaseArrival", range[0], range[1]);
                data.put("ids", ids);
            } else if ("product".equals(what)) {
                LocalDate[] range = probeRange(dateFrom, dateTo);
                List<String> ids = enrichmentService.findVoucherIds(
                        properties.getBatch().getProductListPath(), "RDRecord", range[0], range[1]);
                data.put("ids", ids);
            } else if ("sale".equals(what)) {
                LocalDate[] range = probeRange(dateFrom, dateTo);
                List<String> ids = enrichmentService.findVoucherIds(
                        properties.getBatch().getSaleListPath(), "SaleDelivery", range[0], range[1]);
                data.put("ids", ids);
            } else if ("transfer".equals(what)) {
                LocalDate[] range = probeRange(dateFrom, dateTo);
                List<String> ids = enrichmentService.findVoucherIds(
                        properties.getBatch().getTransferListPath(),
                        properties.getBatch().getTransferRoot(), range[0], range[1]);
                data.put("ids", ids);
            } else if ("listraw".equals(what)) {
                data = rawListQuery(kind, dateFrom, dateTo, batchKey, batch, pageIndex, pageSize);
            } else if ("stats".equals(what)) {
                data = enrichmentService.stats();
            } else if ("purchasedto".equals(what)) {
                data = enrichmentService.getVoucherDto(
                        properties.getBatch().getPurchaseDtoPath(), voucherId);
            } else if ("productdto".equals(what)) {
                data = enrichmentService.getVoucherDto(
                        properties.getBatch().getProductDtoPath(), voucherId);
            } else if ("saledto".equals(what)) {
                data = enrichmentService.getVoucherDto(
                        properties.getBatch().getSaleDtoPath(), voucherId);
            } else if ("transferdto".equals(what)) {
                data = enrichmentService.getVoucherDto(
                        properties.getBatch().getTransferDtoPath(), voucherId);
            } else {
                return badRequest("不支持的诊断类型: " + what);
            }
            return ResponseEntity.ok(ApiResponse.ok(data));
        } catch (Exception e) {
            log.error("T+诊断失败: what={}, error={}", what, e.getMessage(), e);
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                    .body(ApiResponse.fail(502, e.getMessage()));
        }
    }

    /**
     * 批次单明细字段定义(编码/中文标题/是否数值)，供完工工具渲染表头
     */
    @GetMapping("/fields")
    public ResponseEntity<?> fields(@RequestParam(required = false) String token) {
        ResponseEntity<?> unauthorized = checkToken(token);
        if (unauthorized != null) {
            return unauthorized;
        }
        List<Map<String, Object>> fields = new ArrayList<Map<String, Object>>();
        for (Map.Entry<String, String> entry : BatchFieldCodes.TITLES.entrySet()) {
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("code", entry.getKey());
            item.put("title", entry.getValue());
            item.put("numeric", BatchFieldCodes.NUMERIC.contains(entry.getKey()));
            fields.add(item);
        }
        return ResponseEntity.ok(ApiResponse.ok(fields));
    }

    /**
     * 待生成批次列表: 按批号汇总称重记录(不限日期窗口)，不调用 T+
     */
    @GetMapping("/pending")
    public ResponseEntity<?> pending(
            @RequestParam(required = false) String token,
            @RequestParam(required = false, defaultValue = "365") int days,
            @RequestParam(required = false) String format,
            @RequestHeader(value = "Accept", required = false) String accept) {

        ResponseEntity<?> unauthorized = checkToken(token);
        if (unauthorized != null) {
            return unauthorized;
        }
        LocalDate since = LocalDate.now().minusDays(Math.max(1, days));
        Set<String> successBatches = new HashSet<String>(pushLogRepository.findSuccessBatchNos());
        List<Map<String, Object>> items = new ArrayList<Map<String, Object>>();
        for (Object[] row : weighRecordRepository.summarizeByBatch()) {
            if (items.size() >= 300) {
                break;
            }
            String batchNo = row[0] == null ? "" : String.valueOf(row[0]).trim();
            if (batchNo.isEmpty()) {
                continue;
            }
            LocalDateTime lastWeigh = toDateTime(row[3]);
            if (lastWeigh != null && lastWeigh.toLocalDate().isBefore(since)) {
                continue;
            }
            LocalDateTime firstWeigh = toDateTime(row[2]);

            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("batchNo", batchNo);
            item.put("records", row[1]);
            item.put("firstWeigh", firstWeigh == null ? null : FMT.format(firstWeigh));
            item.put("lastWeigh", lastWeigh == null ? null : FMT.format(lastWeigh));
            item.put("spanDays", firstWeigh == null || lastWeigh == null ? 0
                    : java.time.temporal.ChronoUnit.DAYS.between(
                    firstWeigh.toLocalDate(), lastWeigh.toLocalDate()) + 1);
            item.put("grossWeight", row[4]);
            item.put("tareWeight", row[5]);
            item.put("netWeight", row[6]);
            if (successBatches.contains(batchNo)) {
                item.put("pushStatus", "SUCCESS");
                pushLogRepository.findTopByBatchNoAndStatusOrderByIdDesc(batchNo, "SUCCESS")
                        .ifPresent(log -> item.put("voucherCode", log.getVoucherCode()));
            } else {
                pushLogRepository.findTopByBatchNoOrderByIdDesc(batchNo).ifPresent(log -> {
                    item.put("pushStatus", log.getStatus());
                    item.put("pushMessage", log.getMessage());
                });
                if (!item.containsKey("pushStatus")) {
                    item.put("pushStatus", "WAITING");
                }
            }
            items.add(item);
        }

        boolean asHtml = "html".equalsIgnoreCase(format)
                || (format == null && accept != null && accept.contains("text/html"));
        if (asHtml) {
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType("text/html;charset=UTF-8"))
                    .body(renderPendingHtml(items, token, days));
        }
        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("since", since.toString());
        data.put("count", items.size());
        data.put("batches", items);
        return ResponseEntity.ok(ApiResponse.ok(data));
    }

    @GetMapping("/logs")
    public ResponseEntity<?> logs(
            @RequestParam(required = false) String date,
            @RequestParam(required = false) String token,
            @RequestParam(required = false) String format,
            @RequestHeader(value = "Accept", required = false) String accept) {

        ResponseEntity<?> unauthorized = checkToken(token);
        if (unauthorized != null) {
            return unauthorized;
        }
        LocalDate day = parseDay(date);
        if (day == null) {
            return badRequest("日期格式应为 yyyy-MM-dd");
        }
        List<BatchPushLog> logs = pushLogRepository.findByBizDateOrderByIdAsc(day);

        boolean asHtml = "html".equalsIgnoreCase(format)
                || (format == null && accept != null && accept.contains("text/html"));
        if (asHtml) {
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType("text/html;charset=UTF-8"))
                    .body(renderLogsHtml(day, logs));
        }
        return ResponseEntity.ok(ApiResponse.ok(logs));
    }

    // ------------------------------------------------------------------
    // HTML渲染
    // ------------------------------------------------------------------

    private String renderPreviewHtml(LocalDate day, List<BatchRow> rows, String token,
                                     String from, String to, String batch) {
        String extra = extraQuery(from, to) + batchQuery(batch);
        String title = batch == null || batch.trim().isEmpty()
                ? "盛亚批次单预览 " + day
                : "盛亚批次单预览 " + batch;
        int pushed = 0;
        int failed = 0;
        int completedCount = 0;
        for (BatchRow row : rows) {
            if ("SUCCESS".equals(row.getPushStatus())) {
                pushed++;
            } else if ("FAILED".equals(row.getPushStatus())) {
                failed++;
            }
            if (Boolean.TRUE.equals(row.getCompleted())) {
                completedCount++;
            }
        }

        StringBuilder html = new StringBuilder(16384);
        html.append("<!DOCTYPE html>\n<html lang=\"zh-CN\">\n<head>\n<meta charset=\"UTF-8\">\n");
        html.append("<title>").append(title).append("</title>\n<style>\n");
        html.append("body{font-family:\"Microsoft YaHei\",Arial,sans-serif;margin:16px;color:#222;}\n");
        html.append("h1{font-size:20px;margin:0 0 6px;}\n");
        html.append(".summary{color:#555;line-height:1.9;margin-bottom:10px;}\n");
        html.append(".summary b{color:#000;}\n");
        html.append(".links a{margin-right:14px;color:#0b5fff;text-decoration:none;}\n");
        html.append(".scroll{overflow-x:auto;border:1px solid #d0d7de;}\n");
        html.append("table{border-collapse:collapse;font-size:12px;}\n");
        html.append("th,td{border:1px solid #d0d7de;padding:4px 6px;white-space:nowrap;text-align:right;}\n");
        html.append("th{background:#f2f4f7;text-align:center;position:sticky;top:0;}\n");
        html.append("td.text{text-align:left;}\n");
        html.append("tr:nth-child(even) td{background:#fafbfc;}\n");
        html.append("td.empty{background:#fff3cd;}\n");
        html.append("td.warn{color:#a15c00;text-align:left;white-space:normal;max-width:260px;}\n");
        html.append(".badge{padding:1px 6px;border-radius:8px;font-size:11px;}\n");
        html.append(".ok{background:#dafbe1;color:#116329;}.fail{background:#ffebe9;color:#82071e;}\n");
        html.append(".wait{background:#eaeef2;color:#57606a;}.done{background:#ddf4ff;color:#0a3069;}\n");
        html.append("</style>\n</head>\n<body>\n");
        html.append("<h1>").append(escape(title)).append("</h1>\n");
        html.append("<div class=\"summary\">");
        if (batch == null || batch.trim().isEmpty()) {
            html.append("统计窗口：<b>")
                    .append(FMT.format(aggregationService.window(day)[0])).append("</b> 至 <b>")
                    .append(FMT.format(aggregationService.window(day)[1])).append("</b>");
        } else {
            html.append("批号：<b>").append(escape(batch)).append("</b>（汇总该批号全部称重记录）");
        }
        html.append("　批次数：<b>").append(rows.size()).append("</b>");
        html.append("　批次完成：<b>").append(completedCount).append("</b>");
        html.append("　未完成：<b>").append(rows.size() - completedCount).append("</b>");
        html.append("　已推送：<b>").append(pushed).append("</b>");
        html.append("　失败：<b>").append(failed).append("</b>");
        if (from != null && !from.trim().isEmpty() || to != null && !to.trim().isEmpty()) {
            html.append("　<span style=\"color:#a15c00\">T+取数范围：")
                    .append(escape(from == null ? "" : from)).append(" ~ ")
                    .append(escape(to == null ? "" : to)).append("（手动指定）</span>");
        }
        html.append("</div>\n");
        html.append("<div class=\"links\">");
        html.append("<a href=\"/shenya/batch/manual?date=").append(day)
                .append("&token=").append(url(token)).append(extra).append("\">去补录</a>");
        html.append("<a href=\"/shenya/batch/logs?date=").append(day)
                .append("&token=").append(url(token)).append("\">推送日志</a>");
        html.append("<a href=\"/shenya/batch/preview?date=").append(day)
                .append("&token=").append(url(token)).append(extra).append("&format=json\">JSON</a>");
        html.append("<a href=\"/shenya/batch/payload?date=").append(day)
                .append("&token=").append(url(token)).append(extra).append("&format=html\">T+请求体</a>");
        html.append("<a href=\"/shenya/batch/pending?token=").append(url(token))
                .append("\">待生成批次</a>");
        html.append("</div>\n");
        html.append("<p class=\"summary\">说明：总销售额目前只含白条销售额(猪头/下水待接入)，当批利润/毛利会偏低。"
                + "黄色单元格=空值；推送需另点接口: ")
                .append("<code>/shenya/batch/push?date=").append(day)
                .append(batch == null || batch.trim().isEmpty() ? ""
                        : "&amp;batch=" + url(batch.trim()))
                .append("&amp;token=***&amp;confirm=yes</code></p>\n");

        html.append("<div class=\"scroll\"><table>\n<thead><tr><th>状态</th>");
        for (String columnTitle : BatchFieldCodes.TITLES.values()) {
            html.append("<th>").append(escape(columnTitle)).append("</th>");
        }
        html.append("<th>提示</th></tr></thead>\n<tbody>\n");

        for (BatchRow row : rows) {
            String status = row.getPushStatus();
            String badge = "等待";
            String css = "wait";
            if ("SUCCESS".equals(status)) {
                badge = "已推送" + (row.getPushedVoucherCode() == null ? "" : " " + row.getPushedVoucherCode());
                css = "ok";
            } else if ("FAILED".equals(status)) {
                badge = "失败";
                css = "fail";
            }
            html.append("<tr><td class=\"text\"><span class=\"badge ").append(css).append("\">")
                    .append(escape(badge)).append("</span>");
            boolean completed = Boolean.TRUE.equals(row.getCompleted());
            html.append(" <span class=\"badge ").append(completed ? "done" : "wait")
                    .append("\" title=\"").append(escape(row.getCompletionMessage())).append("\">")
                    .append(completed ? "已完成" : "未完成").append("</span></td>");
            for (Map.Entry<String, String> field : BatchFieldCodes.TITLES.entrySet()) {
                Object value = row.getValues().get(field.getKey());
                boolean text = !BatchFieldCodes.NUMERIC.contains(field.getKey());
                boolean empty = value == null || String.valueOf(value).trim().isEmpty();
                html.append("<td");
                if (text) {
                    html.append(" class=\"text");
                    if (empty) {
                        html.append(" empty");
                    }
                    html.append("\"");
                } else if (empty) {
                    html.append(" class=\"empty\"");
                }
                html.append(">");
                if (value instanceof BigDecimal) {
                    html.append(escape(((BigDecimal) value).toPlainString()));
                } else if (value != null) {
                    html.append(escape(String.valueOf(value)));
                }
                html.append("</td>");
            }
            html.append("<td class=\"warn\">").append(escape(join(row.getWarnings()))).append("</td></tr>\n");
        }
        html.append("</tbody></table></div>\n");
        html.append("<p class=\"summary\">生成时间：").append(FMT.format(LocalDateTime.now())).append("</p>\n");
        html.append("</body>\n</html>\n");
        return html.toString();
    }

    private String renderManualHtml(LocalDate day, List<BatchRow> rows,
                                    Map<String, BatchManualEntry> entries, boolean saved, String token,
                                    String from, String to, String batch) {
        String extra = extraQuery(from, to) + batchQuery(batch);
        String title = batch == null || batch.trim().isEmpty()
                ? "盛亚批次补录 " + day
                : "盛亚批次补录 " + batch;
        StringBuilder html = new StringBuilder(24576);
        html.append("<!DOCTYPE html>\n<html lang=\"zh-CN\">\n<head>\n<meta charset=\"UTF-8\">\n");
        html.append("<title>盛亚批次补录 ").append(day).append("</title>\n<style>\n");
        html.append("body{font-family:\"Microsoft YaHei\",Arial,sans-serif;margin:16px;color:#222;}\n");
        html.append("h1{font-size:20px;margin:0 0 6px;}\n");
        html.append(".tip{color:#555;line-height:1.8;margin-bottom:10px;}\n");
        html.append(".saved{background:#dafbe1;color:#116329;padding:8px 12px;border-radius:4px;margin-bottom:10px;}\n");
        html.append(".scroll{overflow-x:auto;border:1px solid #d0d7de;}\n");
        html.append("table{border-collapse:collapse;font-size:12px;}\n");
        html.append("th,td{border:1px solid #d0d7de;padding:4px 6px;white-space:nowrap;}\n");
        html.append("th{background:#f2f4f7;position:sticky;top:0;}\n");
        html.append("input{width:92px;padding:2px 4px;border:1px solid #c9d1d9;border-radius:3px;font-size:12px;}\n");
        html.append("input.wide{width:130px;}\n");
        html.append("input.date{width:110px;}\n");
        html.append("tr:nth-child(even) td{background:#fafbfc;}\n");
        html.append("button{margin-top:14px;padding:8px 22px;font-size:14px;background:#0b5fff;color:#fff;border:0;border-radius:4px;cursor:pointer;}\n");
        html.append("a{color:#0b5fff;}\n");
        html.append("</style>\n</head>\n<body>\n");
        html.append("<h1>").append(escape(title)).append("</h1>\n");
        if (saved) {
            html.append("<div class=\"saved\">已保存。重新生成预览即可看到更新后的结果。</div>\n");
        }
        html.append("<div class=\"tip\">7项必填(运输费/掉秤奖/介绍费/其他开支/死急宰/支付方式/开票日期)未填按0或空计算；"
                + "右侧灰字是自动取数，若要覆盖请在框内填写。批号：")
                .append(rows.size()).append(" 个。 <a href=\"/shenya/batch/preview?date=")
                .append(day).append("&token=").append(url(token)).append(extra)
                .append("\">返回预览</a></div>\n");

        html.append("<form method=\"post\" action=\"/shenya/batch/manual\">\n");
        html.append("<input type=\"hidden\" name=\"date\" value=\"").append(day).append("\">\n");
        html.append("<input type=\"hidden\" name=\"token\" value=\"").append(escape(token)).append("\">\n");
        if (batch != null && !batch.trim().isEmpty()) {
            html.append("<input type=\"hidden\" name=\"batch\" value=\"").append(escape(batch)).append("\">\n");
        }
        if (from != null && !from.trim().isEmpty()) {
            html.append("<input type=\"hidden\" name=\"from\" value=\"").append(escape(from)).append("\">\n");
        }
        if (to != null && !to.trim().isEmpty()) {
            html.append("<input type=\"hidden\" name=\"to\" value=\"").append(escape(to)).append("\">\n");
        }
        html.append("<div class=\"scroll\"><table>\n<thead><tr><th>批号</th><th>车牌号</th><th>供应商</th>"
                + "<th>始发地</th><th>公里数</th><th>运输费</th><th>掉秤奖</th><th>介绍费</th><th>其他开支</th>"
                + "<th>死/急宰</th><th>支付方式</th><th>开票日期</th><th>头数</th><th>购进重量</th>"
                + "<th>购进单价</th><th>分割后重量</th><th>白条销售额</th></tr></thead>\n<tbody>\n");

        for (BatchRow row : rows) {
            String rowBatch = row.getBatchNo();
            BatchManualEntry m = entries.get(rowBatch);
            Map<String, Object> v = row.getValues();
            html.append("<tr><td><b>").append(escape(rowBatch)).append("</b></td>");
            input(html, rowBatch, "cph", m == null ? null : m.getPlateNo(), str(v.get("cph")), false, "");
            input(html, rowBatch, "gys", m == null ? null : m.getSupplierName(), str(v.get("gys")), true, "");
            input(html, rowBatch, "sfd", m == null ? null : m.getOriginPlace(), str(v.get("sfd")), true, "");
            input(html, rowBatch, "gls", decText(m == null ? null : m.getMileage()), str(v.get("gls")), false, "");
            input(html, rowBatch, "ysf", decText(m == null ? null : m.getTransportFee()), "", false, "");
            input(html, rowBatch, "dcj", decText(m == null ? null : m.getWeightAward()), "", false, "");
            input(html, rowBatch, "jsf", decText(m == null ? null : m.getReferralFee()), "", false, "");
            input(html, rowBatch, "qtkz", decText(m == null ? null : m.getOtherExpense()), "", false, "");
            input(html, rowBatch, "sjz", decText(m == null ? null : m.getDeadPigs()), "", false, "");
            input(html, rowBatch, "zffs", m == null ? null : m.getPayMethod(), "", true, "");
            input(html, rowBatch, "kprq", m == null ? null : m.getInvoiceDate(), "", false, "date");
            input(html, rowBatch, "jhts", decText(m == null ? null : m.getHeads()), str(v.get("jhts")), false, "");
            input(html, rowBatch, "gjzl", decText(m == null ? null : m.getPurchaseWeight()), str(v.get("gjzl")), false, "");
            input(html, rowBatch, "gjdj", decText(m == null ? null : m.getPurchasePrice()), str(v.get("gjdj")), false, "");
            input(html, rowBatch, "zzlfgh", decText(m == null ? null : m.getFinishedWeight()), str(v.get("zzlfgh")), false, "");
            input(html, rowBatch, "btxsje", decText(m == null ? null : m.getWhiteBarAmount()), str(v.get("btxsje")), false, "");
            html.append("</tr>\n");
        }
        html.append("</tbody></table></div>\n");
        html.append("<button type=\"submit\">保存补录</button>\n</form>\n");
        html.append("<p class=\"tip\">保存后请回到预览核对；确认无误再调用推送接口写入T+。</p>\n");
        html.append("</body>\n</html>\n");
        return html.toString();
    }

    private void input(StringBuilder html, String batch, String field, String value,
                       String placeholder, boolean wide, String extraClass) {
        String name = "f_" + batch + "__" + field;
        html.append("<td><input type=\"text\" name=\"").append(escape(name)).append("\"");
        if (value != null && !value.isEmpty()) {
            html.append(" value=\"").append(escape(value)).append("\"");
        }
        if (placeholder != null && !placeholder.isEmpty()) {
            html.append(" placeholder=\"").append(escape(placeholder)).append("\"");
        }
        if (wide) {
            html.append(" class=\"wide\"");
        } else if ("date".equals(extraClass)) {
            html.append(" class=\"date\" placeholder=\"yyyy-MM-dd\"");
        }
        html.append("></td>");
    }

    private String renderPushHtml(LocalDate day, BatchPushResult result, String token,
                                  String from, String to, String batch) {
        String extra = extraQuery(from, to) + batchQuery(batch);
        StringBuilder html = new StringBuilder(2048);
        html.append("<!DOCTYPE html>\n<html lang=\"zh-CN\">\n<head>\n<meta charset=\"UTF-8\">\n");
        html.append("<title>批次单推送结果 ").append(day).append("</title>\n<style>\n");
        html.append("body{font-family:\"Microsoft YaHei\",Arial,sans-serif;margin:40px;color:#222;}\n");
        html.append("h1{font-size:20px;}li{line-height:1.9;}a{color:#0b5fff;}\n");
        html.append("</style>\n</head>\n<body>\n<h1>批次单推送结果 ").append(day).append("</h1>\n");
        html.append("<p>总数 <b>").append(result.getTotal()).append("</b>，成功 <b>")
                .append(result.getSuccess()).append("</b>，失败 <b>").append(result.getFailed())
                .append("</b>，跳过 <b>").append(result.getSkipped()).append("</b></p>\n<ul>\n");
        for (String message : result.getMessages()) {
            html.append("<li>").append(escape(message)).append("</li>\n");
        }
        html.append("</ul>\n<p><a href=\"/shenya/batch/preview?date=").append(day)
                .append("&token=").append(url(token)).append(extra).append("\">返回预览</a></p>\n");
        html.append("</body>\n</html>\n");
        return html.toString();
    }

    private String renderPendingHtml(List<Map<String, Object>> items, String token, int days) {
        StringBuilder html = new StringBuilder(16384);
        html.append("<!DOCTYPE html>\n<html lang=\"zh-CN\">\n<head>\n<meta charset=\"UTF-8\">\n");
        html.append("<title>待生成批次</title>\n<style>\n");
        html.append("body{font-family:\"Microsoft YaHei\",Arial,sans-serif;margin:16px;color:#222;}\n");
        html.append("h1{font-size:20px;margin:0 0 6px;}\n");
        html.append(".tip{color:#555;line-height:1.8;margin-bottom:10px;}\n");
        html.append(".scroll{overflow-x:auto;border:1px solid #d0d7de;}\n");
        html.append("table{border-collapse:collapse;font-size:12px;}\n");
        html.append("th,td{border:1px solid #d0d7de;padding:5px 8px;white-space:nowrap;text-align:right;}\n");
        html.append("td.text{text-align:left;}\n");
        html.append("th{background:#f2f4f7;text-align:center;position:sticky;top:0;}\n");
        html.append("tr:nth-child(even) td{background:#fafbfc;}\n");
        html.append(".badge{padding:1px 6px;border-radius:8px;font-size:11px;}\n");
        html.append(".ok{background:#dafbe1;color:#116329;}.fail{background:#ffebe9;color:#82071e;}\n");
        html.append(".wait{background:#eaeef2;color:#57606a;}.done{background:#ddf4ff;color:#0a3069;}\n");
        html.append("a{color:#0b5fff;text-decoration:none;}\n");
        html.append("</style>\n</head>\n<body>\n");
        html.append("<h1>待生成批次</h1>\n");
        html.append("<div class=\"tip\">按批号汇总全部称重记录(不限 T+ 取数窗口)，最近称重 ")
                .append(days).append(" 天内的批号，共 <b>").append(items.size())
                .append("</b> 个。点击“预览”查看该批号生成的批次单(会调用 T+ 取数)，"
                        + "确认无误后再推送；已推送成功的批号也不会重复推送。<br>"
                        + "批次跨度数天到数月都支持，只有该批号最后一次称重过去后才会出现在此列表。"
                        + " <a href=\"/shenya/batch/preview?token=").append(url(token))
                .append("\">按日期预览</a></div>\n");

        html.append("<div class=\"scroll\"><table>\n<thead><tr><th>批号</th><th>称重条数</th>"
                + "<th>首次称重</th><th>最近称重</th><th>跨度(天)</th><th>毛重</th><th>皮重</th>"
                + "<th>净重</th><th>状态</th><th>操作</th></tr></thead>\n<tbody>\n");
        for (Map<String, Object> item : items) {
            String batchNo = String.valueOf(item.get("batchNo"));
            String status = String.valueOf(item.get("pushStatus"));
            String badge = "待生成";
            String css = "wait";
            if ("SUCCESS".equals(status)) {
                badge = "已推送" + (item.get("voucherCode") == null ? "" : " " + item.get("voucherCode"));
                css = "ok";
            } else if ("FAILED".equals(status)) {
                badge = "上次失败";
                css = "fail";
            }
            html.append("<tr><td class=\"text\"><b>").append(escape(batchNo)).append("</b></td>")
                    .append("<td>").append(escape(str(item.get("records")))).append("</td>")
                    .append("<td class=\"text\">").append(escape(str(item.get("firstWeigh")))).append("</td>")
                    .append("<td class=\"text\">").append(escape(str(item.get("lastWeigh")))).append("</td>")
                    .append("<td>").append(escape(str(item.get("spanDays")))).append("</td>")
                    .append("<td>").append(escape(str(item.get("grossWeight")))).append("</td>")
                    .append("<td>").append(escape(str(item.get("tareWeight")))).append("</td>")
                    .append("<td>").append(escape(str(item.get("netWeight")))).append("</td>")
                    .append("<td class=\"text\"><span class=\"badge ").append(css).append("\">")
                    .append(escape(badge)).append("</span></td>")
                    .append("<td class=\"text\"><a href=\"/shenya/batch/preview?token=")
                    .append(url(token)).append("&batch=").append(url(batchNo))
                    .append("\">预览</a>　<a href=\"/shenya/batch/manual?token=")
                    .append(url(token)).append("&batch=").append(url(batchNo))
                    .append("\">补录</a></td></tr>\n");
        }
        html.append("</tbody></table></div>\n");
        html.append("<p class=\"tip\">生成时间：").append(FMT.format(LocalDateTime.now()))
                .append("；推送接口必须带 confirm=yes。</p>\n");
        html.append("</body>\n</html>\n");
        return html.toString();
    }

    private String renderLogsHtml(LocalDate day, List<BatchPushLog> logs) {
        StringBuilder html = new StringBuilder(8192);
        html.append("<!DOCTYPE html>\n<html lang=\"zh-CN\">\n<head>\n<meta charset=\"UTF-8\">\n");
        html.append("<title>批次单推送日志 ").append(day).append("</title>\n<style>\n");
        html.append("body{font-family:\"Microsoft YaHei\",Arial,sans-serif;margin:24px;color:#222;}\n");
        html.append("table{border-collapse:collapse;width:100%;font-size:13px;}\n");
        html.append("th,td{border:1px solid #d0d7de;padding:6px 8px;text-align:left;}\n");
        html.append("th{background:#f2f4f7;}\n.ok{color:#116329;}.fail{color:#82071e;}\n");
        html.append("</style>\n</head>\n<body>\n<h1>批次单推送日志 ").append(day).append("</h1>\n");
        html.append("<table><thead><tr><th>批号</th><th>状态</th><th>单据编号</th><th>外部单号</th>"
                + "<th>信息</th><th>时间</th></tr></thead><tbody>\n");
        for (BatchPushLog log : logs) {
            String css = "SUCCESS".equals(log.getStatus()) ? "ok" : "fail";
            html.append("<tr><td>").append(escape(log.getBatchNo())).append("</td><td class=\"")
                    .append(css).append("\">").append(escape(log.getStatus())).append("</td><td>")
                    .append(escape(log.getVoucherCode())).append("</td><td>")
                    .append(escape(log.getExternalCode())).append("</td><td>")
                    .append(escape(log.getMessage())).append("</td><td>")
                    .append(log.getCreatedAt() == null ? "" : FMT.format(log.getCreatedAt()))
                    .append("</td></tr>\n");
        }
        html.append("</tbody></table>\n</body>\n</html>\n");
        return html.toString();
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    private ResponseEntity<?> checkToken(String token) {
        String expected = properties.getWeighbridge().getDebugToken();
        if (expected != null && !expected.trim().isEmpty() && !expected.equals(token)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(ApiResponse.fail(401, "口令不正确"));
        }
        return null;
    }

    private ResponseEntity<?> badRequest(String message) {
        return ResponseEntity.badRequest().body(ApiResponse.fail(400, message));
    }

    private static LocalDate parseDay(String date) {
        if (date == null || date.trim().isEmpty()) {
            return LocalDate.now();
        }
        try {
            return LocalDate.parse(date.trim());
        } catch (Exception e) {
            return null;
        }
    }

    private static LocalDate parseOptionalDate(String value) {
        return value == null || value.trim().isEmpty() ? null : LocalDate.parse(value.trim());
    }

    /** 聚合查询返回的时间字段可能是 LocalDateTime 或 Timestamp */
    private static LocalDateTime toDateTime(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof LocalDateTime) {
            return (LocalDateTime) value;
        }
        if (value instanceof java.sql.Timestamp) {
            return ((java.sql.Timestamp) value).toLocalDateTime();
        }
        if (value instanceof java.util.Date) {
            return new java.sql.Timestamp(((java.util.Date) value).getTime()).toLocalDateTime();
        }
        return null;
    }

    private static String extraQuery(String from, String to) {
        StringBuilder sb = new StringBuilder();
        if (from != null && !from.trim().isEmpty()) {
            sb.append("&from=").append(url(from));
        }
        if (to != null && !to.trim().isEmpty()) {
            sb.append("&to=").append(url(to));
        }
        return sb.toString();
    }

    private static String batchQuery(String batch) {
        return batch == null || batch.trim().isEmpty() ? "" : "&batch=" + url(batch.trim());
    }

    private static Map<String, Object> bizCodeBody(String bizCode) {
        Map<String, Object> apiParam = new LinkedHashMap<String, Object>();
        apiParam.put("dataSource", "openapi");
        Map<String, Object> body = new LinkedHashMap<String, Object>();
        body.put("bizCode", bizCode == null ? "" : bizCode.trim());
        body.put("apiParam", apiParam);
        return body;
    }

    /**
     * 原样返回列表查询的请求体和响应，便于核对日期/批号条件是否生效
     */
    private Map<String, Object> rawListQuery(String kind, String dateFrom, String dateTo,
                                             String batchKey, String batch, String pageIndex,
                                             String pageSize) {
        ShenyaProperties.Batch config = properties.getBatch();
        String path;
        String root;
        String prefix;
        if ("product".equalsIgnoreCase(kind)) {
            path = config.getProductListPath();
            root = "RDRecord";
            prefix = "RDRecord.RDRecordDetails";
        } else if ("sale".equalsIgnoreCase(kind)) {
            path = config.getSaleListPath();
            root = "SaleDelivery";
            prefix = "SaleDelivery.SaleDeliveryDetails";
        } else if ("transfer".equalsIgnoreCase(kind)) {
            path = config.getTransferListPath();
            root = config.getTransferRoot();
            prefix = config.getTransferListDetailPrefix();
        } else {
            path = config.getPurchaseListPath();
            root = "PurchaseArrival";
            prefix = "PurchaseArrival.Details";
        }

        LocalDate[] range = probeRange(dateFrom, dateTo);
        List<String> fields = new ArrayList<String>(Arrays.asList(
                root + ".ID", root + ".VoucherDate", root + ".Code"));
        if (text(batchKey) != null) {
            fields.add(prefix + ".Batch");
        }

        int page = 0;
        if (text(pageIndex) != null) {
            try {
                page = Math.max(0, Integer.parseInt(pageIndex.trim()));
            } catch (NumberFormatException ignored) {
                page = 0;
            }
        }
        int pageSizeValue = 20;
        if (text(pageSize) != null) {
            try {
                pageSizeValue = Math.min(500, Math.max(1, Integer.parseInt(pageSize.trim())));
            } catch (NumberFormatException ignored) {
                pageSizeValue = 20;
            }
        }
        Map<String, Object> body = new LinkedHashMap<String, Object>();
        body.put("pageSize", pageSizeValue);
        body.put("pageIndex", page);
        body.put("selectFields", fields);
        Map<String, Object> paramDic = new LinkedHashMap<String, Object>();
        paramDic.put(root + ".VoucherDate", Arrays.asList(dateItem(range[0]), dateItem(range[1])));
        if (text(batchKey) != null && text(batch) != null) {
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("text", batch.trim());
            item.put("value", batch.trim());
            paramDic.put(batchKey.trim(), Arrays.asList(item));
        }
        body.put("paramDic", paramDic);

        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("path", path);
        result.put("request", body);
        result.put("response", tplusClient.postJson(path, body));
        return result;
    }

    private static Map<String, Object> dateItem(LocalDate day) {
        Map<String, Object> item = new LinkedHashMap<String, Object>();
        item.put("text", day.toString());
        item.put("value", day.toString());
        return item;
    }

    private LocalDate[] probeRange(String from, String to) {
        LocalDate day = LocalDate.now();
        LocalDate start = from == null || from.trim().isEmpty() ? day.minusDays(1) : LocalDate.parse(from);
        LocalDate end = to == null || to.trim().isEmpty() ? day : LocalDate.parse(to);
        return new LocalDate[]{start, end};
    }

    private static String decText(BigDecimal value) {
        return value == null ? null : value.toPlainString();
    }

    private static String text(String value) {
        return value == null || value.trim().isEmpty() ? null : value.trim();
    }

    private static BigDecimal dec(String value) {
        if (value == null || value.trim().isEmpty()) {
            return null;
        }
        try {
            return new BigDecimal(value.trim());
        } catch (Exception e) {
            return null;
        }
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static String join(List<String> values) {
        if (values == null || values.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (String value : values) {
            if (sb.length() > 0) {
                sb.append("；");
            }
            sb.append(value);
        }
        return sb.toString();
    }

    private static String url(String value) {
        try {
            return java.net.URLEncoder.encode(value == null ? "" : value, "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    /** 取数进行中(重复刷新)时返回409，避免白页 */
    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<?> handleBusy(IllegalStateException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(ApiResponse.fail(409, e.getMessage()));
    }

    /** 其他异常返回错误信息，便于远程定位 */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<?> handleError(Exception e) {
        log.error("盛亚批次接口异常: {}", e.getMessage(), e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ApiResponse.fail(500, e.getClass().getSimpleName() + ": " + e.getMessage()));
    }

    private static String escape(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '&': sb.append("&amp;"); break;
                case '<': sb.append("&lt;"); break;
                case '>': sb.append("&gt;"); break;
                case '"': sb.append("&quot;"); break;
                case '\'': sb.append("&#39;"); break;
                default: sb.append(c);
            }
        }
        return sb.toString();
    }
}
