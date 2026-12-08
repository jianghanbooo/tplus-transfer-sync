package com.tplus.integration.shenya.batch;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 批次单(TOPVchPCC)明细字段编码与中文标题
 * <p>
 * 字段编码来自《自定义单据字段-盛亚.xlsx》，明细实体 PCMLZDYMX1DTO。
 * </p>
 */
public final class BatchFieldCodes {

    /** 字段编码 -> 中文标题(保持手工表格中的顺序) */
    public static final Map<String, String> TITLES = new LinkedHashMap<String, String>();

    /** 数值字段(生成HTML/JSON时用于格式判断) */
    public static final Set<String> NUMERIC = new LinkedHashSet<String>();

    /** 7个必填补录字段 */
    public static final Set<String> MANUAL_REQUIRED = new LinkedHashSet<String>(
            Arrays.asList("ysf", "dcj", "jsf", "qtkz", "sjz", "zffs", "kprq"));

    /** 可覆盖的自动取数字段 */
    public static final Set<String> MANUAL_OPTIONAL = new LinkedHashSet<String>(
            Arrays.asList("sfd", "gls", "gys", "cph", "jhts", "gjzl", "gjdj", "zzlfgh", "btxsje"));

    static {
        put("ddrq", "订单日期");
        put("gys", "供应商");
        put("ph", "批号");
        put("cph", "车牌号");
        put("sfd", "始发地");
        put("ysf", "运输费");
        put("gls", "公里数");
        put("dcj", "掉秤奖");
        put("jsf", "介绍费");
        put("qtkz", "其他开支");
        put("jhts", "进货（头）");
        put("sjz", "死/急宰");
        put("gjzl", "购进重量（KG）");
        put("gjdj", "购进单价");
        put("jz", "均重（KG/头）");
        put("jshj", "价税合计");
        put("zffs", "支付方式");
        put("kprq", "开票日期");
        put("mz", "车+猪总重量");
        put("pz", "车辆重量");
        put("jz1", "生猪重量");
        put("dtdc", "单头掉秤");
        put("zhdj", "综合单价");
        put("ce", "差额");
        put("zhcb", "综合成本");
        put("dtcb", "单头成本");
        put("zzlfgh", "总重量（分割后）");
        put("crl", "出肉率");
        put("btxsje", "白条销售额");
        put("ztdj", "猪头单价");
        put("ztxsje", "猪头销售额");
        put("xsxsje", "下水销售额");
        put("zxsje", "总销售额");
        put("dplr", "当批利润（不含人工水电）");
        put("ml", "毛利");

        addNumeric("ysf", "gls", "dcj", "jsf", "qtkz", "jhts", "sjz", "gjzl", "gjdj",
                "jz", "jshj", "mz", "pz", "jz1", "dtdc", "zhdj", "ce", "zhcb", "dtcb",
                "zzlfgh", "crl", "btxsje", "ztdj", "ztxsje", "xsxsje", "zxsje", "dplr", "ml");
    }

    private BatchFieldCodes() {
    }

    private static void put(String code, String title) {
        TITLES.put(code, title);
    }

    private static void addNumeric(String... codes) {
        NUMERIC.addAll(Arrays.asList(codes));
    }
}
