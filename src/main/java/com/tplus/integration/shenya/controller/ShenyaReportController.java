package com.tplus.integration.shenya.controller;

import com.tplus.integration.shenya.config.ShenyaProperties;
import com.tplus.integration.shenya.entity.WeighRecord;
import com.tplus.integration.shenya.model.ApiResponse;
import com.tplus.integration.shenya.model.BatchSummary;
import com.tplus.integration.shenya.model.ReportCheckResult;
import com.tplus.integration.shenya.repository.WeighRecordRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * 批次毛利报表 - 数据核对接口
 * <p>
 * 用于在生成T+自定义单据前检查当日称重数据是否齐全:
 * - 当天有多少条称重记录
 * - 按批号汇总头数无法从称重得到，这里只提供重量、条数
 * - 哪些记录还没有填批号(这些记录无法进入报表)
 * </p>
 */
@Slf4j
@RestController
@RequestMapping("/shenya/report")
@RequiredArgsConstructor
public class ShenyaReportController {

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final WeighRecordRepository repository;
    private final ShenyaProperties properties;

    /**
     * 缺数检查: 查看某天的称重数据
     * <p>
     * 示例: /shenya/report/check?date=2026-03-17&token=xxxx
     * </p>
     *
     * @param date  日期(yyyy-MM-dd)，默认今天
     * @param token 查询口令(配置 shenya.weighbridge.debug-token)
     * @return 按批号汇总结果
     */
    @GetMapping("/check")
    public ResponseEntity<ApiResponse<?>> check(
            @RequestParam(required = false) String date,
            @RequestParam(required = false) String token) {

        String expectedToken = properties.getWeighbridge().getDebugToken();
        if (expectedToken != null && !expectedToken.trim().isEmpty()
                && !expectedToken.equals(token)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(ApiResponse.fail(401, "查询口令不正确"));
        }

        LocalDate day;
        if (date == null || date.trim().isEmpty()) {
            day = LocalDate.now();
        } else {
            try {
                day = LocalDate.parse(date.trim());
            } catch (Exception e) {
                return ResponseEntity.badRequest().body(ApiResponse.fail(400, "日期格式应为 yyyy-MM-dd"));
            }
        }

        LocalDateTime start = day.atStartOfDay();
        LocalDateTime end = day.plusDays(1).atStartOfDay();
        List<WeighRecord> records = repository.findByWeighTimeBetweenOrderByWeighTimeAsc(start, end);

        Map<String, BatchSummary> grouped = new LinkedHashMap<>();
        List<String> noBatchRecordIds = new ArrayList<>();
        int noBatchCount = 0;

        for (WeighRecord r : records) {
            String batchNo = r.getBatchNo() == null ? null : r.getBatchNo().trim();
            if (batchNo == null || batchNo.isEmpty()) {
                noBatchCount++;
                if (noBatchRecordIds.size() < 50) {
                    noBatchRecordIds.add(r.getRecordId());
                }
                continue;
            }

            BatchSummary summary = grouped.get(batchNo);
            if (summary == null) {
                summary = new BatchSummary(batchNo, 0, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                        r.getWeighTime(), r.getWeighTime());
                grouped.put(batchNo, summary);
            }
            summary.setRecordCount(summary.getRecordCount() + 1);
            summary.setGrossWeight(summary.getGrossWeight().add(nvl(r.getGrossWeight())));
            summary.setTareWeight(summary.getTareWeight().add(nvl(r.getTareWeight())));
            summary.setNetWeight(summary.getNetWeight().add(nvl(r.getNetWeight())));
            if (r.getWeighTime() != null) {
                if (summary.getFirstWeighTime() == null || r.getWeighTime().isBefore(summary.getFirstWeighTime())) {
                    summary.setFirstWeighTime(r.getWeighTime());
                }
                if (summary.getLastWeighTime() == null || r.getWeighTime().isAfter(summary.getLastWeighTime())) {
                    summary.setLastWeighTime(r.getWeighTime());
                }
            }
        }

        ReportCheckResult result = new ReportCheckResult();
        result.setDate(day.toString());
        result.setRecordCount(records.size());
        result.setBatchCount(grouped.size());
        result.setBatches(new ArrayList<>(grouped.values()));
        result.setNoBatchCount(noBatchCount);
        result.setNoBatchRecordIds(noBatchRecordIds);

        log.info("缺数检查: 日期={}, 记录数={}, 批次数={}, 无批号记录数={}",
                day, records.size(), grouped.size(), noBatchCount);
        return ResponseEntity.ok(ApiResponse.ok(result));
    }

    /**
     * 逐条明细: 查看某天入库的每条称重记录(核对用)
     * <p>
     * 示例: /shenya/report/records?date=2026-11-30&token=xxxx
     * </p>
     *
     * @param date  日期(yyyy-MM-dd)，默认今天
     * @param token 查询口令(配置 shenya.weighbridge.debug-token)
     * @return 当天每条称重记录
     */
    @GetMapping("/records")
    public ResponseEntity<?> records(
            @RequestParam(required = false) String date,
            @RequestParam(required = false) String token,
            @RequestParam(required = false) String format,
            @RequestHeader(value = "Accept", required = false) String accept) {

        String expectedToken = properties.getWeighbridge().getDebugToken();
        if (expectedToken != null && !expectedToken.trim().isEmpty()
                && !expectedToken.equals(token)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(ApiResponse.fail(401, "查询口令不正确"));
        }

        LocalDate day;
        if (date == null || date.trim().isEmpty()) {
            day = LocalDate.now();
        } else {
            try {
                day = LocalDate.parse(date.trim());
            } catch (Exception e) {
                return ResponseEntity.badRequest().body(ApiResponse.fail(400, "日期格式应为 yyyy-MM-dd"));
            }
        }

        List<WeighRecord> records = repository.findByWeighTimeBetweenOrderByWeighTimeAsc(
                day.atStartOfDay(), day.plusDays(1).atStartOfDay());

        List<Map<String, Object>> items = new ArrayList<Map<String, Object>>(records.size());
        for (WeighRecord r : records) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("recordId", r.getRecordId());
            item.put("batchNo", r.getBatchNo());
            item.put("plateNo", r.getPlateNo());
            item.put("weighType", r.getWeighType());
            item.put("goodsName", r.getGoodsName());
            item.put("senderName", r.getSenderName());
            item.put("grossWeight", r.getGrossWeight());
            item.put("tareWeight", r.getTareWeight());
            item.put("netWeight", r.getNetWeight());
            item.put("deductWeight", r.getDeductWeight());
            item.put("actualWeight", r.getActualWeight());
            item.put("weighTime", format(r.getWeighTime()));
            item.put("receivedAt", format(r.getReceivedAt()));
            item.put("updatedAt", format(r.getUpdatedAt()));
            item.put("source", r.getSource());
            items.add(item);
        }

        boolean asHtml = "html".equalsIgnoreCase(format)
                || (format == null && accept != null && accept.contains("text/html"));
        if (asHtml) {
            log.info("称重明细查询(HTML): 日期={}, 记录数={}", day, items.size());
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType("text/html;charset=UTF-8"))
                    .body(renderHtml(day, records));
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("date", day.toString());
        data.put("recordCount", items.size());
        data.put("records", items);

        log.info("称重明细查询: 日期={}, 记录数={}", day, items.size());
        return ResponseEntity.ok(ApiResponse.ok(data));
    }

    /**
     * 渲染核对方便的HTML明细表(中文表头，缺批号行黄色标注)
     */
    private static String renderHtml(LocalDate day, List<WeighRecord> records) {
        int noBatchCount = 0;
        BigDecimal netTotal = BigDecimal.ZERO;
        TreeSet<String> batches = new TreeSet<String>();
        StringBuilder rows = new StringBuilder();

        for (WeighRecord r : records) {
            String batchNo = r.getBatchNo() == null ? "" : r.getBatchNo().trim();
            boolean missingBatch = batchNo.isEmpty();
            if (missingBatch) {
                noBatchCount++;
            } else {
                batches.add(batchNo);
            }
            netTotal = netTotal.add(nvl(r.getNetWeight()));

            rows.append(missingBatch ? "<tr class=\"warn\">" : "<tr>");
            appendCell(rows, r.getRecordId());
            appendCell(rows, missingBatch ? "（未填批号）" : batchNo);
            appendCell(rows, r.getPlateNo());
            appendCell(rows, r.getWeighType());
            appendCell(rows, r.getGoodsName());
            appendCell(rows, r.getSenderName());
            appendCell(rows, r.getGrossWeight());
            appendCell(rows, r.getTareWeight());
            appendCell(rows, r.getNetWeight());
            appendCell(rows, r.getDeductWeight());
            appendCell(rows, r.getActualWeight());
            appendCell(rows, format(r.getWeighTime()));
            appendCell(rows, format(r.getReceivedAt()));
            appendCell(rows, format(r.getUpdatedAt()));
            appendCell(rows, r.getSource());
            rows.append("</tr>\n");
        }

        StringBuilder html = new StringBuilder(4096);
        html.append("<!DOCTYPE html>\n<html lang=\"zh-CN\">\n<head>\n");
        html.append("<meta charset=\"UTF-8\">\n");
        html.append("<title>盛亚称重明细 ").append(day).append("</title>\n");
        html.append("<style>\n");
        html.append("body{font-family:\"Microsoft YaHei\",Arial,sans-serif;margin:24px;color:#222;}\n");
        html.append("h1{font-size:20px;margin:0 0 8px;}\n");
        html.append(".summary{margin:0 0 16px;color:#555;line-height:1.8;}\n");
        html.append(".summary b{color:#000;}\n");
        html.append("table{border-collapse:collapse;width:100%;font-size:13px;}\n");
        html.append("th,td{border:1px solid #d0d7de;padding:6px 8px;text-align:right;white-space:nowrap;}\n");
        html.append("th{background:#f2f4f7;text-align:center;position:sticky;top:0;}\n");
        html.append("td:nth-child(-n+6){text-align:left;}\n");
        html.append("tr:nth-child(even){background:#fafbfc;}\n");
        html.append("tr.warn{background:#fff3cd;}\n");
        html.append(".note{color:#888;font-size:12px;margin-top:10px;}\n");
        html.append("</style>\n</head>\n<body>\n");
        html.append("<h1>盛亚称重数据明细</h1>\n");
        html.append("<div class=\"summary\">日期：<b>").append(day).append("</b>");
        html.append("　记录数：<b>").append(records.size()).append("</b> 条");
        html.append("　批号数：<b>").append(batches.size()).append("</b>");
        html.append("　缺批号：<b>").append(noBatchCount).append("</b> 条");
        html.append("　净重合计：<b>").append(netTotal.toPlainString()).append("</b> kg</div>\n");
        html.append("<table>\n<thead><tr>");
        String[] headers = {"序号", "批号", "车号", "过磅类型", "货名", "发货单位",
                "毛重(kg)", "皮重(kg)", "净重(kg)", "扣重(kg)", "实重(kg)",
                "称重时间", "入库时间", "更新时间", "来源"};
        for (String h : headers) {
            html.append("<th>").append(h).append("</th>");
        }
        html.append("</tr></thead>\n<tbody>\n").append(rows).append("</tbody>\n</table>\n");
        html.append("<div class=\"note\">数据来自云端已入库记录，按称重时间归集；黄色行表示未填批号，无法进入毛利报表。");
        html.append("生成时间：").append(FMT.format(LocalDateTime.now())).append("</div>\n");
        html.append("</body>\n</html>\n");
        return html.toString();
    }

    /**
     * 清除某天的称重记录(测试数据清理用)
     * <p>
     * 必须带 confirm=yes，防止误删。示例:
     * /shenya/report/records/clear?date=2026-11-30&token=xxxx&confirm=yes
     * </p>
     */
    @RequestMapping(value = "/records/clear", method = {RequestMethod.GET, RequestMethod.POST})
    public ResponseEntity<?> clear(
            @RequestParam(required = false) String date,
            @RequestParam(required = false) String token,
            @RequestParam(required = false) String confirm,
            @RequestHeader(value = "Accept", required = false) String accept) {

        String expectedToken = properties.getWeighbridge().getDebugToken();
        if (expectedToken != null && !expectedToken.trim().isEmpty()
                && !expectedToken.equals(token)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(ApiResponse.fail(401, "查询口令不正确"));
        }

        if (!"yes".equalsIgnoreCase(confirm)) {
            return ResponseEntity.badRequest()
                    .body(ApiResponse.fail(400, "删除数据需要加 confirm=yes 确认，防止误操作"));
        }

        LocalDate day;
        if (date == null || date.trim().isEmpty()) {
            day = LocalDate.now();
        } else {
            try {
                day = LocalDate.parse(date.trim());
            } catch (Exception e) {
                return ResponseEntity.badRequest().body(ApiResponse.fail(400, "日期格式应为 yyyy-MM-dd"));
            }
        }

        List<WeighRecord> records = repository.findByWeighTimeBetweenOrderByWeighTimeAsc(
                day.atStartOfDay(), day.plusDays(1).atStartOfDay());
        repository.deleteAll(records);
        log.warn("清除称重记录: 日期={}, 删除={}条", day, records.size());

        if (accept != null && accept.contains("text/html")) {
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType("text/html;charset=UTF-8"))
                    .body(renderClearHtml(day, records.size(), token));
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("date", day.toString());
        data.put("deleted", records.size());
        return ResponseEntity.ok(ApiResponse.ok(data));
    }

    private static String renderClearHtml(LocalDate day, int deleted, String token) {
        String link = "/shenya/report/records?date=" + day
                + "&token=" + escapeHtml(token == null ? "" : token);
        StringBuilder html = new StringBuilder(1024);
        html.append("<!DOCTYPE html>\n<html lang=\"zh-CN\">\n<head>\n<meta charset=\"UTF-8\">\n");
        html.append("<title>清除称重记录 ").append(day).append("</title>\n");
        html.append("<style>body{font-family:\"Microsoft YaHei\",Arial,sans-serif;margin:40px;color:#222;}")
                .append("h1{font-size:20px;}p{line-height:1.9;}.warn{color:#a15c00;background:#fff3cd;")
                .append("padding:10px 14px;border-radius:4px;max-width:860px;}a{color:#0b5fff;}</style>\n");
        html.append("</head>\n<body>\n<h1>清除完成</h1>\n");
        if (deleted > 0) {
            html.append("<p>已删除 <b>").append(deleted).append("</b> 条 ")
                    .append(day).append(" 的称重记录。</p>\n");
        } else {
            html.append("<p>").append(day).append(" 没有称重记录，未删除任何数据。</p>\n");
        }
        html.append("<p class=\"warn\">注意：如果这些测试记录仍保留在 Weight20 里，采集器每天会回看最近 3 天，")
                .append("下次推送时可能再次上传。要彻底清除，请同时在 Weight20 中删除这些测试记录；")
                .append("或者超过 3 天后它们就不会再被推送。</p>\n");
        html.append("<p><a href=\"").append(link).append("\">返回查看当天明细</a></p>\n");
        html.append("</body>\n</html>\n");
        return html.toString();
    }

    private static void appendCell(StringBuilder sb, Object value) {
        sb.append("<td>");
        if (value != null) {
            sb.append(escapeHtml(value.toString()));
        }
        sb.append("</td>");
    }

    private static String escapeHtml(String text) {
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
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

    private static String format(LocalDateTime time) {
        return time == null ? null : FMT.format(time);
    }

    private static BigDecimal nvl(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }
}
