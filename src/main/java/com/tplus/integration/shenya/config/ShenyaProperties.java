package com.tplus.integration.shenya.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 盛亚批次毛利模块配置
 * <p>
 * 对应 application.yml 中的 shenya.* 配置项。
 * </p>
 */
@Data
@Component
@ConfigurationProperties(prefix = "shenya")
public class ShenyaProperties {

    /** 称重数据接收配置 */
    private Weighbridge weighbridge = new Weighbridge();

    /** 批次毛利报表配置 */
    private Report report = new Report();

    /** 批次单生成配置 */
    private Batch batch = new Batch();

    @Data
    public static class Weighbridge {

        /** 采集器上传签名密钥，必须与采集器 config/collector.properties 的 upload.secret 一致 */
        private String uploadSecret;

        /** 是否开启签名校验(生产环境必须为true，本地联调可临时关闭) */
        private boolean authEnabled = true;

        /** 允许的请求时间偏差(秒) */
        private long maxClockSkewSeconds = 300;

        /** nonce缓存时长(分钟)，用于防重放 */
        private int nonceCacheMinutes = 10;

        /** /shenya/report/check 查询口令，生产环境请修改 */
        private String debugToken;
    }

    @Data
    public static class Report {

        /** 每日生成/更新报表时回看的天数，用于补晚上批次和晚到的销售数据 */
        private int lookbackDays = 7;
    }

    @Data
    public static class Batch {

        /** 定时任务是否启用(生成预览，不写T+) */
        private boolean enabled = true;

        /** 定时任务是否自动推送T+，验证字段映射前保持false */
        private boolean autoPush = false;

        /** 定时表达式，默认每天10:00 */
        private String cron = "0 0 10 * * ?";

        /** 统计窗口起点小时，默认10点(取前一天10点后到当天10点) */
        private int windowStartHour = 10;

        /** T+ TOP自定义单据类型编码 */
        private String voucherTypeCode = "TOPVchPCC";

        /** 表头DTO类名 */
        private String headerDtoClass = "PCMLDTO";

        /** 明细DTO类名 */
        private String detailDtoClass = "PCMLZDYMX1DTO";

        /** 明细列表属性名(通常为明细DTO类名+s) */
        private String detailListKey = "PCMLZDYMX1DTOs";

        /** 白条存货名称关键字，多个用逗号分隔 */
        private String whiteBarKeywords = "白条";

        /** 白条销售额只统计这些仓库(名称包含即可)，多个用逗号分隔；空=不限仓库 */
        private String whiteBarIncludeWarehouses = "屠宰车间";

        /** 外部单据号前缀 */
        private String externalCodePrefix = "SYPC";

        /** 查询分页大小(T+若不接受会自动回退到100) */
        private int pageSize = 500;

        /** 最大翻页数，防止异常情况下死循环 */
        private int maxPages = 60;

        /** T+取数结果缓存分钟数: 预览→补录→推送复用，0=不缓存 */
        private int enrichCacheMinutes = 30;

        /** 每类单据最多逐单拉详情的数量，防止批号预过滤失效时把T+刷爆 */
        private int maxDetailFetches = 50;

        /** 单次批次取数的总时间预算(秒)，超时停止剩余查询，避免请求长时间挂起 */
        private int lookupTimeBudgetSeconds = 180;

        /** 进货单检索窗口: 批号年月往前扩展天数(采购一般发生在批次月内及月初之前) */
        private int purchaseLookupDaysBefore = 31;

        /** 进货单检索窗口: 往后扩展天数(采购不会拖太久) */
        private int purchaseLookupDaysAfter = 7;

        /** 产成品入库检索窗口: 往前扩展天数(分割通常紧随采购) */
        private int productLookupDaysBefore = 7;

        /** 产成品入库检索窗口: 往后扩展天数(分割可能跨月) */
        private int productLookupDaysAfter = 31;

        /** 销货单检索窗口: 往前扩展天数 */
        private int saleLookupDaysBefore = 3;

        /** 销货单检索窗口: 往后扩展天数(白条销售可能持续到次月初, 但绝不能用长窗口) */
        private int saleLookupDaysAfter = 14;

        /** 调拨单检索窗口: 往前扩展天数 */
        private int transferLookupDaysBefore = 0;

        /** 调拨单检索窗口: 往后扩展天数 */
        private int transferLookupDaysAfter = 31;

        /** 定时任务每次最多检查的批次数(按最近称重时间倒序，防止一次调用T+过多) */
        private int completionMaxBatches = 20;

        /** 定时任务回看天数: 只检查最近N天有过称重记录的批次 */
        private int completionLookbackDays = 365;

        /** 称重批号在进货单找不到时，是否自动清除其称重数据(防止错号长期占用待检池) */
        private boolean orphanCleanupEnabled = true;

        /** 进货单晚录宽限天数: 称重记录入库超过该天数仍无进货单匹配，则清除该批号称重数据 */
        private int orphanCleanupGraceDays = 1;

        /** 按单个批号推送/预览时，销货/调拨检索窗口最多回看天数(窗口末端默认延伸到今天，覆盖跨月后才卖完的批次) */
        private int singleBatchLookupMaxDays = 120;

        /** 进货单列表接口 */
        private String purchaseListPath = "/tplus/api/v2/PurchaseArrivalOpenApi/FindVoucherList";

        /** 进货单详情接口 */
        private String purchaseDtoPath = "/tplus/api/v2/PurchaseArrivalOpenApi/GetVoucherDTO";

        /** 产成品入库单列表接口 */
        private String productListPath = "/tplus/api/v2/ProductReceiveOpenApi/FindVoucherList";

        /** 产成品入库单详情接口 */
        private String productDtoPath = "/tplus/api/v2/ProductReceiveOpenApi/GetVoucherDTO";

        /** 销货单列表接口 */
        private String saleListPath = "/tplus/api/v2/SaleDeliveryOpenApi/FindVoucherList";

        /** 销货单详情接口 */
        private String saleDtoPath = "/tplus/api/v2/SaleDeliveryOpenApi/GetVoucherDTO";

        /** 调拨单列表接口 */
        private String transferListPath = "/tplus/api/v2/TransVoucherOpenApi/FindVoucherList";

        /** 调拨单详情接口 */
        private String transferDtoPath = "/tplus/api/v2/TransVoucherOpenApi/GetVoucherDTO";

        /** 调拨单列表根节点 */
        private String transferRoot = "TransVoucher";

        /** 调拨单列表明细批号前缀(用于只拉命中批号的单据；T+拒绝时自动退回日期查询) */
        private String transferListDetailPrefix = "TransVoucher.TransDetails";

        /** 调拨单详情中的明细数组字段名(取不到时自动尝试 Details) */
        private String transferDetailKey = "TransDetails";

        /** 进货单明细要排除的存货关键字(如白条肉)，多个用逗号分隔；只统计生猪购进 */
        private String purchaseExcludeInventoryKeywords = "白条";

        /** 进货单表头自定义项中始发地对应的DynamicPropertyKey，留空则读不到 */
        private String originPropertyKey;

        /** 进货单表头自定义项中公里数对应的DynamicPropertyKey */
        private String mileagePropertyKey;

        /** 进货单表头自定义项中车牌号对应的DynamicPropertyKey */
        private String platePropertyKey;

        /** 进货单明细自定义项中头数对应的DynamicPropertyKey */
        private String headsPropertyKey;

        /** 销货单明细自定义项中头数对应的DynamicPropertyKey(销货按公斤记，头数取自该自定义项)；留空则按单位折头数 */
        private String saleHeadsPropertyKey;

        /** 调拨单明细自定义项中头数对应的DynamicPropertyKey；留空则按单位折头数 */
        private String transferHeadsPropertyKey;
    }
}
