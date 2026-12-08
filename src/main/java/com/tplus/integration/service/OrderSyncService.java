package com.tplus.integration.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tplus.integration.client.TplusTransferClient;
import com.tplus.integration.entity.OrderRecord;
import com.tplus.integration.model.source.OrderInfo;
import com.tplus.integration.model.source.OrderItem;
import com.tplus.integration.model.tplus.TransferVoucherRequest;
import com.tplus.integration.repository.OrderRecordRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 订单同步服务
 * <p>
 * 核心编排逻辑，从H2数据库读取接口方推送的订单，
 * 合并当天所有待推送订单为一张调拨单后推送T+:
 * 1. 从数据库查询所有待推送(PENDING)的订单
 * 2. 反序列化物资明细JSON并合并相同存货数量
 * 3. 生成一张T+调拨单请求
 * 4. 调用T+调拨单创建接口
 * 5. 批量更新数据库中的同步状态
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrderSyncService {

    private final OrderRecordRepository orderRecordRepository;
    private final TplusTransferClient tplusTransferClient;
    private final DataTransformService dataTransformService;
    private final ObjectMapper objectMapper;

    /**
     * 同步所有待推送订单到T+(合并为一张调拨单)
     * <p>
     * 从数据库取出所有PENDING状态的订单，合并明细后只创建一张T+调拨单。
     * 推送成功后统一更新所有订单状态为SYNCED，失败则统一标记为FAILED。
     * </p>
     *
     * @return 同步结果汇总
     */
    @Transactional
    public SyncResult syncPendingOrders() {
        log.info("========== 开始同步待推送订单(合并模式) ==========");

        SyncResult result = new SyncResult();

        // Step 1: 查询所有待推送订单
        List<OrderRecord> pendingOrders = orderRecordRepository.findBySyncStatus("PENDING");
        if (pendingOrders.isEmpty()) {
            log.info("没有待推送的订单");
            result.setTotal(0);
            return result;
        }

        result.setTotal(pendingOrders.size());
        log.info("找到 {} 条待推送订单，将合并为一张调拨单", pendingOrders.size());

        // Step 2: 反序列化明细，构建订单信息列表
        List<OrderInfo> orderInfos = new ArrayList<>();
        for (OrderRecord record : pendingOrders) {
            try {
                List<OrderItem> items = objectMapper.readValue(
                        record.getItemsJson(), new TypeReference<List<OrderItem>>() {});

                OrderInfo orderInfo = new OrderInfo();
                orderInfo.setOrderNo(record.getOrderNo());
                orderInfo.setSupplierName(record.getSupplierName());
                orderInfo.setPlanReceivingTime(record.getPlanReceivingTime());
                orderInfo.setDkName(record.getDkName());
                orderInfo.setItems(items);

                orderInfos.add(orderInfo);
            } catch (Exception e) {
                log.error("解析订单明细失败: orderNo={}, error={}", record.getOrderNo(), e.getMessage(), e);
                result.addFailure(record.getOrderNo(), "N/A", "解析明细异常: " + e.getMessage());
                updateRecordFailed(record, "解析明细异常: " + e.getMessage());
            }
        }

        // 全部解析失败，直接返回
        if (orderInfos.isEmpty()) {
            log.error("所有订单明细解析失败，取消推送");
            return result;
        }

        // Step 3: 合并转换为一张调拨单
        TransferVoucherRequest voucherRequest = dataTransformService.transformBatch(orderInfos);
        String externalCode = voucherRequest.getDto().getExternalCode();

        // Step 4: 明细为空则全部标记失败
        if (voucherRequest.getDto().getTransDetails() == null
                || voucherRequest.getDto().getTransDetails().isEmpty()) {
            String errorMsg = "合并后无可转换的物资明细(foodCode可能为空)";
            log.warn(errorMsg);
            for (OrderInfo order : orderInfos) {
                result.addFailure(order.getOrderNo(), externalCode, errorMsg);
                markRecordByOrderNo(order.getOrderNo(), "FAILED", errorMsg);
            }
            return finish(result);
        }

        // Step 5: 调用T+调拨单创建接口(仅一次)
        boolean success = tplusTransferClient.createTransferVoucher(voucherRequest);

        // Step 6: 批量更新状态
        for (OrderInfo order : orderInfos) {
            if (success) {
                result.addSuccess(order.getOrderNo(), externalCode);
                markRecordByOrderNo(order.getOrderNo(), "SYNCED", null);
            } else {
                result.addFailure(order.getOrderNo(), externalCode, "T+调拨单创建接口返回失败");
                markRecordByOrderNo(order.getOrderNo(), "FAILED", "T+调拨单创建接口返回失败");
            }
        }

        log.info("合并推送完成: ExternalCode={}, 结果={}", externalCode, success ? "成功" : "失败");

        return finish(result);
    }

    /**
     * 更新指定订单编码的记录状态
     * <p>
     * 使用订单编码而不是实体主键，避免解析失败时记录未被更新。
     * </p>
     *
     * @param orderNo   源订单编码
     * @param status    目标状态(SYNCED/FAILED)
     * @param errorMsg  失败原因(成功时传null)
     */
    private void markRecordByOrderNo(String orderNo, String status, String errorMsg) {
        if (orderNo == null) {
            return;
        }
        OrderRecord record = orderRecordRepository.findByOrderNo(orderNo).orElse(null);
        if (record == null) {
            log.warn("未找到订单记录: orderNo={}", orderNo);
            return;
        }
        record.setSyncStatus(status);
        record.setSyncTime(LocalDateTime.now());
        record.setErrorMsg(errorMsg);
        orderRecordRepository.save(record);
    }

    /**
     * 更新订单状态为推送失败
     *
     * @param record   订单记录
     * @param errorMsg 失败原因
     */
    private void updateRecordFailed(OrderRecord record, String errorMsg) {
        record.setSyncStatus("FAILED");
        record.setSyncTime(LocalDateTime.now());
        record.setErrorMsg(errorMsg);
        orderRecordRepository.save(record);
    }

    /**
     * 输出同步汇总并返回结果
     *
     * @param result 同步结果
     * @return 同步结果
     */
    private SyncResult finish(SyncResult result) {
        log.info("========== 同步完成: 总计={}, 成功={}, 失败={} ==========",
                result.getTotal(), result.getSuccess(), result.getFailed());
        return result;
    }
}
