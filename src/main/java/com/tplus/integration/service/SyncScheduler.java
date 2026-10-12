package com.tplus.integration.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 定时同步调度器
 * <p>
 * 每天早上10点自动触发推送待同步订单到T+调拨单。
 * 定时表达式: 秒 分 时 日 月 周 = 0 0 10 * * ? (每天10:00:00)
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SyncScheduler {

    /** 核心同步服务 */
    private final OrderSyncService orderSyncService;

    /**
     * 每天早上10点定时推送T+调拨单
     * <p>
     * cron表达式: 0 0 10 * * ?
     * - 秒: 0
     * - 分: 0
     * - 时: 10
     * - 日: 任意
     * - 月: 任意
     * - 周: 任意
     * </p>
     */
    @Scheduled(cron = "0 0 10 * * ?")
    public void scheduledSync() {
        log.info("========== 定时同步任务启动(每天10点) ==========");
        try {
            SyncResult result = orderSyncService.syncPendingOrders();
            log.info("定时同步完成: 总计={}, 成功={}, 失败={}",
                    result.getTotal(), result.getSuccess(), result.getFailed());
        } catch (Exception e) {
            log.error("定时同步任务异常: {}", e.getMessage(), e);
        }
        log.info("========== 定时同步任务结束 ==========");
    }
}
