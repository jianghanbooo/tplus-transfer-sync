package com.tplus.integration.shenya.batch.service;

import com.tplus.integration.client.TplusTransferClient;
import com.tplus.integration.shenya.batch.model.BatchData;
import com.tplus.integration.shenya.config.ShenyaProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 从T+补齐批次数据
 * <p>
 * 进货单 -> 供应商/头数/购进重量/单价/始发地/公里数；
 * 产成品入库单 -> 分割后总重量；
 * 销货单 -> 白条销售额。
 * 任一接口失败只记录提示，不影响称重数据生成预览。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BatchTplusEnrichmentService {

    private final TplusTransferClient tplusClient;
    private final ShenyaProperties properties;

    /** 单飞锁: 同一时间只允许一个批次取数，防止重复刷新导致T+调用量翻倍 */
    private final AtomicBoolean running = new AtomicBoolean(false);

    private volatile String activeSource = "";
    private volatile int activeListPages = 0;
    private volatile int activeDetailFetches = 0;
    private volatile long activeStartedMillis = 0L;
    private volatile long activeDeadlineMillis = 0L;
    private volatile boolean lastTruncated = false;

    /** 取数结果缓存: 同一批号集合+窗口在 TTL 内复用，预览→补录→推送不再重复查 T+ */
    private final ConcurrentHashMap<String, CacheEntry> cache = new ConcurrentHashMap<String, CacheEntry>();

    /**
     * 实时取数状态，供 /probe?what=stats 查看，便于远程判断卡在哪一类单据
     */
    public Map<String, Object> stats() {
        Map<String, Object> map = new LinkedHashMap<String, Object>();
        map.put("running", running.get());
        map.put("source", activeSource);
        map.put("listPages", activeListPages);
        map.put("detailFetches", activeDetailFetches);
        map.put("elapsedSeconds", activeStartedMillis == 0 ? 0
                : (System.currentTimeMillis() - activeStartedMillis) / 1000);
        map.put("budgetSeconds", properties.getBatch().getLookupTimeBudgetSeconds());
        return map;
    }

    private boolean overBudget() {
        return activeDeadlineMillis > 0 && System.currentTimeMillis() > activeDeadlineMillis;
    }

    /**
     * 按批号补齐数据
     * <p>
     * 不再以"某一天"为查询窗口: 先按批号推出检索窗口(批号含yyyyMM则取该月，
     * 否则取称重日期)，再在列表接口里带出明细批号，只对批号命中的单据拉详情。
     * </p>
     *
     * @param batches      称重汇总结果
     * @param overrideFrom 手工指定的起始日期(null=按批号推断)
     * @param overrideTo   手工指定的结束日期(null=按批号推断)
     */
    public void enrich(List<BatchData> batches, LocalDate overrideFrom, LocalDate overrideTo) {
        enrich(batches, overrideFrom, overrideTo, false);
    }

    /**
     * 按批号补齐数据
     * <p>
     * 不再以"某一天"为查询窗口: 先按批号推出检索窗口(批号含yyyyMM则取该月，
     * 否则取称重日期)，再在列表接口里带出明细批号，只对批号命中的单据拉详情。
     * </p>
     *
     * @param batches      称重汇总结果
     * @param overrideFrom 手工指定的起始日期(null=按批号推断)
     * @param overrideTo   手工指定的结束日期(null=按批号推断)
     * @param refresh      true=忽略缓存强制重查T+
     */
    public void enrich(List<BatchData> batches, LocalDate overrideFrom, LocalDate overrideTo,
                       boolean refresh) {
        enrich(batches, overrideFrom, overrideTo, refresh, false);
    }

    /**
     * @param headsOnly true=只判批次完成(跳过产成品入库取数)，用于定时/完成检查，减少T+调用
     */
    public void enrich(List<BatchData> batches, LocalDate overrideFrom, LocalDate overrideTo,
                       boolean refresh, boolean headsOnly) {
        if (batches.isEmpty()) {
            return;
        }
        if (!running.compareAndSet(false, true)) {
            throw new IllegalStateException("已有批次取数正在进行中(当前: " + activeSource
                    + ")，请等待完成后重试，避免重复调用T+");
        }
        try {
            activeStartedMillis = System.currentTimeMillis();
            activeDeadlineMillis = activeStartedMillis
                    + Math.max(30, properties.getBatch().getLookupTimeBudgetSeconds()) * 1000L;
            activeListPages = 0;
            activeDetailFetches = 0;
            lastTruncated = false;

            String cacheKey = cacheKey(batches, overrideFrom, overrideTo) + (headsOnly ? "|heads" : "");
            int cacheMinutes = properties.getBatch().getEnrichCacheMinutes();
            if (!refresh && cacheMinutes > 0) {
                CacheEntry cached = cache.get(cacheKey);
                if (cached != null && cached.expiresAt > System.currentTimeMillis()) {
                    applySnapshots(batches, cached.snapshots);
                    log.debug("T+取数命中缓存(剩余{}s，refresh=yes 可强制重查): 批号数={}",
                            (cached.expiresAt - System.currentTimeMillis()) / 1000, batches.size());
                    return;
                }
            }

            Map<String, BatchData> byBatch = new HashMap<String, BatchData>();
            for (BatchData data : batches) {
                byBatch.put(normalizeBatch(data.getBatchNo()), data);
            }

            // 各类单据的发生规律不同: 进货/产成品只在批次附近, 销货量极大不能用长窗口
            ShenyaProperties.Batch config = properties.getBatch();
            List<LocalDate[]> purchaseRanges = searchRanges(batches,
                    config.getPurchaseLookupDaysBefore(), config.getPurchaseLookupDaysAfter(),
                    overrideFrom, overrideTo);
            List<LocalDate[]> productRanges = searchRanges(batches,
                    config.getProductLookupDaysBefore(), config.getProductLookupDaysAfter(),
                    overrideFrom, overrideTo);
            List<LocalDate[]> saleRanges = searchRanges(batches,
                    config.getSaleLookupDaysBefore(), config.getSaleLookupDaysAfter(),
                    overrideFrom, overrideTo);
            List<LocalDate[]> transferRanges = searchRanges(batches,
                    config.getTransferLookupDaysBefore(), config.getTransferLookupDaysAfter(),
                    overrideFrom, overrideTo);

            Set<String> wanted = new LinkedHashSet<String>(byBatch.keySet());
            log.debug("T+按批次取数: 批号数={}, 进货窗口={}, 产成品窗口={}, 销货窗口={}, 调拨窗口={}, 时间预算={}s",
                    wanted.size(),
                    describeRanges(purchaseRanges),
                    describeRanges(productRanges),
                    describeRanges(saleRanges),
                    describeRanges(transferRanges),
                    config.getLookupTimeBudgetSeconds());

            Map<String, List<TradePair>> whiteBarPurchases = enrichPurchases(byBatch, wanted, purchaseRanges);
            if (!headsOnly) {
                enrichProductReceives(byBatch, wanted, productRanges);
            }
            enrichTransfers(byBatch, wanted, transferRanges);
            enrichSales(byBatch, wanted, saleRanges, whiteBarPurchases);

            if (lastTruncated) {
                for (BatchData data : batches) {
                    data.getNotes().add("T+取数触发翻页上限(max-pages)，窗口内单据可能未取全，请缩小窗口或调大 max-pages");
                }
            }
            if (cacheMinutes > 0) {
                cache.put(cacheKey, new CacheEntry(
                        System.currentTimeMillis() + cacheMinutes * 60000L, snapshot(batches)));
            }
        } finally {
            running.set(false);
            activeSource = "";
        }
    }

    // ------------------------------------------------------------------
    // 取数结果缓存
    // ------------------------------------------------------------------

    private static String cacheKey(List<BatchData> batches, LocalDate from, LocalDate to) {
        TreeSet<String> names = new TreeSet<String>();
        for (BatchData data : batches) {
            names.add(normalizeBatch(data.getBatchNo()));
        }
        return names + "|" + from + "|" + to;
    }

    private static Map<String, Snapshot> snapshot(List<BatchData> batches) {
        Map<String, Snapshot> snapshots = new HashMap<String, Snapshot>();
        for (BatchData data : batches) {
            Snapshot snap = new Snapshot();
            snap.supplier = data.getSupplier();
            snap.origin = data.getOrigin();
            snap.plateNo = data.getPlateNo();
            snap.mileage = data.getMileage();
            snap.heads = data.getHeads();
            snap.saleHeads = data.getSaleHeads();
            snap.transferHeads = data.getTransferHeads();
            snap.saleHeadsReliable = data.isSaleHeadsReliable();
            snap.transferReliable = data.isTransferReliable();
            snap.purchaseMatched = data.isPurchaseMatched();
            snap.purchaseReliable = data.isPurchaseReliable();
            snap.purchaseWeight = data.getPurchaseWeight();
            snap.purchasePrice = data.getPurchasePrice();
            snap.finishedWeight = data.getFinishedWeight();
            snap.whiteBarAmount = data.getWhiteBarAmount();
            snap.batchDate = data.getBatchDate();
            snap.notes = new ArrayList<String>(data.getNotes());
            snapshots.put(normalizeBatch(data.getBatchNo()), snap);
        }
        return snapshots;
    }

    private static void applySnapshots(List<BatchData> batches, Map<String, Snapshot> snapshots) {
        for (BatchData data : batches) {
            Snapshot snap = snapshots.get(normalizeBatch(data.getBatchNo()));
            if (snap == null) {
                continue;
            }
            if (snap.supplier != null) {
                data.setSupplier(snap.supplier);
            }
            if (snap.origin != null) {
                data.setOrigin(snap.origin);
            }
            if (snap.plateNo != null) {
                data.setPlateNo(snap.plateNo);
            }
            if (snap.mileage != null) {
                data.setMileage(snap.mileage);
            }
            if (snap.heads != null) {
                data.setHeads(snap.heads);
            }
            if (snap.saleHeads != null) {
                data.setSaleHeads(snap.saleHeads);
            }
            if (snap.transferHeads != null) {
                data.setTransferHeads(snap.transferHeads);
            }
            data.setSaleHeadsReliable(snap.saleHeadsReliable);
            data.setTransferReliable(snap.transferReliable);
            data.setPurchaseMatched(snap.purchaseMatched);
            data.setPurchaseReliable(snap.purchaseReliable);
            if (snap.purchaseWeight != null) {
                data.setPurchaseWeight(snap.purchaseWeight);
            }
            if (snap.purchasePrice != null) {
                data.setPurchasePrice(snap.purchasePrice);
            }
            if (snap.finishedWeight != null) {
                data.setFinishedWeight(snap.finishedWeight);
            }
            if (snap.whiteBarAmount != null) {
                data.setWhiteBarAmount(snap.whiteBarAmount);
            }
            if (snap.batchDate != null) {
                data.setBatchDate(snap.batchDate);
            }
            for (String note : snap.notes) {
                if (!data.getNotes().contains(note)) {
                    data.getNotes().add(note);
                }
            }
        }
    }

    private static class CacheEntry {
        final long expiresAt;
        final Map<String, Snapshot> snapshots;

        CacheEntry(long expiresAt, Map<String, Snapshot> snapshots) {
            this.expiresAt = expiresAt;
            this.snapshots = snapshots;
        }
    }

    private static class Snapshot {
        String supplier;
        String origin;
        String plateNo;
        BigDecimal mileage;
        BigDecimal heads;
        BigDecimal saleHeads;
        BigDecimal transferHeads;
        boolean saleHeadsReliable;
        boolean transferReliable;
        boolean purchaseMatched;
        boolean purchaseReliable;
        BigDecimal purchaseWeight;
        BigDecimal purchasePrice;
        BigDecimal finishedWeight;
        BigDecimal whiteBarAmount;
        LocalDate batchDate;
        List<String> notes;
    }

    /**
     * 检索窗口按批号分别推断后合并:
     * 批号含 yyyyMM 取该月，否则用称重日期锚定，再按配置前后扩展；
     * 相互重叠(或仅间隔1天)的窗口合并，避免不同月份的批次被并成一个跨年大窗口。
     */
    private List<LocalDate[]> searchRanges(List<BatchData> batches, int before, int after,
                                           LocalDate overrideFrom, LocalDate overrideTo) {
        before = Math.max(0, before);
        after = Math.max(0, after);
        LocalDate today = LocalDate.now();
        List<LocalDate[]> ranges = new ArrayList<LocalDate[]>();
        for (BatchData data : batches) {
            LocalDate[] range = batchWindow(data, before, after);
            if (range == null) {
                continue;
            }
            LocalDate min = range[0];
            LocalDate max = range[1];
            // 查询条件不能落在未来，否则T+会返回空
            if (max.isAfter(today)) {
                max = today;
            }
            if (min.isAfter(today)) {
                min = today;
            }
            if (overrideFrom != null) {
                min = overrideFrom;
            }
            if (overrideTo != null) {
                max = overrideTo;
            }
            if (min.isAfter(max)) {
                LocalDate swap = min;
                min = max;
                max = swap;
            }
            ranges.add(new LocalDate[]{min, max});
        }
        if (ranges.isEmpty()) {
            ranges.add(new LocalDate[]{today, today});
        }
        ranges.sort((a, b) -> a[0].compareTo(b[0]));
        List<LocalDate[]> merged = new ArrayList<LocalDate[]>();
        for (LocalDate[] range : ranges) {
            LocalDate[] last = merged.isEmpty() ? null : merged.get(merged.size() - 1);
            if (last != null && !range[0].isAfter(last[1].plusDays(1))) {
                if (range[1].isAfter(last[1])) {
                    last[1] = range[1];
                }
            } else {
                merged.add(new LocalDate[]{range[0], range[1]});
            }
        }
        return merged;
    }

    private static String describeRanges(List<LocalDate[]> ranges) {
        StringBuilder builder = new StringBuilder("[");
        for (int i = 0; i < ranges.size(); i++) {
            if (i > 0) {
                builder.append(", ");
            }
            builder.append(ranges.get(i)[0]).append('~').append(ranges.get(i)[1]);
        }
        return builder.append(']').toString();
    }

    private LocalDate[] batchWindow(BatchData data, int before, int after) {
        String batchNo = normalizeBatch(data.getBatchNo());
        if (batchNo.length() >= 6) {
            try {
                int year = Integer.parseInt(batchNo.substring(0, 4));
                int month = Integer.parseInt(batchNo.substring(4, 6));
                if (year >= 2000 && year <= 2100 && month >= 1 && month <= 12) {
                    LocalDate first = LocalDate.of(year, month, 1);
                    return new LocalDate[]{first.minusDays(before),
                            first.plusMonths(1).minusDays(1).plusDays(after)};
                }
            } catch (NumberFormatException ignored) {
                // 批号不以年月开头，退回称重日期
            }
        }
        LocalDate anchor = data.getBatchDate();
        if (anchor != null) {
            return new LocalDate[]{anchor.minusDays(before), anchor.plusDays(after)};
        }
        return null;
    }

    /**
     * 进货单取数；同时返回白条等分割品采购行(批号->日期/数量/单价)，供销货过账剔除。
     */
    private Map<String, List<TradePair>> enrichPurchases(Map<String, BatchData> byBatch, Set<String> wanted,
                                                         List<LocalDate[]> ranges) {
        ShenyaProperties.Batch config = properties.getBatch();
        activeSource = "进货单";
        Map<String, List<TradePair>> whiteBarPurchases = new HashMap<String, List<TradePair>>();
        // 先固化称重车牌: 进货单取数会改写 data.plateNo，后续同类明细行仍需用原始称重车牌匹配
        Map<String, String> weighingPlates = new HashMap<String, String>();
        for (Map.Entry<String, BatchData> entry : byBatch.entrySet()) {
            weighingPlates.put(entry.getKey(), entry.getValue().getPlateNo());
        }
        // 取数失败/超预算时不能据此认为"进货单没有该批号"，避免误删称重数据
        boolean reliable = true;
        try {
            Set<String> idSet = new LinkedHashSet<String>();
            for (LocalDate[] range : ranges) {
                if (overBudget()) {
                    reliable = false;
                    break;
                }
                idSet.addAll(findVoucherIds(config.getPurchaseListPath(), "PurchaseArrival",
                        "PurchaseArrival.Details", wanted, range[0], range[1]));
            }
            List<String> allIds = new ArrayList<String>(idSet);
            log.debug("T+进货单查询: 窗口数={}, 单据数={}", ranges.size(), allIds.size());
            List<String> ids = limitDetailFetches(allIds, "进货单");
            if (ids.size() < allIds.size() || lastTruncated) {
                // 详情未取全时无法确认"进货单没有该批号"，禁止本轮清理
                reliable = false;
                log.warn("T+进货单详情未取全(共{}张/仅取{}张)，本轮不清理无进货单批号",
                        allIds.size(), ids.size());
            }

            Set<String> excludeKeywords = splitKeywords(config.getPurchaseExcludeInventoryKeywords());
            int dtoFailures = 0;
            for (String id : ids) {
                if (overBudget()) {
                    reliable = false;
                    log.warn("T+进货单取数超出时间预算{}s，剩余{}张不再拉详情",
                            config.getLookupTimeBudgetSeconds(), ids.size() - activeDetailFetches);
                    break;
                }
                activeDetailFetches++;
                Map<String, Object> dto = getVoucherDto(config.getPurchaseDtoPath(), id);
                if (dto == null) {
                    dtoFailures++;
                    continue;
                }
                String voucherDate = first10(str(dto.get("VoucherDate")));
                String supplier = str(asMap(dto.get("Partner")).get("Name"));
                String origin = dynamicValue(dto, config.getOriginPropertyKey());
                String plate = dynamicValue(dto, config.getPlatePropertyKey());
                BigDecimal mileage = decimal(dynamicValue(dto, config.getMileagePropertyKey()));

                List<?> details = firstList(dto.get("Details"), dto.get("VoucherDetails"));
                LocalDate purchaseDay = parseDate(voucherDate);
                for (Object item : details) {
                    Map<String, Object> detail = asMap(item);
                    String detailBatch = normalizeBatch(str(detail.get("Batch")));
                    // 只统计生猪购进: 白条等分割品采购不计入购进，但记下来用于剔除购销过账
                    if (matchesKeyword(inventoryText(detail), excludeKeywords)) {
                        if (!detailBatch.isEmpty() && purchaseDay != null) {
                            LineQty tradeQty = parsePurchaseQuantity(detail, config.getHeadsPropertyKey());
                            BigDecimal tradePrice = firstDecimal(detail.get("OrigDiscountPrice"),
                                    detail.get("Price"), detail.get("OrigTaxPrice"));
                            if (tradeQty.weight != null && tradePrice != null) {
                                List<TradePair> list = whiteBarPurchases.get(detailBatch);
                                if (list == null) {
                                    list = new ArrayList<TradePair>();
                                    whiteBarPurchases.put(detailBatch, list);
                                }
                                list.add(new TradePair(purchaseDay, tradeQty.weight, tradePrice));
                            }
                        }
                        continue;
                    }
                    String batchNo = detailBatch;
                    if (batchNo.isEmpty()) {
                        continue;
                    }
                    BatchData data = byBatch.get(batchNo);
                    if (data == null) {
                        continue;
                    }
                    data.setPurchaseMatched(true);

                    LineQty qty = parsePurchaseQuantity(detail, config.getHeadsPropertyKey());
                    if (qty.heads != null) {
                        data.setHeads(add(data.getHeads(), qty.heads));
                    }
                    if (qty.weight != null) {
                        data.setPurchaseWeight(add(data.getPurchaseWeight(), qty.weight));
                    }
                    BigDecimal price = firstDecimal(detail.get("OrigDiscountPrice"),
                            detail.get("Price"), detail.get("OrigTaxPrice"));
                    if (price != null) {
                        data.setPurchasePrice(price);
                    }

                    if (!isEmpty(supplier)) {
                        data.setSupplier(supplier);
                    }
                    if (!isEmpty(origin)) {
                        data.setOrigin(origin);
                    }
                    if (!isEmpty(plate)) {
                        data.setPlateNo(resolvePurchasePlate(weighingPlates.get(batchNo), plate));
                    }
                    if (mileage != null) {
                        data.setMileage(mileage);
                    }
                    LocalDate voucherDay = parseDate(voucherDate);
                    if (voucherDay != null) {
                        data.setBatchDate(voucherDay);
                    }
                }
            }
            if (dtoFailures > 0) {
                reliable = false;
                log.warn("T+进货单有{}张详情为空，本轮不清理无进货单批号", dtoFailures);
            }
        } catch (Exception e) {
            reliable = false;
            log.warn("T+进货单取数失败，批次预览将缺少供应商/购进数据: {}", e.getMessage());
            markNote(byBatch, "进货单取数失败: " + brief(e));
        }
        for (BatchData data : byBatch.values()) {
            data.setPurchaseReliable(reliable);
        }
        return whiteBarPurchases;
    }

    /** 进货单表头车牌的分隔符: 一张进货单可能录多个批次，车牌以"、"等分隔 */
    private static final String[] PLATE_SEPARATORS =
            {"、", "，", ",", "；", ";", "/", "|", "\n", "\r", "\t", " "};

    /**
     * 进货单表头车牌可能是多个，形如 "渝DX2162、渝AR5Z69"。
     * 规则: 称重车牌能在表头车牌中匹配到 -> 取匹配到的那个；匹配不上或表头为空 -> 以进货单为准。
     */
    static String resolvePurchasePlate(String weighingPlate, String headerPlate) {
        String header = headerPlate == null ? "" : headerPlate.trim();
        if (header.isEmpty()) {
            return weighingPlate;
        }
        String weigh = weighingPlate == null ? "" : weighingPlate.trim();
        if (weigh.isEmpty()) {
            return header;
        }
        String weighKey = plateKey(weigh);
        for (String part : splitPlates(header)) {
            if (plateKey(part).equals(weighKey)) {
                return part;
            }
        }
        return header;
    }

    private static List<String> splitPlates(String value) {
        List<String> parts = new ArrayList<String>();
        if (value == null) {
            return parts;
        }
        String normalized = value;
        for (String separator : PLATE_SEPARATORS) {
            normalized = normalized.replace(separator, ",");
        }
        for (String part : normalized.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                parts.add(trimmed);
            }
        }
        return parts;
    }

    private static String plateKey(String value) {
        StringBuilder sb = new StringBuilder();
        for (char c : (value == null ? "" : value).toCharArray()) {
            if (Character.isWhitespace(c)) {
                continue;
            }
            sb.append(Character.toUpperCase(c));
        }
        return sb.toString();
    }

    /**
     * 进货单明细中头数与购进重量的识别:
     * 单位=头 -> Quantity为头数，Quantity2/BaseQuantity为重量；
     * 单位=kg -> Quantity为重量，Quantity2为头数(若单位2是头)；
     * 配置了自定义项 headsPropertyKey 时优先使用该自定义项作为头数。
     */
    private static LineQty parsePurchaseQuantity(Map<String, Object> detail, String headsPropertyKey) {
        LineQty result = new LineQty();
        BigDecimal q1 = decimal(detail.get("Quantity"));
        BigDecimal q2 = decimal(detail.get("Quantity2"));
        BigDecimal base = decimal(detail.get("BaseQuantity"));
        String unit = str(asMap(detail.get("Unit")).get("Name"));
        String unit2 = str(asMap(detail.get("Unit2")).get("Name"));

        if (!isEmpty(headsPropertyKey)) {
            result.heads = decimal(dynamicValue(detail, headsPropertyKey));
        }

        if (isHeadUnit(unit)) {
            result.heads = result.heads == null ? q1 : result.heads;
            result.weight = isKgUnit(unit2) ? q2 : firstDecimal(q2, base);
        } else if (isKgUnit(unit)) {
            result.weight = q1;
            if (isHeadUnit(unit2)) {
                result.heads = result.heads == null ? q2 : result.heads;
            }
        } else {
            result.weight = firstDecimal(q2, q1, base);
            if (isHeadUnit(unit2)) {
                result.heads = result.heads == null ? q2 : result.heads;
            }
        }
        return result;
    }

    private void enrichProductReceives(Map<String, BatchData> byBatch, Set<String> wanted,
                                       List<LocalDate[]> ranges) {
        if (scanProductRows(byBatch, wanted, ranges)) {
            return;
        }
        enrichProductReceivesViaDetails(byBatch, wanted, ranges);
    }

    private void enrichProductReceivesViaDetails(Map<String, BatchData> byBatch, Set<String> wanted,
                                                 List<LocalDate[]> ranges) {
        ShenyaProperties.Batch config = properties.getBatch();
        activeSource = "产成品入库单";
        try {
            Set<String> idSet = new LinkedHashSet<String>();
            for (LocalDate[] range : ranges) {
                if (overBudget()) {
                    break;
                }
                idSet.addAll(findVoucherIds(config.getProductListPath(), "RDRecord",
                        "RDRecord.RDRecordDetails", wanted, range[0], range[1]));
            }
            List<String> ids = new ArrayList<String>(idSet);
            log.debug("T+产成品入库单查询: 窗口数={}, 单据数={}", ranges.size(), ids.size());
            ids = limitDetailFetches(ids, "产成品入库单");

            for (String id : ids) {
                if (overBudget()) {
                    log.warn("T+产成品入库单取数超出时间预算{}s，剩余不再拉详情",
                            config.getLookupTimeBudgetSeconds());
                    break;
                }
                activeDetailFetches++;
                Map<String, Object> dto = getVoucherDto(config.getProductDtoPath(), id);
                if (dto == null) {
                    continue;
                }
                List<?> details = firstList(dto.get("RDRecordDetails"), dto.get("Details"));
                for (Object item : details) {
                    Map<String, Object> detail = asMap(item);
                    String batchNo = normalizeBatch(str(detail.get("Batch")));
                    if (batchNo.isEmpty()) {
                        continue;
                    }
                    BatchData data = byBatch.get(batchNo);
                    if (data == null) {
                        continue;
                    }
                    BigDecimal weight = parseWeight(detail);
                    if (weight != null) {
                        data.setFinishedWeight(add(data.getFinishedWeight(), weight));
                    }
                }
            }
        } catch (Exception e) {
            log.warn("T+产成品入库取数失败，分割后重量将为空: {}", e.getMessage());
            markNote(byBatch, "产成品入库取数失败: " + brief(e));
        }
    }

    /**
     * 调拨单取数: 按明细批号汇总调拨头数。
     * 批次完成条件使用: 进货头数 = 销货头数 + 调拨头数。
     * 接口失败、翻页截断、明细无批号字段时标记为不可信，避免误判批次完成。
     */
    private void enrichTransfers(Map<String, BatchData> byBatch, Set<String> wanted,
                                 List<LocalDate[]> ranges) {
        if (scanTransferRows(byBatch, wanted, ranges)) {
            return;
        }
        enrichTransfersViaDetails(byBatch, wanted, ranges);
    }

    private void enrichTransfersViaDetails(Map<String, BatchData> byBatch, Set<String> wanted,
                                           List<LocalDate[]> ranges) {
        ShenyaProperties.Batch config = properties.getBatch();
        activeSource = "调拨单";
        boolean reliable = true;
        String failReason = null;
        try {
            Set<String> idSet = new LinkedHashSet<String>();
            for (LocalDate[] range : ranges) {
                if (overBudget()) {
                    reliable = false;
                    failReason = "时间预算用尽";
                    break;
                }
                idSet.addAll(findVoucherIds(config.getTransferListPath(), config.getTransferRoot(),
                        config.getTransferListDetailPrefix(), wanted, range[0], range[1]));
            }
            if (lastTruncated) {
                reliable = false;
                failReason = "列表翻页达到上限";
            }
            List<String> ids = new ArrayList<String>(idSet);
            log.debug("T+调拨单查询: 窗口数={}, 单据数={}", ranges.size(), ids.size());
            int beforeLimit = ids.size();
            ids = limitDetailFetches(ids, "调拨单");
            if (ids.size() < beforeLimit) {
                reliable = false;
                failReason = "详情拉取超过上限";
            }

            boolean sawDetail = false;
            boolean sawBatchField = false;
            for (String id : ids) {
                if (overBudget()) {
                    reliable = false;
                    failReason = "时间预算用尽";
                    break;
                }
                activeDetailFetches++;
                Map<String, Object> dto = getVoucherDto(config.getTransferDtoPath(), id);
                if (dto == null) {
                    reliable = false;
                    failReason = "单据详情为空";
                    continue;
                }
                List<?> details = firstList(dto.get(config.getTransferDetailKey()),
                        dto.get("TransDetails"), dto.get("Details"));
                for (Object item : details) {
                    Map<String, Object> detail = asMap(item);
                    if (detail.isEmpty()) {
                        continue;
                    }
                    sawDetail = true;
                    if (detail.containsKey("Batch")) {
                        sawBatchField = true;
                    }
                    String batchNo = normalizeBatch(str(detail.get("Batch")));
                    if (batchNo.isEmpty()) {
                        continue;
                    }
                    BatchData data = byBatch.get(batchNo);
                    if (data == null) {
                        continue;
                    }
                    data.setTransferMatchedRows(data.getTransferMatchedRows() + 1);
                    if (data.getTransferUnitSample() == null) {
                        String props = dynamicPropsSample(detail);
                        String headerProps = dynamicPropsSample(dto);
                        String sample = describeDetailUnit(detail);
                        if (!props.isEmpty()) {
                            sample = sample + "；明细动态项[" + props + "]";
                        }
                        if (!headerProps.isEmpty()) {
                            sample = sample + "；表头动态项[" + headerProps + "]";
                        }
                        data.setTransferUnitSample(sample);
                    }
                    LineQty qty = parsePurchaseQuantity(detail, config.getTransferHeadsPropertyKey());
                    if (qty.heads != null) {
                        data.setTransferHeads(add(data.getTransferHeads(), qty.heads));
                    }
                }
            }
            if (sawDetail && !sawBatchField) {
                reliable = false;
                failReason = "调拨单明细未返回批号字段";
            }
        } catch (Exception e) {
            reliable = false;
            failReason = brief(e);
            log.warn("T+调拨单取数失败，批次完成判断将不启用: {}", e.getMessage());
            markNote(byBatch, "调拨单取数失败: " + brief(e));
        }
        if (!reliable && failReason != null && !failReason.startsWith("调拨单")) {
            markNote(byBatch, "调拨单取数不完整: " + failReason);
        }
        for (String key : byBatch.keySet()) {
            byBatch.get(key).setTransferReliable(reliable);
        }
    }

    /**
     * 销货单取数；优先直接在列表里汇总白条金额(不逐单拉详情)，
     * 列表字段不满足时回退到逐单详情。
     * 同批号、同日期、同数量、同单价的白条销售行视为采购的购销过账，与进货单配对剔除。
     */
    private void enrichSales(Map<String, BatchData> byBatch, Set<String> wanted,
                             List<LocalDate[]> ranges,
                             Map<String, List<TradePair>> whiteBarPurchases) {
        ShenyaProperties.Batch config = properties.getBatch();
        activeSource = "销货单";
        Set<String> keywords = splitKeywords(config.getWhiteBarKeywords());
        Set<String> warehouseKeywords = splitKeywords(config.getWhiteBarIncludeWarehouses());
        int skippedTrades = 0;
        try {
            SaleScan scan = null;
            try {
                // 用副本匹配过账，扫描中途失败回退详情时不影响原始候选
                Map<String, List<TradePair>> scanTrades = copyTrades(whiteBarPurchases);
                scan = scanSaleRows(wanted, ranges, keywords, warehouseKeywords, scanTrades);
            } catch (RuntimeException e) {
                log.warn("销货单列表直取金额失败，回退逐单详情: {}", brief(e));
            }
            if (scan != null && scan.amountUsable) {
                for (Map.Entry<String, BigDecimal> entry : scan.amountByBatch.entrySet()) {
                    BatchData data = byBatch.get(entry.getKey());
                    if (data != null) {
                        data.setWhiteBarAmount(add(data.getWhiteBarAmount(), entry.getValue()));
                    }
                }
                for (Map.Entry<String, BigDecimal> entry : scan.headsByBatch.entrySet()) {
                    BatchData data = byBatch.get(entry.getKey());
                    if (data != null) {
                        data.setSaleHeads(add(data.getSaleHeads(), entry.getValue()));
                    }
                }
                for (BatchData data : byBatch.values()) {
                    data.setSaleHeadsReliable(scan.complete);
                    String key = normalizeBatch(data.getBatchNo());
                    Integer matched = scan.matchedByBatch.get(key);
                    data.setSaleMatchedRows(matched == null ? 0 : matched);
                    data.setSaleUnitSample(scan.sampleByBatch.get(key));
                    BigDecimal heads = data.getSaleHeads();
                    boolean headsZero = heads == null || heads.compareTo(BigDecimal.ZERO) == 0;
                    if (headsZero && data.getSaleMatchedRows() > 0 && byBatch.size() == 1) {
                        String props = sampleSaleDynamicProps(new ArrayList<String>(scan.voucherIds), data.getBatchNo());
                        if (!props.isEmpty()) {
                            String base = data.getSaleUnitSample() == null ? "" : data.getSaleUnitSample() + "；";
                            data.setSaleUnitSample(base + "动态项[" + props + "]");
                        }
                    }
                }
                if (!scan.complete) {
                    markNote(byBatch, "销货单取数超出时间预算或翻页上限，白条销售额/销货头数可能不完整");
                }
                log.debug("T+销货单列表直取金额: 窗口数={}, 明细行={}, 命中批号={}, 过账剔除={}行, 仓库过滤跳过={}行, 未拉详情",
                        ranges.size(), scan.rows, scan.amountByBatch.size(), scan.tradeSkipped,
                        scan.warehouseSkipped);
                return;
            }

            List<String> ids;
            if (scan != null && !scan.voucherIds.isEmpty()) {
                ids = new ArrayList<String>(scan.voucherIds);
            } else {
                Set<String> idSet = new LinkedHashSet<String>();
                for (LocalDate[] range : ranges) {
                    if (overBudget()) {
                        break;
                    }
                    idSet.addAll(findVoucherIds(config.getSaleListPath(), "SaleDelivery",
                            "SaleDelivery.SaleDeliveryDetails", wanted, range[0], range[1]));
                }
                ids = new ArrayList<String>(idSet);
            }
            log.debug("T+销货单查询(逐单详情): 窗口数={}, 单据数={}", ranges.size(), ids.size());

            boolean reliable = true;
            int beforeLimit = ids.size();
            ids = limitDetailFetches(ids, "销货单");
            if (ids.size() < beforeLimit) {
                reliable = false;
                markNote(byBatch, "销货单详情拉取超过上限，销货头数可能不完整");
            }
            if (lastTruncated) {
                reliable = false;
                markNote(byBatch, "销货单列表翻页达到上限，销货头数可能不完整");
            }
            boolean sawDetail = false;
            boolean sawBatchField = false;
            for (String id : ids) {
                if (overBudget()) {
                    reliable = false;
                    log.warn("T+销货单取数超出时间预算{}s，剩余不再拉详情",
                            config.getLookupTimeBudgetSeconds());
                    break;
                }
                activeDetailFetches++;
                Map<String, Object> dto = getVoucherDto(config.getSaleDtoPath(), id);
                if (dto == null) {
                    reliable = false;
                    continue;
                }
                List<?> details = firstList(dto.get("SaleDeliveryDetails"), dto.get("Details"));
                LocalDate saleDay = parseDate(first10(str(dto.get("VoucherDate"))));
                for (Object item : details) {
                    Map<String, Object> detail = asMap(item);
                    if (detail.isEmpty()) {
                        continue;
                    }
                    sawDetail = true;
                    if (detail.containsKey("Batch")) {
                        sawBatchField = true;
                    }
                    String batchNo = normalizeBatch(str(detail.get("Batch")));
                    if (batchNo.isEmpty()) {
                        continue;
                    }
                    BatchData data = byBatch.get(batchNo);
                    if (data == null) {
                        continue;
                    }
                    data.setSaleMatchedRows(data.getSaleMatchedRows() + 1);
                    if (data.getSaleUnitSample() == null) {
                        String props = dynamicPropsSample(detail);
                        String headerProps = dynamicPropsSample(dto);
                        String sample = describeDetailUnit(detail);
                        if (!props.isEmpty()) {
                            sample = sample + "；明细动态项[" + props + "]";
                        }
                        if (!headerProps.isEmpty()) {
                            sample = sample + "；表头动态项[" + headerProps + "]";
                        }
                        data.setSaleUnitSample(sample);
                    }
                    LineQty saleQty = parsePurchaseQuantity(detail, config.getSaleHeadsPropertyKey());
                    String inventory = str(asMap(detail.get("Inventory")).get("Name"))
                            + " " + str(asMap(detail.get("Inventory")).get("Code"));
                    if (!keywords.isEmpty() && !matchesKeyword(inventory, keywords)) {
                        continue;
                    }
                    String warehouse = str(asMap(detail.get("Warehouse")).get("Name"));
                    if (!warehouseKeywords.isEmpty() && !matchesKeyword(warehouse, warehouseKeywords)) {
                        continue;
                    }
                    BigDecimal amount = firstDecimal(detail.get("OrigTaxAmount"),
                            detail.get("Amount"), detail.get("OrigDiscountAmount"));
                    BigDecimal salePrice = firstDecimal(detail.get("OrigDiscountPrice"),
                            detail.get("Price"), detail.get("OrigTaxPrice"));
                    if (matchTrade(whiteBarPurchases.get(batchNo), saleDay, saleQty.weight, salePrice)) {
                        skippedTrades++;
                        log.debug("剔除白条购销过账明细: 批号={}, 日期={}, 数量={}, 单价={}, 金额={}",
                                batchNo, saleDay, saleQty.weight, salePrice, amount);
                        continue;
                    }
                    if (amount != null) {
                        data.setWhiteBarAmount(add(data.getWhiteBarAmount(), amount));
                    }
                    if (saleQty.heads != null) {
                        data.setSaleHeads(add(data.getSaleHeads(), saleQty.heads));
                    }
                }
            }
            if (sawDetail && !sawBatchField) {
                reliable = false;
                markNote(byBatch, "销货单明细未返回批号字段，销货头数不可信");
            }
            for (BatchData data : byBatch.values()) {
                data.setSaleHeadsReliable(reliable);
            }
            if (skippedTrades > 0) {
                log.debug("销货单白条过账剔除完成: 共剔除{}行", skippedTrades);
            }
        } catch (Exception e) {
            log.warn("T+销货单取数失败，白条销售额将为空: {}", e.getMessage());
            markNote(byBatch, "销货单取数失败: " + brief(e));
            for (BatchData data : byBatch.values()) {
                data.setSaleHeadsReliable(false);
            }
        }
    }

    /**
     * 销货单列表直取: selectFields 带出明细存货/数量/单价/金额，
     * 一条明细一行；批号命中目标批次时直接按行汇总白条金额。
     * 任一必需列缺失则 amountUsable=false，由调用方回退逐单详情。
     */
    private SaleScan scanSaleRows(Set<String> wanted, List<LocalDate[]> ranges,
                                  Set<String> keywords, Set<String> warehouseKeywords,
                                  Map<String, List<TradePair>> whiteBarPurchases) {
        ShenyaProperties.Batch config = properties.getBatch();
        String path = config.getSaleListPath();
        String root = "SaleDelivery";
        String prefix = "SaleDelivery.SaleDeliveryDetails";

        // 销货列表 selectFields 按官方 DTO 收敛(销货明细无 Amount/Price/BaseQuantity;
        // 金额/单价只有 OrigTaxAmount/OrigDiscountAmount/OrigDiscountPrice/OrigTaxPrice)。
        // 选到不存在的字段会报 code=999 ORM语法错误，导致直取失败退回逐单详情。
        List<String> selectFields = new ArrayList<String>(Arrays.asList(
                root + ".ID", root + ".VoucherDate", root + ".Code",
                prefix + ".Batch",
                prefix + ".Inventory.Code", prefix + ".Inventory.Name",
                prefix + ".Quantity", prefix + ".Quantity2",
                prefix + ".Unit.Name", prefix + ".Unit2.Name",
                prefix + ".OrigTaxAmount", prefix + ".OrigDiscountAmount",
                prefix + ".OrigDiscountPrice", prefix + ".OrigTaxPrice"));
        if (!warehouseKeywords.isEmpty()) {
            selectFields.add(prefix + ".Warehouse.Name");
        }
        // 销货按公斤记，头数在明细自定义项(如 priuserdefdecm1)；尝试在列表里直接取该列，省掉逐单详情
        String saleHeadsKey = config.getSaleHeadsPropertyKey();
        boolean useHeadsColumn = saleHeadsKey != null && !saleHeadsKey.trim().isEmpty();
        if (useHeadsColumn) {
            selectFields.add(prefix + "." + saleHeadsKey.trim());
        }

        SaleScan scan = new SaleScan();
        int pageSize = config.getPageSize();
        boolean columnsChecked = false;

        for (LocalDate[] range : ranges) {
            if (overBudget()) {
                scan.complete = false;
                break;
            }
            List<Map<String, Object>> dateItems = new ArrayList<Map<String, Object>>();
            dateItems.add(dateItem(range[0]));
            dateItems.add(dateItem(range[1]));

            String previousSignature = null;
            for (int page = 0; page < config.getMaxPages(); page++) {
                if (overBudget()) {
                    scan.complete = false;
                    log.warn("T+销货单列表超出时间预算{}s，停止翻页: 已完成页数={}",
                            config.getLookupTimeBudgetSeconds(), activeListPages);
                    break;
                }
                Map<String, Object> body = new LinkedHashMap<String, Object>();
                body.put("pageSize", pageSize);
                body.put("pageIndex", page);
                body.put("selectFields", selectFields);
                Map<String, Object> paramDic = new LinkedHashMap<String, Object>();
                paramDic.put(root + ".VoucherDate", dateItems);
                body.put("paramDic", paramDic);

                Map<String, Object> response;
                try {
                    response = tplusClient.postJson(path, body);
                    activeListPages++;
                    assertSuccess(response, path);
                } catch (RuntimeException e) {
                    if (page == 0 && pageSize > 100) {
                        log.warn("销货列表 pageSize={} 不被接受，回退100重试: {}", pageSize, brief(e));
                        pageSize = 100;
                        body.put("pageSize", pageSize);
                        response = tplusClient.postJson(path, body);
                        activeListPages++;
                        assertSuccess(response, path);
                    } else {
                        throw e;
                    }
                }
                Map<String, Object> data = asMap(response.get("data"));
                List<?> rows = firstList(data.get("Rows"));
                List<?> columns = firstList(data.get("Columns"));

                if (!columnsChecked) {
                    columnsChecked = true;
                    scan.idIndex = columnIndex(columns, "id");
                    scan.dateIndex = columnEndingWith(columns, "voucherdate");
                    scan.batchIndex = batchColumnIndex(columns);
                    scan.invNameIndex = columnEndingWith(columns, "inventoryname");
                    scan.invCodeIndex = columnEndingWith(columns, "inventorycode");
                    scan.qtyIndex = columnEndingWith(columns, "quantity", "base");
                    scan.qty2Index = columnEndingWith(columns, "quantity2");
                    scan.baseIndex = columnEndingWith(columns, "basequantity");
                    scan.unitIndex = columnEndingWith(columns, "unitname");
                    scan.unit2Index = columnEndingWith(columns, "unit2name");
                    scan.warehouseIndex = warehouseKeywords.isEmpty()
                            ? -1 : columnEndingWith(columns, "warehousename");
                    scan.amountIndexes = columnEndingWithAll(columns,
                            "origtaxamount", "amount", "origdiscountamount");
                    scan.priceIndexes = columnEndingWithAll(columns,
                            "origdiscountprice", "price", "origtaxprice");
                    scan.headsPropIndex = useHeadsColumn
                            ? columnEndingWith(columns, saleHeadsKey.trim().toLowerCase(Locale.ROOT)) : -1;
                    scan.amountUsable = scan.idIndex >= 0 && scan.dateIndex >= 0
                            && scan.batchIndex >= 0 && (scan.invNameIndex >= 0 || scan.invCodeIndex >= 0)
                            && scan.qtyIndex >= 0 && scan.unitIndex >= 0
                            && (warehouseKeywords.isEmpty() || scan.warehouseIndex >= 0)
                            && scan.amountIndexes.length > 0 && scan.priceIndexes.length > 0;
                    if (!scan.amountUsable) {
                        log.debug("销货列表缺少直取金额所需列，改用逐单详情: 列={}", columns);
                    }
                    if (scan.batchIndex < 0) {
                        log.debug("销货列表未返回批号列，回退按批号查询+逐单详情");
                        return scan;
                    }
                }

                if (rows.isEmpty()) {
                    break;
                }
                String firstId = valueAt(firstList(rows.get(0)), scan.idIndex);
                String lastId = valueAt(firstList(rows.get(rows.size() - 1)), scan.idIndex);
                String signature = rows.size() + "|" + firstId + "|" + lastId;
                if (page > 0 && signature.equals(previousSignature)) {
                    log.warn("T+销货列表翻页返回重复内容，停止翻页: path={}, page={}", path, page);
                    break;
                }
                previousSignature = signature;

                for (Object rowObj : rows) {
                    List<?> row = firstList(rowObj);
                    String batchNo = normalizeBatch(valueAt(row, scan.batchIndex));
                    if (scan.batchIndex >= 0 && !wanted.contains(batchNo)) {
                        continue;
                    }
                    Integer matched = scan.matchedByBatch.get(batchNo);
                    scan.matchedByBatch.put(batchNo, matched == null ? 1 : matched + 1);
                    if (!scan.sampleByBatch.containsKey(batchNo)) {
                        scan.sampleByBatch.put(batchNo, describeSaleRow(row, scan));
                    }
                    String id = valueAt(row, scan.idIndex);
                    if (!id.isEmpty()) {
                        scan.voucherIds.add(id);
                    }
                    scan.rows++;
                    if (!scan.amountUsable) {
                        continue;
                    }
                    String inventory = valueAt(row, scan.invNameIndex) + " "
                            + valueAt(row, scan.invCodeIndex);
                    LineQty saleQty = parseSaleRowQty(row, scan);
                    if (scan.headsPropIndex >= 0) {
                        BigDecimal propHeads = decimal(valueAt(row, scan.headsPropIndex));
                        if (propHeads != null) {
                            saleQty.heads = propHeads;
                        }
                    }
                    if (!keywords.isEmpty() && !matchesKeyword(inventory, keywords)) {
                        continue;
                    }
                    if (!warehouseKeywords.isEmpty()) {
                        String warehouse = valueAt(row, scan.warehouseIndex);
                        if (warehouse.isEmpty()) {
                            log.debug("销货列表仓库列为空，白条销售额回退逐单详情: 批号={}, 单号={}",
                                    batchNo, id);
                            scan.amountUsable = false;
                            continue;
                        }
                        if (!matchesKeyword(warehouse, warehouseKeywords)) {
                            scan.warehouseSkipped++;
                            continue;
                        }
                    }
                    BigDecimal amount = firstDecimalAt(row, scan.amountIndexes);
                    BigDecimal salePrice = firstDecimalAt(row, scan.priceIndexes);
                    LocalDate saleDay = parseDate(valueAt(row, scan.dateIndex));
                    if (matchTrade(whiteBarPurchases.get(batchNo), saleDay, saleQty.weight, salePrice)) {
                        scan.tradeSkipped++;
                        log.debug("剔除白条购销过账明细(列表): 批号={}, 日期={}, 数量={}, 单价={}, 金额={}",
                                batchNo, saleDay, saleQty.weight, salePrice, amount);
                        continue;
                    }
                    if (amount != null) {
                        scan.amountByBatch.put(batchNo,
                                add(scan.amountByBatch.get(batchNo), amount));
                    }
                    if (saleQty.heads != null) {
                        scan.headsByBatch.put(batchNo, add(scan.headsByBatch.get(batchNo), saleQty.heads));
                    }
                }

                int totalPages = intValue(data.get("TotalPageNum"), -1);
                if (totalPages > 0 && page + 1 >= totalPages) {
                    break;
                }
                if (totalPages > config.getMaxPages() && page + 1 == config.getMaxPages()) {
                    lastTruncated = true;
                    scan.complete = false;
                    log.warn("T+销货列表达到最大页数{}, 结果可能不完整: totalPages={}",
                            config.getMaxPages(), totalPages);
                    break;
                }
            }
        }
        return scan;
    }

    private static LineQty parseSaleRowQty(List<?> row, SaleScan scan) {
        Map<String, Object> pseudo = new HashMap<String, Object>();
        pseudo.put("Quantity", valueAt(row, scan.qtyIndex));
        pseudo.put("Quantity2", valueAt(row, scan.qty2Index));
        pseudo.put("BaseQuantity", valueAt(row, scan.baseIndex));
        Map<String, Object> unit = new HashMap<String, Object>();
        unit.put("Name", valueAt(row, scan.unitIndex));
        pseudo.put("Unit", unit);
        if (scan.unit2Index >= 0) {
            Map<String, Object> unit2 = new HashMap<String, Object>();
            unit2.put("Name", valueAt(row, scan.unit2Index));
            pseudo.put("Unit2", unit2);
        }
        return parsePurchaseQuantity(pseudo, null);
    }

    private static String valueAt(List<?> row, int index) {
        if (row == null || index < 0 || index >= row.size()) {
            return "";
        }
        return str(row.get(index));
    }

    private static BigDecimal firstDecimalAt(List<?> row, int[] indexes) {
        for (int index : indexes) {
            BigDecimal value = decimal(valueAt(row, index));
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private static String normalizeColumnName(Object column) {
        String text = str(column).toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder(text.length());
        for (char c : text.toCharArray()) {
            if (Character.isLetterOrDigit(c)) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static int columnEndingWith(List<?> columns, String suffix, String... excludes) {
        for (int i = 0; i < columns.size(); i++) {
            String name = normalizeColumnName(columns.get(i));
            if (!name.endsWith(suffix)) {
                continue;
            }
            boolean skip = false;
            for (String exclude : excludes) {
                if (name.contains(exclude)) {
                    skip = true;
                    break;
                }
            }
            if (!skip) {
                return i;
            }
        }
        return -1;
    }

    private static int[] columnEndingWithAll(List<?> columns, String... suffixes) {
        List<Integer> found = new ArrayList<Integer>();
        for (String suffix : suffixes) {
            int index = columnEndingWith(columns, suffix);
            if (index >= 0) {
                found.add(index);
            }
        }
        int[] result = new int[found.size()];
        for (int i = 0; i < found.size(); i++) {
            result[i] = found.get(i);
        }
        return result;
    }

    private static Map<String, List<TradePair>> copyTrades(Map<String, List<TradePair>> trades) {
        Map<String, List<TradePair>> copy = new HashMap<String, List<TradePair>>();
        for (Map.Entry<String, List<TradePair>> entry : trades.entrySet()) {
            copy.put(entry.getKey(), new ArrayList<TradePair>(entry.getValue()));
        }
        return copy;
    }

    /**
     * 产成品入库: 直接在列表行汇总重量(列表每条明细一行)，命中批号即累加，避免逐单详情。
     *
     * @return true=已处理(成功或部分)；false=列表缺列/失败，需回退逐单详情
     */
    private boolean scanProductRows(Map<String, BatchData> byBatch, Set<String> wanted,
                                    List<LocalDate[]> ranges) {
        ShenyaProperties.Batch config = properties.getBatch();
        activeSource = "产成品入库单";
        String path = config.getProductListPath();
        String root = "RDRecord";
        String prefix = "RDRecord.RDRecordDetails";
        List<String> selectFields = new ArrayList<String>(Arrays.asList(
                root + ".ID", root + ".VoucherDate",
                prefix + ".Batch", prefix + ".Quantity", prefix + ".Quantity2",
                prefix + ".BaseQuantity", prefix + ".Unit.Name", prefix + ".Unit2.Name"));
        Map<String, BigDecimal> weightByBatch = new HashMap<String, BigDecimal>();
        int pageSize = config.getPageSize();
        boolean columnsChecked = false;
        boolean partial = false;
        int idIdx = -1, batchIdx = -1, qtyIdx = -1, qty2Idx = -1, baseIdx = -1, unitIdx = -1, unit2Idx = -1;
        try {
            for (LocalDate[] range : ranges) {
                if (overBudget()) {
                    partial = true;
                    break;
                }
                List<Map<String, Object>> dateItems = new ArrayList<Map<String, Object>>();
                dateItems.add(dateItem(range[0]));
                dateItems.add(dateItem(range[1]));
                String previousSignature = null;
                for (int page = 0; page < config.getMaxPages(); page++) {
                    if (overBudget()) {
                        partial = true;
                        break;
                    }
                    Map<String, Object> body = new LinkedHashMap<String, Object>();
                    body.put("pageSize", pageSize);
                    body.put("pageIndex", page);
                    body.put("selectFields", selectFields);
                    Map<String, Object> paramDic = new LinkedHashMap<String, Object>();
                    paramDic.put(root + ".VoucherDate", dateItems);
                    body.put("paramDic", paramDic);

                    Map<String, Object> response;
                    try {
                        response = tplusClient.postJson(path, body);
                        activeListPages++;
                        assertSuccess(response, path);
                    } catch (RuntimeException e) {
                        if (page == 0 && pageSize > 100) {
                            pageSize = 100;
                            body.put("pageSize", pageSize);
                            response = tplusClient.postJson(path, body);
                            activeListPages++;
                            assertSuccess(response, path);
                        } else {
                            throw e;
                        }
                    }
                    Map<String, Object> data = asMap(response.get("data"));
                    List<?> rows = firstList(data.get("Rows"));
                    List<?> columns = firstList(data.get("Columns"));
                    if (rows.isEmpty()) {
                        break;
                    }
                    if (!columnsChecked) {
                        columnsChecked = true;
                        idIdx = columnIndex(columns, "id");
                        batchIdx = batchColumnIndex(columns);
                        qtyIdx = columnEndingWith(columns, "quantity", "base");
                        qty2Idx = columnEndingWith(columns, "quantity2");
                        baseIdx = columnEndingWith(columns, "basequantity");
                        unitIdx = columnEndingWith(columns, "unitname");
                        unit2Idx = columnEndingWith(columns, "unit2name");
                        if (idIdx < 0 || batchIdx < 0 || qtyIdx < 0 || unitIdx < 0) {
                            log.debug("产成品入库列表缺列，改用逐单详情: 列={}", columns);
                            return false;
                        }
                    }
                    String firstId = valueAt(firstList(rows.get(0)), idIdx);
                    String lastId = valueAt(firstList(rows.get(rows.size() - 1)), idIdx);
                    String signature = rows.size() + "|" + firstId + "|" + lastId;
                    if (page > 0 && signature.equals(previousSignature)) {
                        break;
                    }
                    previousSignature = signature;
                    for (Object rowObj : rows) {
                        List<?> row = firstList(rowObj);
                        String batchNo = normalizeBatch(valueAt(row, batchIdx));
                        if (!wanted.contains(batchNo)) {
                            continue;
                        }
                        BigDecimal weight = rowWeight(row, qtyIdx, qty2Idx, baseIdx, unitIdx, unit2Idx);
                        if (weight != null) {
                            weightByBatch.put(batchNo, add(weightByBatch.get(batchNo), weight));
                        }
                    }
                    int totalPages = intValue(data.get("TotalPageNum"), -1);
                    if (totalPages > 0 && page + 1 >= totalPages) {
                        break;
                    }
                    if (totalPages > config.getMaxPages() && page + 1 == config.getMaxPages()) {
                        lastTruncated = true;
                        partial = true;
                        break;
                    }
                }
            }
            for (Map.Entry<String, BigDecimal> entry : weightByBatch.entrySet()) {
                BatchData data = byBatch.get(entry.getKey());
                if (data != null) {
                    data.setFinishedWeight(add(data.getFinishedWeight(), entry.getValue()));
                }
            }
            if (partial) {
                markNote(byBatch, "产成品入库取数超出预算/翻页上限，分割后重量可能不完整");
            }
            return true;
        } catch (RuntimeException e) {
            log.debug("产成品入库列表直取失败，回退逐单详情: {}", brief(e));
            return false;
        }
    }

    /**
     * 调拨单: 直接在列表行汇总头数(列表每条明细一行)，避免逐单详情。
     * 头数优先取明细自定义项(transfer-heads-property-key)，否则按单位折。
     *
     * @return true=已处理(成功或部分)；false=列表缺列/失败，需回退逐单详情
     */
    private boolean scanTransferRows(Map<String, BatchData> byBatch, Set<String> wanted,
                                     List<LocalDate[]> ranges) {
        ShenyaProperties.Batch config = properties.getBatch();
        activeSource = "调拨单";
        String path = config.getTransferListPath();
        String root = config.getTransferRoot();
        String prefix = config.getTransferListDetailPrefix();
        List<String> selectFields = new ArrayList<String>(Arrays.asList(
                root + ".ID", root + ".VoucherDate",
                prefix + ".Batch", prefix + ".Quantity", prefix + ".Quantity2",
                prefix + ".BaseQuantity", prefix + ".Unit.Name", prefix + ".Unit2.Name"));
        String headsKey = config.getTransferHeadsPropertyKey();
        boolean useHeadsColumn = headsKey != null && !headsKey.trim().isEmpty();
        if (useHeadsColumn) {
            selectFields.add(prefix + "." + headsKey.trim());
        }
        Map<String, BigDecimal> headsByBatch = new HashMap<String, BigDecimal>();
        Map<String, Integer> matchedByBatch = new HashMap<String, Integer>();
        Map<String, String> sampleByBatch = new HashMap<String, String>();
        int pageSize = config.getPageSize();
        boolean columnsChecked = false;
        boolean reliable = true;
        int idIdx = -1, batchIdx = -1, qtyIdx = -1, qty2Idx = -1, baseIdx = -1, unitIdx = -1, unit2Idx = -1;
        int headsIdx = -1;
        try {
            for (LocalDate[] range : ranges) {
                if (overBudget()) {
                    reliable = false;
                    break;
                }
                List<Map<String, Object>> dateItems = new ArrayList<Map<String, Object>>();
                dateItems.add(dateItem(range[0]));
                dateItems.add(dateItem(range[1]));
                String previousSignature = null;
                for (int page = 0; page < config.getMaxPages(); page++) {
                    if (overBudget()) {
                        reliable = false;
                        break;
                    }
                    Map<String, Object> body = new LinkedHashMap<String, Object>();
                    body.put("pageSize", pageSize);
                    body.put("pageIndex", page);
                    body.put("selectFields", selectFields);
                    Map<String, Object> paramDic = new LinkedHashMap<String, Object>();
                    paramDic.put(root + ".VoucherDate", dateItems);
                    body.put("paramDic", paramDic);

                    Map<String, Object> response;
                    try {
                        response = tplusClient.postJson(path, body);
                        activeListPages++;
                        assertSuccess(response, path);
                    } catch (RuntimeException e) {
                        if (page == 0 && pageSize > 100) {
                            pageSize = 100;
                            body.put("pageSize", pageSize);
                            response = tplusClient.postJson(path, body);
                            activeListPages++;
                            assertSuccess(response, path);
                        } else {
                            throw e;
                        }
                    }
                    Map<String, Object> data = asMap(response.get("data"));
                    List<?> rows = firstList(data.get("Rows"));
                    List<?> columns = firstList(data.get("Columns"));
                    if (rows.isEmpty()) {
                        break;
                    }
                    if (!columnsChecked) {
                        columnsChecked = true;
                        idIdx = columnIndex(columns, "id");
                        batchIdx = batchColumnIndex(columns);
                        qtyIdx = columnEndingWith(columns, "quantity", "base");
                        qty2Idx = columnEndingWith(columns, "quantity2");
                        baseIdx = columnEndingWith(columns, "basequantity");
                        unitIdx = columnEndingWith(columns, "unitname");
                        unit2Idx = columnEndingWith(columns, "unit2name");
                        headsIdx = useHeadsColumn
                                ? columnEndingWith(columns, headsKey.trim().toLowerCase(Locale.ROOT)) : -1;
                        if (idIdx < 0 || batchIdx < 0 || qtyIdx < 0 || unitIdx < 0) {
                            log.debug("调拨单列表缺列，改用逐单详情: 列={}", columns);
                            return false;
                        }
                    }
                    String firstId = valueAt(firstList(rows.get(0)), idIdx);
                    String lastId = valueAt(firstList(rows.get(rows.size() - 1)), idIdx);
                    String signature = rows.size() + "|" + firstId + "|" + lastId;
                    if (page > 0 && signature.equals(previousSignature)) {
                        break;
                    }
                    previousSignature = signature;
                    for (Object rowObj : rows) {
                        List<?> row = firstList(rowObj);
                        String batchNo = normalizeBatch(valueAt(row, batchIdx));
                        if (!wanted.contains(batchNo)) {
                            continue;
                        }
                        Integer matched = matchedByBatch.get(batchNo);
                        matchedByBatch.put(batchNo, matched == null ? 1 : matched + 1);
                        if (!sampleByBatch.containsKey(batchNo)) {
                            sampleByBatch.put(batchNo, "单位=" + valueAt(row, unitIdx)
                                    + ",数量=" + valueAt(row, qtyIdx)
                                    + (headsIdx >= 0 ? ",头数列=" + valueAt(row, headsIdx) : ""));
                        }
                        BigDecimal heads = rowHeads(row, headsIdx, qtyIdx, qty2Idx, baseIdx, unitIdx, unit2Idx);
                        if (heads != null) {
                            headsByBatch.put(batchNo, add(headsByBatch.get(batchNo), heads));
                        }
                    }
                    int totalPages = intValue(data.get("TotalPageNum"), -1);
                    if (totalPages > 0 && page + 1 >= totalPages) {
                        break;
                    }
                    if (totalPages > config.getMaxPages() && page + 1 == config.getMaxPages()) {
                        lastTruncated = true;
                        reliable = false;
                        break;
                    }
                }
            }
            for (String key : byBatch.keySet()) {
                BatchData data = byBatch.get(key);
                if (data == null) {
                    continue;
                }
                BigDecimal heads = headsByBatch.get(key);
                if (heads != null) {
                    data.setTransferHeads(add(data.getTransferHeads(), heads));
                }
                Integer matched = matchedByBatch.get(key);
                data.setTransferMatchedRows(matched == null ? 0 : matched);
                if (data.getTransferUnitSample() == null) {
                    data.setTransferUnitSample(sampleByBatch.get(key));
                }
                data.setTransferReliable(reliable);
            }
            if (!reliable) {
                markNote(byBatch, "调拨单取数超出预算/翻页上限，调拨头数可能不完整");
            }
            return true;
        } catch (RuntimeException e) {
            log.debug("调拨单列表直取失败，回退逐单详情: {}", brief(e));
            return false;
        }
    }

    private static BigDecimal rowWeight(List<?> row, int qtyIdx, int qty2Idx, int baseIdx,
                                        int unitIdx, int unit2Idx) {
        BigDecimal q1 = decimal(valueAt(row, qtyIdx));
        BigDecimal q2 = decimal(valueAt(row, qty2Idx));
        BigDecimal base = decimal(valueAt(row, baseIdx));
        String unit = valueAt(row, unitIdx);
        if (isHeadUnit(unit)) {
            return firstDecimal(q2, base);
        }
        return firstDecimal(q1, base, q2);
    }

    private static BigDecimal rowHeads(List<?> row, int headsIdx, int qtyIdx, int qty2Idx,
                                       int baseIdx, int unitIdx, int unit2Idx) {
        if (headsIdx >= 0) {
            BigDecimal custom = decimal(valueAt(row, headsIdx));
            if (custom != null) {
                return custom;
            }
        }
        BigDecimal q1 = decimal(valueAt(row, qtyIdx));
        BigDecimal q2 = decimal(valueAt(row, qty2Idx));
        String unit = valueAt(row, unitIdx);
        String unit2 = valueAt(row, unit2Idx);
        if (isHeadUnit(unit)) {
            return q1;
        }
        if (isHeadUnit(unit2)) {
            return q2;
        }
        return null;
    }

    private static class SaleScan {
        boolean amountUsable;
        boolean complete = true;
        int rows = 0;
        int tradeSkipped = 0;
        int warehouseSkipped = 0;
        int idIndex = -1;
        int dateIndex = -1;
        int batchIndex = -1;
        int invNameIndex = -1;
        int invCodeIndex = -1;
        int qtyIndex = -1;
        int qty2Index = -1;
        int baseIndex = -1;
        int unitIndex = -1;
        int unit2Index = -1;
        int headsPropIndex = -1;
        int warehouseIndex = -1;
        int[] amountIndexes = new int[0];
        int[] priceIndexes = new int[0];
        final Set<String> voucherIds = new LinkedHashSet<String>();
        final Map<String, BigDecimal> amountByBatch = new HashMap<String, BigDecimal>();
        final Map<String, BigDecimal> headsByBatch = new HashMap<String, BigDecimal>();
        final Map<String, Integer> matchedByBatch = new HashMap<String, Integer>();
        final Map<String, String> sampleByBatch = new HashMap<String, String>();
    }

    private static String describeSaleRow(List<?> row, SaleScan scan) {
        String unit = valueAt(row, scan.unitIndex);
        String unit2 = scan.unit2Index >= 0 ? valueAt(row, scan.unit2Index) : "";
        String q2 = scan.qty2Index >= 0 ? valueAt(row, scan.qty2Index) : "";
        return "单位=" + unit + ",数量=" + valueAt(row, scan.qtyIndex)
                + ",单位2=" + unit2 + ",数量2=" + q2;
    }

    private static String describeDetailUnit(Map<String, Object> detail) {
        String unit = str(asMap(detail.get("Unit")).get("Name"));
        String unit2 = str(asMap(detail.get("Unit2")).get("Name"));
        return "单位=" + unit + ",数量=" + str(detail.get("Quantity"))
                + ",单位2=" + unit2 + ",数量2=" + str(detail.get("Quantity2"));
    }

    /**
     * 把明细里的动态自定义项(头数通常配在这里)拼成 "key=value" 样例。
     */
    private static String dynamicPropsSample(Map<String, Object> detail) {
        List<?> keys = firstList(detail.get("DynamicPropertyKeys"), detail.get("dynamicPropertyKeys"));
        List<?> values = firstList(detail.get("DynamicPropertyValues"), detail.get("dynamicPropertyValues"));
        if (keys.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < keys.size(); i++) {
            String key = str(keys.get(i));
            if (key.isEmpty()) {
                continue;
            }
            String value = i < values.size() ? str(values.get(i)) : "";
            if (value.isEmpty() || "null".equalsIgnoreCase(value)) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(",");
            }
            sb.append(key).append("=").append(value);
        }
        return sb.toString();
    }

    /**
     * 折不出销货头数时，最多拉3张命中单据的详情，把真实动态自定义项打出来，
     * 便于确定"头数"对应哪个键，而不是靠猜。
     */
    private String sampleSaleDynamicProps(List<String> voucherIds, String batchNo) {
        ShenyaProperties.Batch config = properties.getBatch();
        String key = normalizeBatch(batchNo);
        StringBuilder sb = new StringBuilder();
        int sampled = 0;
        for (String id : voucherIds) {
            if (sampled >= 3 || overBudget()) {
                break;
            }
            activeDetailFetches++;
            Map<String, Object> dto = getVoucherDto(config.getSaleDtoPath(), id);
            if (dto == null) {
                continue;
            }
            List<?> details = firstList(dto.get("SaleDeliveryDetails"), dto.get("Details"));
            String headerProps = dynamicPropsSample(dto);
            boolean headerAdded = false;
            for (Object item : details) {
                Map<String, Object> detail = asMap(item);
                if (!key.equals(normalizeBatch(str(detail.get("Batch"))))) {
                    continue;
                }
                String props = dynamicPropsSample(detail);
                if (props.isEmpty() && headerProps.isEmpty()) {
                    continue;
                }
                if (sb.length() > 0) {
                    sb.append(" | ");
                }
                sb.append("明细[").append(props.isEmpty() ? "无自定义项" : props).append("]");
                if (!headerAdded && !headerProps.isEmpty()) {
                    sb.append(" 表头[").append(headerProps).append("]");
                    headerAdded = true;
                }
                sampled++;
                break;
            }
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // T+接口调用
    // ------------------------------------------------------------------

    private static Map<String, Object> dateItem(LocalDate day) {
        Map<String, Object> item = new HashMap<String, Object>();
        item.put("text", day.toString());
        item.put("value", day.toString());
        return item;
    }

    /**
     * 列表查询单据ID(只按单据日期，诊断用)
     */
    public List<String> findVoucherIds(String path, String root, LocalDate from, LocalDate to) {
        return findVoucherIds(path, root, null, null, from, to);
    }

    /**
     * 列表查询单据ID，带出明细批号预过滤
     * <p>
     * selectFields 里加明细批号等字段后，列表接口每条明细返回一行，
     * 只有批号命中 wantedBatches 的单据才拉详情，避免按日期窗口误查。
     * 若该版本T+不接受明细字段，自动退回只按日期查询(后续由详情逐条按批号匹配)。
     * </p>
     *
     * @param detailPrefix 明细字段前缀，如 PurchaseArrival.Details；null=不预过滤
     * @param wantedBatches 目标批号集合，null/空=不预过滤
     */
    public List<String> findVoucherIds(String path, String root, String detailPrefix,
                                       Set<String> wantedBatches, LocalDate from, LocalDate to) {
        if (detailPrefix == null || detailPrefix.isEmpty()
                || wantedBatches == null || wantedBatches.isEmpty()) {
            return queryVoucherIds(path, root, null, null, from, to);
        }
        try {
            return queryVoucherIds(path, root, detailPrefix, wantedBatches, from, to);
        } catch (RuntimeException e) {
            log.warn("T+列表按明细批号查询失败({}), 退回只按日期查询: {}",
                    detailPrefix, brief(e));
            return queryVoucherIds(path, root, null, null, from, to);
        }
    }

    private List<String> queryVoucherIds(String path, String root, String detailPrefix,
                                         Set<String> wantedBatches,
                                         LocalDate from, LocalDate to) {
        return queryPageRange(path, root, detailPrefix, wantedBatches, from, to);
    }

    private List<String> queryPageRange(String path, String root, String detailPrefix,
                                        Set<String> wantedBatches,
                                        LocalDate from, LocalDate to) {
        int pageSize = properties.getBatch().getPageSize();
        try {
            return queryPageRange(path, root, detailPrefix, wantedBatches, from, to, pageSize);
        } catch (RuntimeException e) {
            if (pageSize > 100) {
                // T+对页大小可能有限制，失败时回退到100重查一次，保证取数不中断
                log.warn("T+列表查询失败(pageSize={}), 回退 pageSize=100 重试: path={}, error={}",
                        pageSize, path, brief(e));
                return queryPageRange(path, root, detailPrefix, wantedBatches, from, to, 100);
            }
            throw e;
        }
    }

    private List<String> queryPageRange(String path, String root, String detailPrefix,
                                        Set<String> wantedBatches,
                                        LocalDate from, LocalDate to, int pageSize) {
        ShenyaProperties.Batch config = properties.getBatch();
        List<String> ids = new ArrayList<String>();
        Set<String> seen = new LinkedHashSet<String>();
        // T+ 查询项按文档只传"起始、结束"两项，逐日展开会在跨月/长区间时静默返回空
        List<Map<String, Object>> dateItems = new ArrayList<Map<String, Object>>();
        dateItems.add(dateItem(from));
        dateItems.add(dateItem(to));

        List<String> selectFields = new ArrayList<String>(Arrays.asList(
                root + ".ID", root + ".VoucherDate", root + ".Code"));
        boolean withBatch = detailPrefix != null;
        if (withBatch) {
            selectFields.add(detailPrefix + ".Batch");
        }

        String previousSignature = null;
        int calls = 0;
        for (int page = 0; page < config.getMaxPages(); page++) {
            if (overBudget()) {
                log.warn("T+列表查询超出时间预算{}s，停止翻页: path={}, 已完成页数={}",
                        config.getLookupTimeBudgetSeconds(), path, calls);
                break;
            }
            Map<String, Object> body = new LinkedHashMap<String, Object>();
            body.put("pageSize", pageSize);
            body.put("pageIndex", page);
            body.put("selectFields", selectFields);
            Map<String, Object> paramDic = new LinkedHashMap<String, Object>();
            paramDic.put(root + ".VoucherDate", dateItems);
            body.put("paramDic", paramDic);

            Map<String, Object> response = tplusClient.postJson(path, body);
            calls++;
            activeListPages++;
            assertSuccess(response, path);
            Map<String, Object> data = asMap(response.get("data"));
            List<?> rows = firstList(data.get("Rows"));
            List<?> columns = firstList(data.get("Columns"));
            int idIndex = columnIndex(columns, "id");
            int batchIndex = withBatch ? batchColumnIndex(columns) : -1;

            // 有的版本会忽略pageIndex重复返回同一页，用"首尾ID+行数"识别后立即停止，避免空转
            String firstId = "";
            String lastId = "";
            if (idIndex >= 0 && !rows.isEmpty()) {
                List<?> firstRow = firstList(rows.get(0));
                if (idIndex < firstRow.size()) {
                    firstId = str(firstRow.get(idIndex));
                }
                List<?> lastRow = firstList(rows.get(rows.size() - 1));
                if (idIndex < lastRow.size()) {
                    lastId = str(lastRow.get(idIndex));
                }
            }
            String signature = rows.size() + "|" + firstId + "|" + lastId;
            if (page > 0 && signature.equals(previousSignature)) {
                log.warn("T+列表翻页返回重复内容，停止翻页: path={}, page={}", path, page);
                break;
            }
            previousSignature = signature;

            for (Object rowObj : rows) {
                List<?> row = firstList(rowObj);
                if (idIndex < 0 || idIndex >= row.size()) {
                    continue;
                }
                String id = str(row.get(idIndex));
                if (id.isEmpty()) {
                    continue;
                }
                if (withBatch && batchIndex >= 0 && batchIndex < row.size()) {
                    // T+列名是 details_batch / rdrecorddetails_batch 这种下划线形式，必须精确匹配批号
                    String batchNo = normalizeBatch(str(row.get(batchIndex)));
                    if (!wantedBatches.contains(batchNo)) {
                        continue;
                    }
                }
                if (seen.add(id)) {
                    ids.add(id);
                }
            }

            int totalPages = intValue(data.get("TotalPageNum"), -1);
            if (rows.isEmpty()) {
                break;
            }
            if (totalPages > 0 && page + 1 >= totalPages) {
                break;
            }
            if (totalPages > config.getMaxPages() && page + 1 == config.getMaxPages()) {
                lastTruncated = true;
                log.warn("T+列表查询达到最大页数{}, 结果可能不完整: path={}, totalPages={}",
                        config.getMaxPages(), path, totalPages);
                break;
            }
        }
        if (calls >= config.getMaxPages()) {
            lastTruncated = true;
        }
        log.debug("T+列表查询: path={}, 页数={}, 单据数={}", path, calls, ids.size());
        return ids;
    }

    /**
     * 限制逐单拉详情的数量，防止批号预过滤失效时把T+刷爆
     */
    private List<String> limitDetailFetches(List<String> ids, String source) {
        int max = properties.getBatch().getMaxDetailFetches();
        if (max > 0 && ids.size() > max) {
            log.warn("T+{}匹配到{}张单据, 超过详情拉取上限{}, 只处理前{}张; 建议缩小取数窗口",
                    source, ids.size(), max, max);
            return new ArrayList<String>(ids.subList(0, max));
        }
        return ids;
    }

    /**
     * 查询单据详情
     */
    public Map<String, Object> getVoucherDto(String path, String voucherId) {
        Map<String, Object> param = new LinkedHashMap<String, Object>();
        param.put("voucherID", voucherId);
        Map<String, Object> body = new LinkedHashMap<String, Object>();
        body.put("param", param);
        Map<String, Object> response = tplusClient.postJson(path, body);
        assertSuccess(response, path);
        return asMap(response.get("data"));
    }

    public void assertSuccess(Map<String, Object> response, String path) {
        String code = str(response.get("code"));
        if (!"0".equals(code)) {
            throw new RuntimeException("T+接口返回失败(" + path + "): code=" + code
                    + ", message=" + str(response.get("message")));
        }
    }

    // ------------------------------------------------------------------
    // 工具方法
    // ------------------------------------------------------------------

    private BigDecimal parseWeight(Map<String, Object> detail) {
        BigDecimal q1 = decimal(detail.get("Quantity"));
        BigDecimal q2 = decimal(detail.get("Quantity2"));
        BigDecimal base = decimal(detail.get("BaseQuantity"));
        String unit = str(asMap(detail.get("Unit")).get("Name"));
        if (isHeadUnit(unit)) {
            return firstDecimal(q2, base);
        }
        return firstDecimal(q1, base, q2);
    }

    private static boolean matchesKeyword(String text, Set<String> keywords) {
        String lower = text == null ? "" : text.toLowerCase(Locale.ROOT);
        for (String keyword : keywords) {
            if (lower.contains(keyword.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private static String inventoryText(Map<String, Object> detail) {
        Map<String, Object> inventory = asMap(detail.get("Inventory"));
        return str(inventory.get("Name")) + " " + str(inventory.get("Code"));
    }

    private static Set<String> splitKeywords(String raw) {
        Set<String> keywords = new LinkedHashSet<String>();
        if (isEmpty(raw)) {
            return keywords;
        }
        for (String keyword : raw.split("[,，;；]")) {
            if (!keyword.trim().isEmpty()) {
                keywords.add(keyword.trim());
            }
        }
        return keywords;
    }

    @SuppressWarnings("unchecked")
    private static String dynamicValue(Map<String, Object> map, String key) {
        if (isEmpty(key) || map == null) {
            return null;
        }
        Object keysObj = map.get("DynamicPropertyKeys");
        Object valuesObj = map.get("DynamicPropertyValues");
        if (!(keysObj instanceof List) || !(valuesObj instanceof List)) {
            return null;
        }
        List<Object> keys = (List<Object>) keysObj;
        List<Object> values = (List<Object>) valuesObj;
        for (int i = 0; i < keys.size() && i < values.size(); i++) {
            if (key.equalsIgnoreCase(str(keys.get(i)))) {
                return str(values.get(i));
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> asMap(Object value) {
        if (value instanceof Map) {
            return (Map<String, Object>) value;
        }
        return new LinkedHashMap<String, Object>();
    }

    @SuppressWarnings("unchecked")
    private static List<?> firstList(Object... values) {
        for (Object value : values) {
            if (value instanceof List) {
                return (List<?>) value;
            }
        }
        return new ArrayList<Object>();
    }

    private static int columnIndex(List<?> columns, String name) {
        for (int i = 0; i < columns.size(); i++) {
            String column = str(columns.get(i));
            if (column.equalsIgnoreCase(name)
                    || column.toLowerCase(Locale.ROOT).endsWith("." + name.toLowerCase(Locale.ROOT))) {
                return i;
            }
        }
        return -1;
    }

    private static int batchColumnIndex(List<?> columns) {
        for (int i = 0; i < columns.size(); i++) {
            String column = str(columns.get(i)).toLowerCase(Locale.ROOT);
            // 实测T+返回 details_batch / rdrecorddetails_batch / saledeliverydetails_batch
            if (column.equals("batch") || column.endsWith("batch")) {
                return i;
            }
        }
        return -1;
    }

    private static int intValue(Object value, int defaultValue) {
        try {
            return value == null ? defaultValue : Integer.parseInt(String.valueOf(value));
        } catch (Exception e) {
            return defaultValue;
        }
    }

    public static String str(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    public static BigDecimal decimal(Object value) {
        if (value == null) {
            return null;
        }
        try {
            String text = String.valueOf(value).trim().replace(",", "");
            return text.isEmpty() ? null : new BigDecimal(text);
        } catch (Exception e) {
            return null;
        }
    }

    private static BigDecimal firstDecimal(Object... values) {
        for (Object value : values) {
            BigDecimal decimal = decimal(value);
            if (decimal != null) {
                return decimal;
            }
        }
        return null;
    }

    private static BigDecimal add(BigDecimal current, BigDecimal value) {
        if (value == null) {
            return current;
        }
        return current == null ? value : current.add(value);
    }

    private static LocalDate parseDate(String text) {
        try {
            return isEmpty(text) ? null : LocalDate.parse(first10(text));
        } catch (Exception e) {
            return null;
        }
    }

    private static String first10(String text) {
        if (text == null) {
            return null;
        }
        String value = text.trim();
        return value.length() >= 10 ? value.substring(0, 10) : value;
    }

    private static boolean isHeadUnit(String unit) {
        return unit != null && (unit.contains("头") || unit.contains("只"));
    }

    private static boolean isKgUnit(String unit) {
        if (unit == null) {
            return false;
        }
        String lower = unit.toLowerCase(Locale.ROOT);
        return lower.contains("kg") || unit.contains("公斤") || unit.contains("千克");
    }

    private static String normalizeBatch(String batch) {
        return batch == null ? "" : batch.trim();
    }

    private static boolean isEmpty(String value) {
        return value == null || value.trim().isEmpty();
    }

    private static String brief(Exception e) {
        String message = e.getMessage();
        if (message == null) {
            return e.getClass().getSimpleName();
        }
        return message.length() > 200 ? message.substring(0, 200) : message;
    }

    private static void markNote(Map<String, BatchData> byBatch, String note) {
        for (BatchData data : byBatch.values()) {
            data.getNotes().add(note);
        }
    }

    /**
     * 尝试在采购记录中匹配一笔过账销售；匹配成功即消费该采购行(一进一出只剔一次)
     */
    private static boolean matchTrade(List<TradePair> trades, LocalDate saleDay,
                                      BigDecimal qty, BigDecimal price) {
        if (trades == null || trades.isEmpty() || saleDay == null || qty == null || price == null) {
            return false;
        }
        java.util.Iterator<TradePair> it = trades.iterator();
        while (it.hasNext()) {
            TradePair trade = it.next();
            if (saleDay.equals(trade.day)
                    && qty.compareTo(trade.qty) == 0
                    && price.compareTo(trade.price) == 0) {
                it.remove();
                return true;
            }
        }
        return false;
    }

    private static class TradePair {
        final LocalDate day;
        final BigDecimal qty;
        final BigDecimal price;

        TradePair(LocalDate day, BigDecimal qty, BigDecimal price) {
            this.day = day;
            this.qty = qty;
            this.price = price;
        }
    }

    private static class LineQty {
        BigDecimal heads;
        BigDecimal weight;
    }
}
