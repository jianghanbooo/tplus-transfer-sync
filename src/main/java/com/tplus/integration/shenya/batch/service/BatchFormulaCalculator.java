package com.tplus.integration.shenya.batch.service;

import com.tplus.integration.shenya.batch.BatchFieldCodes;
import com.tplus.integration.shenya.batch.entity.BatchManualEntry;
import com.tplus.integration.shenya.batch.model.BatchData;
import com.tplus.integration.shenya.batch.model.BatchRow;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.format.DateTimeFormatter;
import java.util.Map;

/**
 * 批次单35字段计算器
 * <p>
 * 计算口径按手工《采购明细》表逐列反推，已用批次333/222/444样例校验:
 * 均重截断取整、价税合计四舍五入到元、单头掉秤4位、综合单价/差额5位、
 * 单头成本4位、出肉率/毛利6位、金额2位。
 * </p>
 */
@Component
public class BatchFormulaCalculator {

    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final BigDecimal ZERO = BigDecimal.ZERO;

    /**
     * 生成一行明细
     *
     * @param data   取数结果
     * @param manual 补录数据(可为null)
     * @return 35字段行
     */
    public BatchRow calculate(BatchData data, BatchManualEntry manual) {
        BatchRow row = new BatchRow();
        row.setBatchNo(data.getBatchNo());
        Map<String, Object> v = row.getValues();
        BatchManualEntry m = manual == null ? new BatchManualEntry() : manual;

        // ---- 基础信息 ----
        v.put("ddrq", data.getBatchDate() == null ? null : DATE_FMT.format(data.getBatchDate()));
        v.put("gys", firstNonBlank(m.getSupplierName(), data.getSupplier()));
        v.put("ph", data.getBatchNo());
        v.put("cph", firstNonBlank(m.getPlateNo(), data.getPlateNo()));
        v.put("sfd", firstNonBlank(m.getOriginPlace(), data.getOrigin()));

        // ---- 补录费用(未填按0) ----
        BigDecimal transportFee = nvl(m.getTransportFee());
        BigDecimal weightAward = nvl(m.getWeightAward());
        BigDecimal referralFee = nvl(m.getReferralFee());
        BigDecimal otherExpense = nvl(m.getOtherExpense());
        BigDecimal deadPigs = nvl(m.getDeadPigs());

        v.put("ysf", transportFee);
        v.put("gls", firstNonNull(m.getMileage(), data.getMileage(), ZERO));
        v.put("dcj", weightAward);
        v.put("jsf", referralFee);
        v.put("qtkz", otherExpense);

        // ---- 进货 ----
        BigDecimal heads = firstNonNull(m.getHeads(), data.getHeads());
        BigDecimal purchaseWeight = firstNonNull(m.getPurchaseWeight(), data.getPurchaseWeight());
        BigDecimal purchasePrice = firstNonNull(m.getPurchasePrice(), data.getPurchasePrice());

        v.put("jhts", heads);
        v.put("sjz", deadPigs);
        v.put("gjzl", purchaseWeight);
        v.put("gjdj", purchasePrice);

        // ---- 计算 ----
        BigDecimal avgWeight = null;
        if (positive(heads) && purchaseWeight != null) {
            // 均重截断取整: 10280/72=142.78 -> 142
            avgWeight = purchaseWeight.divide(heads, 0, RoundingMode.DOWN);
        }
        v.put("jz", avgWeight);

        BigDecimal taxAmount = null;
        if (purchaseWeight != null && purchasePrice != null) {
            // 价税合计四舍五入到元: 92088.75 -> 92089
            taxAmount = purchaseWeight.multiply(purchasePrice).setScale(0, RoundingMode.HALF_UP);
        }
        v.put("jshj", taxAmount);

        v.put("zffs", blankToEmpty(m.getPayMethod()));
        v.put("kprq", blankToEmpty(m.getInvoiceDate()));

        v.put("mz", data.getGrossWeight());
        v.put("pz", data.getTareWeight());
        v.put("jz1", data.getLiveWeight());

        BigDecimal dropPerHead = null;
        if (positive(heads) && purchaseWeight != null) {
            dropPerHead = purchaseWeight.subtract(nvl(data.getLiveWeight()))
                    .divide(heads, 4, RoundingMode.HALF_UP);
        }
        v.put("dtdc", dropPerHead);

        BigDecimal totalCost = null;
        if (taxAmount != null) {
            totalCost = transportFee.add(weightAward).add(referralFee)
                    .add(otherExpense).add(taxAmount).setScale(2, RoundingMode.HALF_UP);
        }
        v.put("zhcb", totalCost);

        BigDecimal costPrice = null;
        if (totalCost != null && positive(data.getLiveWeight())) {
            costPrice = totalCost.divide(data.getLiveWeight(), 5, RoundingMode.HALF_UP);
        }
        v.put("zhdj", costPrice);

        BigDecimal diff = null;
        if (costPrice != null && purchasePrice != null) {
            diff = costPrice.subtract(purchasePrice).setScale(5, RoundingMode.HALF_UP);
        }
        v.put("ce", diff);

        BigDecimal costPerHead = null;
        if (totalCost != null && positive(heads)) {
            costPerHead = totalCost.divide(heads, 4, RoundingMode.HALF_UP);
        }
        v.put("dtcb", costPerHead);

        // ---- 分割/销售 ----
        BigDecimal finishedWeight = firstNonNull(m.getFinishedWeight(), data.getFinishedWeight());
        v.put("zzlfgh", finishedWeight);

        BigDecimal yieldRate = null;
        if (finishedWeight != null && positive(purchaseWeight)) {
            yieldRate = finishedWeight.divide(purchaseWeight, 6, RoundingMode.HALF_UP);
        }
        v.put("crl", yieldRate);

        BigDecimal whiteBarAmount = firstNonNull(m.getWhiteBarAmount(), data.getWhiteBarAmount());
        v.put("btxsje", whiteBarAmount == null ? null : whiteBarAmount.setScale(2, RoundingMode.HALF_UP));

        // 猪头/下水暂不取批次，留空
        v.put("ztdj", null);
        v.put("ztxsje", null);
        v.put("xsxsje", null);

        BigDecimal totalSales = nvl(whiteBarAmount).setScale(2, RoundingMode.HALF_UP);
        v.put("zxsje", totalSales);

        BigDecimal profit = null;
        if (totalCost != null) {
            profit = totalSales.subtract(totalCost).setScale(2, RoundingMode.HALF_UP);
        }
        v.put("dplr", profit);

        BigDecimal margin = null;
        if (profit != null && positive(totalCost)) {
            margin = profit.divide(totalCost, 6, RoundingMode.HALF_UP);
        }
        v.put("ml", margin);

        // ---- 提示 ----
        if (!positive(heads)) {
            row.getWarnings().add("进货头数为空，均重/单头掉秤/单头成本无法计算");
        }
        if (purchaseWeight == null || purchasePrice == null) {
            row.getWarnings().add("未匹配到进货单的购进重量/单价，可在补录页手工填写");
        }
        if (finishedWeight == null) {
            row.getWarnings().add("未匹配到产成品入库(分割后重量)");
        }
        if (whiteBarAmount == null) {
            row.getWarnings().add("未匹配到白条销售额");
        }
        if (m.getPayMethod() == null || m.getPayMethod().trim().isEmpty()) {
            row.getWarnings().add("支付方式未补录");
        }
        if (m.getInvoiceDate() == null || m.getInvoiceDate().trim().isEmpty()) {
            row.getWarnings().add("开票日期未补录");
        }

        // 保证输出顺序与表格一致
        Map<String, Object> ordered = new java.util.LinkedHashMap<String, Object>();
        for (String code : BatchFieldCodes.TITLES.keySet()) {
            ordered.put(code, v.get(code));
        }
        row.setValues(ordered);
        return row;
    }

    private static boolean positive(BigDecimal value) {
        return value != null && value.compareTo(BigDecimal.ZERO) > 0;
    }

    private static BigDecimal nvl(BigDecimal value) {
        return value == null ? ZERO : value;
    }

    private static BigDecimal firstNonNull(BigDecimal... values) {
        for (BigDecimal value : values) {
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.trim().isEmpty()) {
                return value;
            }
        }
        return "";
    }

    private static String blankToEmpty(String value) {
        return value == null ? "" : value.trim();
    }
}
