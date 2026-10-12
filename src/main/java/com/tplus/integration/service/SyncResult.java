package com.tplus.integration.service;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/**
 * 同步结果汇总
 * <p>
 * 记录一次同步操作中所有订单的同步结果，包括成功和失败的详情。
 * </p>
 */
@Data
public class SyncResult {

    /** 同步的订单总数 */
    private int total;

    /** 同步成功数 */
    private int success;

    /** 同步失败数 */
    private int failed;

    /** 每条订单的同步结果详情 */
    private List<ItemResult> results = new ArrayList<>();

    /**
     * 单条订单同步结果
     */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ItemResult {
        /** 源订单编码 */
        private String orderNo;
        /** T+调拨单外部单号 */
        private String externalCode;
        /** 是否成功 */
        private boolean success;
        /** 失败原因(成功时为null) */
        private String errorMsg;
    }

    /**
     * 记录一条成功结果
     *
     * @param orderNo      源订单编码
     * @param externalCode T+外部单号
     */
    public void addSuccess(String orderNo, String externalCode) {
        this.success++;
        this.results.add(new ItemResult(orderNo, externalCode, true, null));
    }

    /**
     * 记录一条失败结果
     *
     * @param orderNo      源订单编码
     * @param externalCode T+外部单号
     * @param errorMsg     失败原因
     */
    public void addFailure(String orderNo, String externalCode, String errorMsg) {
        this.failed++;
        this.results.add(new ItemResult(orderNo, externalCode, false, errorMsg));
    }
}
