package com.tplus.integration.controller;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tplus.integration.entity.OrderRecord;
import com.tplus.integration.model.source.OrderInfo;
import com.tplus.integration.repository.OrderRecordRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.*;

/**
 * 接收接口方推送订单的控制器
 * <p>
 * 接口方在称重系统点击"保存"后，通过POST请求把订单数据推送到本接口。
 * 程序接收后存入H2数据库，等待手动触发推送T+。
 * </p>
 * <p>
 * 接口列表:
 * - POST /receive/order   : 接收单条订单
 * - POST /receive/orders   : 接收多条订单(批量)
 * - GET  /receive/orders   : 查看所有已接收的订单(格式化输出)
 * - GET  /receive/pending   : 查看待推送的订单(格式化输出)
 * - GET  /receive/status    : 查看接收统计
 * </p>
 */
@Slf4j
@RestController
@RequestMapping("/receive")
@RequiredArgsConstructor
public class ReceiveController {

    private final OrderRecordRepository orderRecordRepository;
    private final ObjectMapper objectMapper;

    /**
     * 接收单条订单
     * <p>
     * 接口方点击保存后调用此接口，推送一条订单数据。
     * 如果订单编码已存在则跳过(去重)。
     * </p>
     *
     * @param order 接口方推送的订单数据
     * @return 接收结果
     */
    @PostMapping("/order")
    public Map<String, Object> receiveOrder(@RequestBody OrderInfo order) {
        log.info("收到接口方推送的订单: orderNo={}", order.getOrderNo());
        Map<String, Object> result = new HashMap<>();

        if (orderRecordRepository.existsByOrderNo(order.getOrderNo())) {
            log.warn("订单已存在,跳过: orderNo={}", order.getOrderNo());
            result.put("code", 200);
            result.put("msg", "订单已存在,跳过");
            result.put("orderNo", order.getOrderNo());
            return result;
        }

        OrderRecord record = new OrderRecord();
        record.setOrderNo(order.getOrderNo());
        record.setSupplierName(order.getSupplierName());
        record.setPlanReceivingTime(order.getPlanReceivingTime());
        record.setDkName(order.getDkName());
        record.setReceiveTime(LocalDateTime.now());
        record.setSyncStatus("PENDING");

        try {
            if (order.getItems() != null) {
                record.setItemsJson(objectMapper.writeValueAsString(order.getItems()));
            }
        } catch (JsonProcessingException e) {
            log.error("物资明细序列化失败: orderNo={}", order.getOrderNo(), e);
            result.put("code", 500);
            result.put("msg", "物资明细序列化失败: " + e.getMessage());
            return result;
        }

        orderRecordRepository.save(record);
        log.info("订单保存成功: orderNo={}, 物资明细数={}",
                order.getOrderNo(),
                order.getItems() != null ? order.getItems().size() : 0);

        result.put("code", 200);
        result.put("msg", "接收成功");
        result.put("orderNo", order.getOrderNo());
        return result;
    }

    /**
     * 批量接收订单
     *
     * @param orders 订单列表
     * @return 接收结果汇总
     */
    @PostMapping("/orders")
    public Map<String, Object> receiveOrders(@RequestBody List<OrderInfo> orders) {
        log.info("收到接口方批量推送订单: {}条", orders.size());
        Map<String, Object> result = new HashMap<>();
        int success = 0;
        int duplicate = 0;
        int failed = 0;

        for (OrderInfo order : orders) {
            try {
                if (orderRecordRepository.existsByOrderNo(order.getOrderNo())) {
                    log.warn("订单已存在,跳过: orderNo={}", order.getOrderNo());
                    duplicate++;
                    continue;
                }

                OrderRecord record = new OrderRecord();
                record.setOrderNo(order.getOrderNo());
                record.setSupplierName(order.getSupplierName());
                record.setPlanReceivingTime(order.getPlanReceivingTime());
                record.setDkName(order.getDkName());
                record.setReceiveTime(LocalDateTime.now());
                record.setSyncStatus("PENDING");

                if (order.getItems() != null) {
                    record.setItemsJson(objectMapper.writeValueAsString(order.getItems()));
                }

                orderRecordRepository.save(record);
                success++;
            } catch (Exception e) {
                log.error("订单保存失败: orderNo={}", order.getOrderNo(), e);
                failed++;
            }
        }

        log.info("批量接收完成: 成功={}, 重复={}, 失败={}", success, duplicate, failed);
        result.put("code", 200);
        result.put("msg", "批量接收完成");
        result.put("total", orders.size());
        result.put("success", success);
        result.put("duplicate", duplicate);
        result.put("failed", failed);
        return result;
    }

    /**
     * 查看所有已接收的订单(格式化输出)
     * <p>
     * 将数据库中的itemsJson字符串解析为数组,返回结构化的订单数据。
     * </p>
     *
     * @return 所有订单记录(格式化)
     */
    @GetMapping("/orders")
    public List<Map<String, Object>> listAllOrders() {
        List<OrderRecord> records = orderRecordRepository.findAll();
        return convertToView(records);
    }

    /**
     * 查看待推送的订单(格式化输出)
     *
     * @return 待推送订单列表(格式化)
     */
    @GetMapping("/pending")
    public List<Map<String, Object>> listPendingOrders() {
        List<OrderRecord> records = orderRecordRepository.findBySyncStatus("PENDING");
        return convertToView(records);
    }

    /**
     * 查看接收统计
     *
     * @return 统计信息(总数/待推送/已推送/失败)
     */
    @GetMapping("/status")
    public Map<String, Object> getStatus() {
        Map<String, Object> result = new LinkedHashMap<>();
        List<OrderRecord> all = orderRecordRepository.findAll();
        long pending = all.stream().filter(r -> "PENDING".equals(r.getSyncStatus())).count();
        long synced = all.stream().filter(r -> "SYNCED".equals(r.getSyncStatus())).count();
        long failed = all.stream().filter(r -> "FAILED".equals(r.getSyncStatus())).count();

        result.put("total", all.size());
        result.put("pending", pending);
        result.put("synced", synced);
        result.put("failed", failed);
        return result;
    }

    /**
     * 将OrderRecord列表转换为前端友好的格式化输出
     * <p>
     * 将itemsJson字符串解析为items数组,而非转义字符串。
     * </p>
     *
     * @param records 数据库记录列表
     * @return 格式化后的订单列表
     */
    private List<Map<String, Object>> convertToView(List<OrderRecord> records) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (OrderRecord record : records) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", record.getId());
            item.put("orderNo", record.getOrderNo());
            item.put("supplierName", record.getSupplierName());
            item.put("planReceivingTime", record.getPlanReceivingTime());
            item.put("dkName", record.getDkName());

            // 解析itemsJson字符串为数组
            if (record.getItemsJson() != null && !record.getItemsJson().isEmpty()) {
                try {
                    List<Map<String, Object>> items = objectMapper.readValue(
                            record.getItemsJson(),
                            new TypeReference<List<Map<String, Object>>>() {});
                    item.put("items", items);
                } catch (Exception e) {
                    item.put("items", record.getItemsJson());
                }
            } else {
                item.put("items", Collections.emptyList());
            }

            item.put("syncStatus", record.getSyncStatus());
            item.put("receiveTime", record.getReceiveTime());
            item.put("syncTime", record.getSyncTime());
            item.put("errorMsg", record.getErrorMsg());

            result.add(item);
        }
        return result;
    }
}
