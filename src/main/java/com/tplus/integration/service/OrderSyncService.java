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

import java.time.LocalDateTime;
import java.util.List;

/**
 * 订单同步服务
 * <p>
 * 核心编排逻辑，从H2数据库读取接口方推送的订单，转换后推送T+调拨单:
 * 1. 从数据库查询所有待推送(PENDING)的订单
 * 2. 反序列化物资明细JSON
 * 3. 转换为T+调拨单格式
 * 4. 调用T+调拨单创建接口
 * 5. 更新数据库中的同步状态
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
     * 同步所有待推送订单到T+
     * <p>
     * 从数据库取出所有PENDING状态的订单，逐条推送T+调拨单。
     * 推送完成后更新数据库状态: SYNCED=成功, FAILED=失败。
     * </p>
     *
     * @return 同步结果汇总
     */
    public SyncResult syncPendingOrders() {
        log.info("========== 开始同步待推送订单 ==========");

        SyncResult result = new SyncResult();

        // Step 1: 从数据库查询所有待推送订单
        List<OrderRecord> pendingOrders = orderRecordRepository.findBySyncStatus("PENDING");
        if (pendingOrders.isEmpty()) {
            log.info("没有待推送的订单");
            result.setTotal(0);
            return result;
        }

        result.setTotal(pendingOrders.size());
        log.info("找到 {} 条待推送订单", pendingOrders.size());

        // Step 2: 逐条推送T+
        for (OrderRecord record : pendingOrders) {
            try {
                // 反序列化物资明细JSON → OrderItem列表
                List<OrderItem> items = objectMapper.readValue(
                        record.getItemsJson(), new TypeReference<List<OrderItem>>() {});

                // 构建OrderInfo用于转换
                OrderInfo orderInfo = new OrderInfo();
                orderInfo.setOrderNo(record.getOrderNo());
                orderInfo.setSupplierName(record.getSupplierName());
                orderInfo.setPlanReceivingTime(record.getPlanReceivingTime());
                orderInfo.setDkName(record.getDkName());
                orderInfo.setItems(items);

                // 转换为T+调拨单请求
                TransferVoucherRequest voucherRequest = dataTransformService.transform(orderInfo);
                String externalCode = voucherRequest.getDto().getExternalCode();

                // 检查明细是否为空
                if (voucherRequest.getDto().getTransDetails() == null
                        || voucherRequest.getDto().getTransDetails().isEmpty()) {
                    String errorMsg = "订单无可转换的物资明细(foodCode可能为空)";
                    log.warn("订单无可转换的物资明细: orderNo={}", record.getOrderNo());
                    result.addFailure(record.getOrderNo(), externalCode, errorMsg);
                    updateRecordFailed(record, errorMsg);
                    continue;
                }

                // 调用T+调拨单创建接口
                boolean success = tplusTransferClient.createTransferVoucher(voucherRequest);
                if (success) {
                    result.addSuccess(record.getOrderNo(), externalCode);
                    updateRecordSynced(record);
                    log.info("订单同步成功: orderNo={}, externalCode={}",
                            record.getOrderNo(), externalCode);
                } else {
                    String errorMsg = "T+调拨单创建接口返回失败";
                    result.addFailure(record.getOrderNo(), externalCode, errorMsg);
                    updateRecordFailed(record, errorMsg);
                    log.error("订单同步失败: orderNo={}, externalCode={}",
                            record.getOrderNo(), externalCode);
                }
            } catch (Exception e) {
                log.error("订单同步异常: orderNo={}, error={}",
                        record.getOrderNo(), e.getMessage(), e);
                result.addFailure(record.getOrderNo(), "N/A", "同步异常: " + e.getMessage());
                updateRecordFailed(record, "同步异常: " + e.getMessage());
            }
        }

        // Step 3: 输出汇总
        log.info("========== 同步完成: 总计={}, 成功={}, 失败={} ==========",
                result.getTotal(), result.getSuccess(), result.getFailed());

        return result;
    }

    /**
     * 更新订单状态为已推送
     */
    private void updateRecordSynced(OrderRecord record) {
        record.setSyncStatus("SYNCED");
        record.setSyncTime(LocalDateTime.now());
        orderRecordRepository.save(record);
    }

    /**
     * 更新订单状态为推送失败
     */
    private void updateRecordFailed(OrderRecord record, String errorMsg) {
        record.setSyncStatus("FAILED");
        record.setSyncTime(LocalDateTime.now());
        record.setErrorMsg(errorMsg);
        orderRecordRepository.save(record);
    }
}
