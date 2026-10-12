package com.tplus.integration.controller;

import com.tplus.integration.service.OrderSyncService;
import com.tplus.integration.service.SyncResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * T+同步控制器
 * <p>
 * 提供手动触发推送T+的接口。
 * 数据来源: 接口方通过 /receive/order 接口推送并存储到H2数据库的订单。
 * </p>
 * <p>
 * 接口列表:
 * - POST /sync/pending : 将所有待推送(PENDING)订单同步到T+
 * </p>
 */
@Slf4j
@RestController
@RequestMapping("/sync")
@RequiredArgsConstructor
public class SyncController {

    private final OrderSyncService orderSyncService;

    /**
     * 手动触发: 将所有待推送订单同步到T+
     * <p>
     * 从H2数据库取出所有PENDING状态的订单，逐条转换并推送T+调拨单。
     * 推送完成后更新状态: SYNCED=成功, FAILED=失败。
     * </p>
     * <p>
     * 请求示例:
     * POST http://localhost:8080/sync/pending
     * </p>
     *
     * @return 同步结果汇总(总计/成功/失败/详情)
     */
    @PostMapping("/pending")
    public SyncResult syncPendingOrders() {
        log.info("收到手动同步待推送订单请求");
        return orderSyncService.syncPendingOrders();
    }
}
