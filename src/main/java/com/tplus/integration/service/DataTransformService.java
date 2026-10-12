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
import java.util.ArrayList;
import java.util.List;

/**
 * 数据转换服务
 * <p>
 * 将源系统(称重/采购验收系统)的订单数据转换为T+调拨单请求格式。
 * 核心映射关系:
 * - orderNo         → ExternalCode(外部单号，加"SRC-"前缀保证唯一)
 * - planReceivingTime → VoucherDate(单据日期)
 * - items[].foodCode → TransDetails[].Inventory.Code(存货编码)
 * - items[].unit     → TransDetails[].Unit.Name(计量单位)
 * - items[].orderCount → TransDetails[].Quantity(数量)
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DataTransformService {

    /** 调拨单单据类型编码(固定值) */
    private static final String VOUCHER_TYPE_CODE = "ST1031";

    /** 外部单号前缀(保证在T+中唯一性) */
    private static final String EXTERNAL_CODE_PREFIX = "SRC-";

    /** 默认计量单位(称重系统固定为kg) */
    private static final String DEFAULT_UNIT = "kg";

    private final TplusApiProperties tplusProperties;

    /**
     * 将源系统订单转换为T+调拨单创建请求
     *
     * @param order 源系统订单信息
     * @return T+调拨单创建请求体
     */
    public TransferVoucherRequest transform(OrderInfo order) {
        log.info("转换订单: orderNo={}, 物资明细数={}",
                order.getOrderNo(),
                order.getItems() != null ? order.getItems().size() : 0);

        TransferVoucherDTO dto = new TransferVoucherDTO();

        // 外部单号: 加前缀保证唯一性
        dto.setExternalCode(EXTERNAL_CODE_PREFIX + order.getOrderNo());

        // 单据日期: 优先用源订单到货时间，为空则用当天日期
        String voucherDate = order.getPlanReceivingTime();
        if (voucherDate == null || voucherDate.trim().isEmpty()) {
            voucherDate = LocalDate.now().toString();
        }
        dto.setVoucherDate(voucherDate);

        // 业务类型: 从配置读取(26=同价调拨, 27=异价调拨)
        dto.setBusiType(CodeObject.of(tplusProperties.getTransfer().getBusiTypeCode()));

        // 调出仓库: 从配置读取
        dto.setOutWarehouse(CodeObject.of(tplusProperties.getTransfer().getOutWarehouseCode()));

        // 调入仓库: 从配置读取
        dto.setInWarehouse(CodeObject.of(tplusProperties.getTransfer().getInWarehouseCode()));

        // 备注: 记录来源订单信息
        String memo = "同步自订单:" + order.getOrderNo();
        if (order.getSupplierName() != null) {
            memo += " 供应商:" + order.getSupplierName();
        }
        dto.setMemo(memo);

        // 转换明细列表
        List<TransferDetail> details = transformItems(order);
        dto.setTransDetails(details);

        TransferVoucherRequest request = new TransferVoucherRequest();
        request.setDto(dto);

        return request;
    }

    /**
     * 将源订单物资明细转换为T+调拨单明细列表
     * <p>
     * 映射规则:
     * - foodCode   → Inventory.Code(存货编码)
     * - orderCount → Quantity(数量)
     * - unit       → Unit.Name(计量单位名称)
     * </p>
     * <p>
     * 如果foodCode为空，则跳过该明细(存货编码为必填字段)
     * </p>
     *
     * @param order 源系统订单
     * @return T+调拨单明细列表
     */
    private List<TransferDetail> transformItems(OrderInfo order) {
        List<TransferDetail> details = new ArrayList<>();

        if (order.getItems() == null || order.getItems().isEmpty()) {
            log.warn("订单无物资明细: orderNo={}", order.getOrderNo());
            return details;
        }

        for (OrderItem item : order.getItems()) {
            // foodCode为必填字段，为空则跳过该明细
            if (item.getFoodCode() == null || item.getFoodCode().trim().isEmpty()) {
                log.warn("物资编码为空，跳过该明细: orderNo={}, foodName={}, foodId={}",
                        order.getOrderNo(), item.getFoodName(), item.getFoodId());
                continue;
            }

            TransferDetail detail = new TransferDetail();

            // 存货编码: 使用foodCode
            detail.setInventory(CodeObject.of(item.getFoodCode()));

            // 数量: 数字类型(T+API要求数字)
            detail.setQuantity(item.getOrderCount());

            // 计量单位: 固定为kg(称重系统固定单位)
            detail.setUnit(new TransferDetail.UnitObject(DEFAULT_UNIT));

            details.add(detail);
        }

        log.info("订单明细转换完成: orderNo={}, 转换后明细数={}",
                order.getOrderNo(), details.size());

        return details;
    }
}
