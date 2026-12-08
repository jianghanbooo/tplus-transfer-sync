package com.tplus.integration.service;

import com.tplus.integration.config.TplusApiProperties;
import com.tplus.integration.model.source.OrderInfo;
import com.tplus.integration.model.source.OrderItem;
import com.tplus.integration.model.tplus.CodeObject;
import com.tplus.integration.model.tplus.TransferDetail;
import com.tplus.integration.model.tplus.TransferVoucherDTO;
import com.tplus.integration.model.tplus.TransferVoucherRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 数据转换服务
 * <p>
 * 将接口方推送的多条订单合并转换为一张T+调拨单请求。
 * 核心规则:
 * - 所有待推送订单合并为一张调拨单(不再一条订单一张单)
 * - 相同存货编码的明细数量累加
 * - ExternalCode 以日期时间生成，保证唯一
 * - VoucherDate 使用当天日期
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DataTransformService {

    /** 外部单号前缀(保证在T+中唯一性) */
    private static final String EXTERNAL_CODE_PREFIX = "SRC-";

    /** 外部单号时间格式(精确到秒，避免同一天多次推送冲突) */
    private static final DateTimeFormatter EXTERNAL_CODE_FORMATTER =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    /** 默认计量单位(称重系统固定为kg) */
    private static final String DEFAULT_UNIT = "kg";

    /** 备注最大长度(T+备注字段长度有限) */
    private static final int MEMO_MAX_LENGTH = 200;

    private final TplusApiProperties tplusProperties;

    /**
     * 将多条订单合并转换为一张T+调拨单创建请求
     *
     * @param orders 待推送的订单列表
     * @return T+调拨单创建请求体(明细已合并)
     */
    public TransferVoucherRequest transformBatch(List<OrderInfo> orders) {
        log.info("批量转换订单: 订单数={}", orders != null ? orders.size() : 0);

        TransferVoucherDTO dto = new TransferVoucherDTO();

        // 外部单号: 日期+时分秒，保证唯一
        dto.setExternalCode(EXTERNAL_CODE_PREFIX
                + LocalDateTime.now().format(EXTERNAL_CODE_FORMATTER));

        // 单据日期: 使用当天日期(合并当天数据)
        dto.setVoucherDate(LocalDate.now().toString());

        // 业务类型: 从配置读取(26=同价调拨, 27=异价调拨)
        dto.setBusiType(CodeObject.of(tplusProperties.getTransfer().getBusiTypeCode()));

        // 调出仓库: 从配置读取
        dto.setOutWarehouse(CodeObject.of(tplusProperties.getTransfer().getOutWarehouseCode()));

        // 调入仓库: 从配置读取
        dto.setInWarehouse(CodeObject.of(tplusProperties.getTransfer().getInWarehouseCode()));

        // 明细合并 + 备注订单来源
        List<String> orderNos = new ArrayList<>();
        List<TransferDetail> details = new ArrayList<>();
        Map<String, Double> mergedQuantities = mergeQuantities(orders, orderNos);

        for (Map.Entry<String, Double> entry : mergedQuantities.entrySet()) {
            TransferDetail detail = new TransferDetail();
            detail.setInventory(CodeObject.of(entry.getKey()));
            detail.setQuantity(entry.getValue());
            detail.setUnit(new TransferDetail.UnitObject(DEFAULT_UNIT));
            details.add(detail);
        }

        dto.setTransDetails(details);
        dto.setMemo(buildMemo(orderNos));

        log.info("批量转换完成: 订单数={}, 合并后明细数={}", orderNos.size(), details.size());

        TransferVoucherRequest request = new TransferVoucherRequest();
        request.setDto(dto);
        return request;
    }

    /**
     * 合并所有订单的物资明细，相同存货编码的数量累加
     *
     * @param orders   订单列表
     * @param orderNos 输出参数，收集所有订单编码
     * @return 存货编码 → 累计数量(保持插入顺序)
     */
    private Map<String, Double> mergeQuantities(List<OrderInfo> orders, List<String> orderNos) {
        Map<String, Double> merged = new LinkedHashMap<>();

        if (orders == null || orders.isEmpty()) {
            return merged;
        }

        for (OrderInfo order : orders) {
            if (order.getOrderNo() != null && !order.getOrderNo().trim().isEmpty()) {
                orderNos.add(order.getOrderNo());
            }

            if (order.getItems() == null || order.getItems().isEmpty()) {
                continue;
            }

            for (OrderItem item : order.getItems()) {
                // foodCode为必填字段，为空则跳过该明细
                if (item.getFoodCode() == null || item.getFoodCode().trim().isEmpty()) {
                    log.warn("物资编码为空，跳过该明细: orderNo={}, foodName={}, foodId={}",
                            order.getOrderNo(), item.getFoodName(), item.getFoodId());
                    continue;
                }

                // 相同存货编码的数量累加
                merged.merge(item.getFoodCode().trim(), item.getOrderCount(), Double::sum);
            }
        }

        return merged;
    }

    /**
     * 构建备注信息，记录本次合并包含的订单编码
     *
     * @param orderNos 订单编码列表
     * @return 备注文本(超长时截断)
     */
    private String buildMemo(List<String> orderNos) {
        String memo = "合并订单" + orderNos.size() + "条:" + String.join(",", orderNos);
        if (memo.length() > MEMO_MAX_LENGTH) {
            memo = memo.substring(0, MEMO_MAX_LENGTH);
        }
        return memo;
    }
}
