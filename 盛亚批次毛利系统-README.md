# 盛亚批次毛利 → T+ 自定义单据系统 使用说明

> 本系统是新增模块（代码包 `com.tplus.integration.shenya` / 接口前缀 `/shenya`），与原「T+调拨单数据同步对接程序」共用同一个服务、同一个 T+ 应用和同一个 H2 数据库。
> **原调拨单流程不变**，调拨单说明见根目录 [README.md](README.md)。

---

## 一、完整工作流程（从称重到 T+ 批次单）

### 总览

```
Weight20 称重库（Access Database.mdb）
  │  每次过磅产生一条记录：毛重、皮重、净重、批号(备用1)、车号、时间
  ▼  每天 09:55 采集器只读读快照，增量上传（HMAC 签名）
云端 H2 表 shenya_weigh_record（按 recordId 幂等 upsert，空字段不覆盖）
  ▼  定时任务每天 10:00 检查：进货头数 = 销货头数 + 调拨头数 即判定批次完成
  ▼  仅对「已完成」的批号按批号一次性汇总（不限日期窗口）
  ▼  按批号汇总全部称重记录：毛重、皮重、生猪重量(净重)、最早/最晚过磅日、众数车牌
批次汇总结果 BatchData（每个批号一份）
  ▼  调 T+ 四个接口按批号补数
进货单 → 供应商 / 进货头数 / 购进重量 / 购进单价 / 始发地 / 公里数 / 车牌 / 进货日期
产成品入库单 → 分割后总重量
销货单（存货名含"白条"、仓库含"屠宰车间"）→ 白条销售额 + 销货头数
调拨单 → 调拨头数（用于批次完成判断）
  ▼  合并人工补录（shenya_batch_manual，手录值优先）
  ▼  按公式计算 35 列
  ▼  生成 T+ 自定义单据 TOPVchPCC（每个批号一张，明细一行 35 字段）
VoucherAPIService/Save → 成功 code=0，返回 T+ 单据编号
  ▼  写推送日志 shenya_batch_push_log；预览页显示推送状态
```

### 第 1 步：称重过程数据产生

- 数据源：称重电脑 Weight20 的 `Database.mdb`，每过磅一次一条记录。
- 批号存在称重信息的「备用1」字段；同一车猪先毛重、后皮重两次过磅，**recordId 不变**。
- 采集器始终**只读**，不改、不锁称重库。

### 第 2 步：采集器上传到云端

- 采集器部署在称重电脑（独立 Java 8 程序，`shenya-collector`，配置 `config/collector.properties`）。
- 默认 `sync.mode=daily`：启动时立即同步一次，之后每天 `09:55` 增量推送；首次运行回补最近 1 天（`initial.backfill.days=1`）。
- 增量口径：只推「上次成功同步之后新增/修改」的记录，不回看历史；晚到的皮重、事后修改会被再次推送。
- 上传带签名头：`X-Sy-Client / X-Sy-Timestamp / X-Sy-Nonce / X-Sy-Sign`，密钥与云端 `shenya.weighbridge.upload-secret` 一致。
- 云端入库规则（`WeighbridgeIngestService`）：
  - 按 `recordId` 幂等 upsert：新的插入，已有的更新；
  - **空字段不覆盖已有值**，所以毛重先到、皮重后到也能正确合并；
  - `recordId` 为空时，用「批号+车号+重量+时间」哈希生成 ID；全空记录跳过。
- 上传后可以用 `/shenya/report/records` 核对数据是否到齐、批号是否都填了（详见下一节）。

### 第 3 步：定时任务判定批次完成并按批号汇总

一个批次常常跨几天甚至几个月才完成，按「当天 10 点窗口」切分会导致同一批号被拆成多张单据。
因此改为**按批号一次性汇总**，并新增「批次完成」判定，只有完成的批次才进入生成流程。

**批次完成条件**（`BatchVoucherService.applyCompletion`）：

```
批次进货单头数 = 销货单头数 + 调拨单头数
```

- 进货头数：进货单里猪的购进头数（排除白条等分割品采购行）；
- 销货头数：销货单按单位（kg/头）解析出的头数，只统计头数单位的明细行；
- 调拨头数：调拨单明细中带「批号(Batch)」且命中本批号的头数；
- 三个数都从 T+ 明细批号匹配得到；若销货或调拨取数不完整（触达翻页/详情上限、超时、报错，或明细缺少批号字段），
  批次会**保守地判为未完成**，避免误判提前生成。进货头数为 0 时也不判完成。

定时任务（`BatchScheduler`，每天 10:00，`shenya.batch.enabled: true` 生效）：

1. 取回看天数内（`completion-lookback-days`，默认 365）有称重记录的批号，按最近称重倒序；
2. 排除已成功推送过的批号；单次最多检查 `completion-max-batches`（默认 20）个批号；
   待检批号超过上限时按上次位置轮转，下一轮从上次检查之后继续，不会总查同一批（游标在内存中，重启后从头开始）；
3. 一次性对候选批号取 T+ 数（合并检索窗口，减少调用量），逐批判定完成；
4. **仅对完成批次**按批号汇总（`BatchAggregationService.aggregateBatch`，取该批号全部称重记录，跨月也只生成一张）；
5. `auto-push=false`（默认）时只在日志打印「已完成/未完成 + 差异头数」，**不写 T+**；
   改为 `auto-push=true` 才会自动推送完成的批次。

- **按批号汇总**：取该批号**全部**称重记录（可用 `from/to` 限制称重日期），不按 10 点窗口切分。
- **按日期窗口**（`window-start-hour`，默认 10）的旧逻辑仍保留，供 `/shenya/batch/preview?date=` 按日查看。
- 汇总字段：
  - 车+猪总重量 `mz` = 该批号毛重之和
  - 车辆重量 `pz` = 皮重之和
  - 生猪重量 `jz1` = 净重之和
  - 订单日期 `ddrq` = 最早过磅日期（匹配到进货单后改用进货单日期）
  - 车牌号 `cph` = 出现次数最多的非空车牌

### 第 4 步：从 T+ 补数（按明细批号匹配）

`BatchTplusEnrichmentService` 依次查四类单据，明细里的「批号(Batch)」与称重批号完全一致才参与合并：

| T+ 单据 | 查询接口 | 取什么字段 | 检索窗口 | 匹配方式 |
|---|---|---|---|---|
| 进货单 | PurchaseArrivalOpenApi FindVoucherList / GetVoucherDTO | 供应商、进货头数、购进重量、购进单价、始发地、公里数、车牌、单据日期 | 由批号推断（见下） | 明细 Batch = 批号 |
| 产成品入库单 | ProductReceiveOpenApi | 分割后总重量 | 由批号推断（见下） | 明细 Batch = 批号 |
| 销货单 | SaleDeliveryOpenApi | 白条销售额、销货头数 | 由批号推断（见下） | 明细 Batch = 批号，且存货名称/编码含「白条」关键字、仓库含指定关键字（头数按全部头数单位行统计） |
| 调拨单 | TransVoucherOpenApi FindVoucherList / GetVoucherDTO | 调拨头数（仅用于完成判定） | 由批号推断（见下） | 明细 Batch = 批号 |

细节规则：

- **按批号驱动检索，不再用「称重当天」当查询窗口**（一个批次从进货到销售往往跨多天）：
  - 批号以 6 位年月开头（如 `202604-杨`）→ 取该月 1 日往前 N 天，到该月月末往后 M 天；
  - 批号不含年月 → 以称重日期为锚点前后扩展同样天数；
  - **四类单据分别设窗口**（销货量极大，长窗口会把 T+ 刷爆）：
    - 进货单：前 `purchase-lookup-days-before`（默认 31）~ 后 `purchase-lookup-days-after`（默认 7）
    - 产成品入库：前 `product-lookup-days-before`（默认 7）~ 后 `product-lookup-days-after`（默认 31）
    - 销货单：前 `sale-lookup-days-before`（默认 3）~ 后 `sale-lookup-days-after`（默认 14）
    - 调拨单：前 `transfer-lookup-days-before`（默认 0）~ 后 `transfer-lookup-days-after`（默认 31）
  - **按窗口分组查询，绝不跨批次取并集**：每个批号先算出自己的窗口，重叠（或仅隔1天）的窗口合并，不同月份的批次分成多个窗口分别查询。例如同一天同时有 `202604-杨` 和按称重日锚定的 `222`，会查「4月窗口 + 12月窗口」两段，而不是 3~12 月一大段。
- **列表接口直接带出明细批号**：`selectFields` 增加 `xxx.Details.Batch`，只有批号命中的单据才去拉详情，避免整段日期都逐单取详情。若 T+ 版本不接受明细字段，会自动退回只按日期查询，再由详情逐条按批号匹配，**结果不会取错，只是慢一些**。
- **日期条件只传「起始、结束」两项**：T+ 列表的 `VoucherDate` 查询项只接受两项（多传/逐日展开/单项都会报错或静默返回空）。窗口不会查询未来日期。实测 T+ 会忽略明细批号 paramDic，所以批号过滤在翻页后本地按 `details_batch` 列完成。
- **手工覆盖**：预览/报文/推送/补录地址仍可加 `&from=2026-04-01&to=2026-04-30`，覆盖推断窗口的对应一侧（补历史批次或测试老批号时用）。
- **头数/重量识别**（进货单明细）：
  - 单位 = `头/只`：Quantity 当头数，Quantity2（或 BaseQuantity）当重量；
  - 单位 = `kg/公斤/千克`：Quantity 当重量，若第二单位是头，Quantity2 当头数；
  - 配了 `heads-property-key`（明细自定义项"头数"）时优先用自定义项。
- **销货/调拨头数**：这两个单据通常只按公斤记（单位=kg、第二单位为空），拆不出头数。头数在明细「私有数值自定义项1」`priuserdefdecm1` 里，已配 `sale-heads-property-key` / `transfer-heads-property-key`（默认即该键）。销货优先在列表直接取该列头数，列表不接受该列时回退逐单详情读动态项；调拨直接在明细详情里读。未配键且折不出时，`completionMessage` 会打出真实动态项 `键=值` 供确认。
- **只统计生猪购进**：同一批号下可能存在「白条肉」等分割品采购单（单位 kg，会把购进重量重复算大、供应商/日期也被覆盖）。明细存货名/编码含 `purchase-exclude-inventory-keywords`（默认「白条」）的行会被排除；多个关键字用逗号分隔。
- **购进单价**：依次取 `OrigDiscountPrice → Price → OrigTaxPrice` 的第一个非空值。
- **白条销售额**：依次取 `OrigTaxAmount → Amount → OrigDiscountAmount`，只累加存货名/编码含「白条」、且仓库名含 `white-bar-include-warehouses`（默认「屠宰车间」）的明细；门店/零售仓（如盛新库房）的零售单不计入。该配置留空则不限制仓库。若该行与进货单里同批号、同日期、同数量、同单价的白条采购行配对（原价买进再卖出属购销过账），同样不累加。列表接口未返回仓库列或仓库值为空时，自动回退逐单详情按仓库过滤。
- **始发地/公里数/车牌**：来自进货单表头自定义项，需要在配置里填 `origin/mileage/plate-property-key`；未配 key 时这三项取不到，走补录。可用 `/shenya/batch/probe?what=toplist` 确认 T+ 注册的自定义单据编码（当前为 `TOPVchPCC`/`PCMLDTO`）。车牌取值优先级：**补录页手填 > T+ 进货单 > 称重数据**。一张进货单可能录多个批次、表头车牌为多个（如“渝DX2162、渝AR5Z69”）：称重车牌能匹配到表头中的某一个，就只取匹配到的那个；匹配不上或表头只有一个时以进货单为准；T+ 为空才用称重众数车牌。
- **单据日期**：匹配到进货单后，订单日期 `ddrq` 取进货单的单据日期。
- 四个接口**任一失败不影响预览**，只在对应批次行里加一条提示（如"进货单取数失败: 无法获取Token"）；销货/调拨失败会把该批次的头数可靠标记置为 false，从而判为未完成，不会误推。

### 第 5 步：人工补录

打开 `/shenya/batch/manual?token=sy-check-8090`，按批号补录，存在 H2 表 `shenya_batch_manual`（**按批号唯一，不分日期**）。

| 类型 | 字段 |
|---|---|
| 必须补录（7 项） | 运输费 ysf、掉秤奖 dcj、介绍费 jsf、其他开支 qtkz、死/急宰 sjz、支付方式 zffs、开票日期 kprq |
| 取不到时可手录（9 项） | 供应商 gys、车牌 cph、始发地 sfd、公里数 gls、进货头数 jhts、购进重量 gjzl、购进单价 gjdj、分割后重量 zzlfgh、白条销售额 btxsje |

- 手录值**优先于**自动取数值；没填则用自动值。
- 费用类没填按 0 参与计算；支付方式/开票日期没填只给警告，不影响保存。
- 补录后重新打开预览，计算值会立即按新数据刷新。

### 第 6 步：计算 35 列

`BatchFormulaCalculator` 按固定公式算出全部指标，公式和精度见「五、计算公式」。有缺口时行内给出警告：头数为空、未匹配到进货重量/单价、未匹配到分割后重量、未匹配到白条销售额、支付方式未补录、开票日期未补录。

### 第 7 步：生成并推送 T+ 自定义单据

`BatchVoucherService` 每个批号生成**一张** TOPVchPCC 批次单，明细只有一行（35 个字段）：

```json
{
  "dto": {
    "DtoClassName": "PCMLDTO",
    "VoucherDate": "2026-12-02",
    "deserializationway": "ajaxpro",
    "IsWeakType": true,
    "Status": 1,
    "ExternalCode": "SYPC-333-20261202",
    "PCMLZDYMX1DTOs": [ { "ddrq": "2026-12-02", "gys": "…", "ph": "333", "...": "35 个字段" } ]
  },
  "apiParam": { "voucherTypeCode": "TOPVchPCC", "dataSource": "openapi" }
}
```

- 表头单据日期 = 生成日期（`date` 参数，默认当天）；外部单号 = `SYPC-批号-yyyyMMdd`。
- 数字不带多余小数位（`2810.0000` 会输出成 `2810`），空值不传。
- 推送前置检查：**进货头数、购进重量、购进单价都必须大于 0**，否则该批次跳过并提示。
- 同一批号在同一生成日期已有成功日志时默认跳过；要重推加 `force=true`。
- 成功判断：T+ 返回 `code=0`，单据编号取 `data.Code`。
- 每次推送把请求报文和 T+ 响应完整写入 `shenya_batch_push_log`。

### 第 8 步：查看状态与重推

- `/shenya/batch/preview`：每行的推送状态（未推送 / SUCCESS / FAILED）和单据编号来自推送日志。
- `/shenya/batch/logs`：逐条看请求/响应，定位 T+ 报错原因。
- 修正后重推：`/shenya/batch/push?token=sy-check-8090&confirm=yes&batch=333&force=true`。

### 定时任务与批次完成判定（已取消独立的完工工具）

> v1.12.0 起不再提供独立的「批次完工工具」，回归服务端定时任务：定时扫描未推送批号 → 判定完成 →（可选）推送。

- **触发**：每天 10:00（`shenya.batch.cron`），需 `shenya.batch.enabled: true`；
- **候选**：回看天数内有称重、且未成功推送的批号，按最近称重倒序，单次最多 `completion-max-batches` 个；
- **完成判定**：`进货头数 = 销货头数 + 调拨头数`（见第 3 步），任一取数不完整则保守判未完成；
- **推送**：`auto-push=false`（默认）时只写日志、不写 T+；改为 `true` 才对完成批次调用 Save。

日志示例（每次取数只打一张对齐汇总表，逐接口明细默认不打印）：

```
┌ 单批次取数汇总 20261001-000
│ 批号            进货头  销货头  调拨头       白条额     分割后重  状态
├───────────────────────────────────────────────────────────────────────────
│ 20261001-000        66      61       5    101613.41      57.30  已完成
└───────────────────────────────────────────────────────────────────────────
```

未完成批次会在该行下方缩进一行给出原因，例如：
```
│ 20261001-000        66       0       0            -          -  未完成
│   └ 销货窗口内未命中该批号明细；调拨窗口内未命中该批号明细
```
> 各接口的逐行取数明细（窗口、单据数、过账剔除等）降为 `debug`；需要排查时把 `logging.level.com.tplus.integration` 临时改为 `debug`。

手工核对与补录仍可用网页入口：`/shenya/batch/preview?batch=批号`（按批号汇总）或 `/shenya/batch/preview?date=yyyy-MM-dd`（按日窗口），`format=json` 返回含 `completed` / `completionMessage` 字段。

### 定时 vs 手动触发对照

| 触发方式 | 时间/入口 | 做什么 | 是否写 T+ |
|---|---|---|---|
| 采集器上传 | 每天 09:55（可配） | 称重记录写入 `shenya_weigh_record` | 否 |
| 定时任务 | 每天 10:00（`enabled: true`） | 判定批次完成 → 按批号汇总 + T+ 补数 + 计算 | 仅当 `auto-push=true` |
| 网页预览 | 任意时间 | 按批号汇总 + T+ 补数 + 计算，显示完成判定 | 否 |
| 网页手动推送 | 预览确认后 | 生成 + 调用 T+ Save | 是 |

> 一个批号跨多天时，请用 `?batch=批号` 按批号查看/生成，不要用按日期窗口（`?date=`）以免拆成多张单据。


---

## 二、称重数据核对接口（生成批次前必查）

> 这几个接口按**自然日 00:00~24:00（按称重时间归集）**查，和批次生成的 10 点窗口不一样：
> 批次日期 12-02 的统计窗口 = 12-01 10:00 ~ 12-02 10:00，所以核对时要把 **12-01 和 12-02 两天**的明细都看一遍。
> 它们只读云端已入库的称重记录，不触发批次计算，也不会写 T+。

### 1. 逐条明细（最常用）

```
http://123.207.55.49:8090/shenya/report/records?date=2026-11-30&token=sy-check-8090
```

- 浏览器打开是中文表格，表头有：记录数、批号数、缺批号数、净重合计
- **黄色行 = 未填批号**，这些记录进不了批次汇总，需要去 Weight20 补批号后等采集器重推
- 列：批号、车号、过磅类型、货名、发货单位、毛重、皮重、净重、扣重、实重、称重时间、入库时间、更新时间、来源
- 要 JSON：加 `&format=json`（返回 `data.records[]` 全部字段）
- `date` 不传默认今天，格式 `yyyy-MM-dd`

### 2. 按批号汇总检查

```
http://123.207.55.49:8090/shenya/report/check?date=2026-11-30&token=sy-check-8090
```

返回 JSON，用于快速判断数据全不全：

| 字段 | 含义 |
|---|---|
| recordCount | 当天记录条数 |
| batchCount | 有批号的批次数 |
| noBatchCount / noBatchRecordIds | 缺批号条数（最多列出前 50 个 recordId） |
| batches[] | 每个批号：记录数、毛重合计、皮重合计、净重合计、首次/最后过磅时间 |

### 3. 清除某天称重记录（仅清理测试数据用）

```
http://123.207.55.49:8090/shenya/report/records/clear?date=2026-11-30&token=sy-check-8090&confirm=yes
```

- 必须带 `confirm=yes`，否则直接 400 拒绝
- 只删云端 `shenya_weigh_record` 里该自然日的记录，**不碰 Weight20**
- Weight20 里源记录还在，采集器后续增量同步时可能再次上传；要彻底清掉，需要在 Weight20 里也删除测试记录

### 核对时机对照

| 时间点 | 查什么 | 用什么 |
|---|---|---|
| 采集器 09:55 上传之后 | 数据到没到、有没有缺批号 | `/records` 看黄色行 |
| 生成批次前 | 批号数、净重合计是否合理 | `/check` 按批号汇总 |
| 预览里批次数异常少 | 是否有空批号记录 | `/records` 或 `/check` 的 noBatchCount |
| 测试完 | 清掉当天测试记录 | `/records/clear?...&confirm=yes` |

---

## 三、手动推送批次单（最常用，先看这里）

服务器：`http://123.207.55.49:8090`，下面所有地址都必须带 `token=sy-check-8090`。

### 第 1 步：补录缺失项

```
http://123.207.55.49:8090/shenya/batch/manual?token=sy-check-8090
```

输入框里的灰色提示是程序自动取到的值，不填就沿用自动值。主要补：运输费、掉秤奖、介绍费、其他开支、死/急宰、支付方式、开票日期；T+ 取不到时再补供应商、车牌、始发地、公里数、进货头数/购进重量/购进单价/分割后重量/白条销售额。点保存后自动回跳。

### 第 2 步：看预览，确认不缺数

```
http://123.207.55.49:8090/shenya/batch/preview?token=sy-check-8090
```

黄色单元格 = 还是空的；每行显示推送状态（未推送 / 已推送）和批次完成状态（已完成 / 未完成，鼠标悬停/看提示可见 `进货头数 vs 销货+调拨头数` 差异）。

### 第 3 步（建议）：先看要发给 T+ 的报文

```
http://123.207.55.49:8090/shenya/batch/payload?token=sy-check-8090&format=json
```

只显示 JSON，**不会写 T+**。可加 `&batch=333` 只看一个批次。

### 第 4 步：真正推送到 T+

```
http://123.207.55.49:8090/shenya/batch/push?token=sy-check-8090&confirm=yes
```

| 参数 | 说明 |
|---|---|
| confirm=yes | 必带，否则拒绝执行 |
| batch=333 | 可选，只推指定批次 |
| force=true | 可选，已成功推送过的批次默认跳过，需要重推时加（仍需先在 T+ 删除旧单，否则外部编码重复会被 T+ 拒绝） |
| allow-incomplete=yes | 可选，允许推送未完成批次（默认拒绝，页面提示头数差异原因） |
| date=yyyy-MM-dd | 可选，默认当天（统计窗口为前一天 10:00 ~ 当天 10:00） |
| from / to | 可选，手工覆盖由批号推断的 T+ 检索窗口（如 `from=2026-04-01&to=2026-04-30`）；一般不用传 |
| refresh=yes | 可选，忽略取数缓存强制重查 T+（默认 30 分钟内预览/补录/推送复用同一次取数结果） |

- 默认只推**已完成**批次（进货头数 = 销货头数 + 调拨头数）；未完成的会跳过并提示差异，确需强制推送加 `allow-incomplete=yes`
- 购进头数 / 购进重量 / 购进单价 没补齐的批次会被跳过，页面提示原因
- 成功后页面显示 T+ 单据号；外部单号格式 `SYPC-批号-yyyyMMdd`（如 `SYPC-333-20261202`），在 T+ 自定义单据 TOPVchPCC 里用这个号查
- 重推前先在 T+ 删除/作废旧单，再调 `/shenya/batch/reset?batch=333&confirm=yes&token=...` 清除该批号推送记录，否则定时任务会一直视为已推送

> **用历史真实批号测试取值**：例如批号 `202604-杨`（T+ 里 4 月的真实批号），直接打开
> `/shenya/batch/preview?date=2026-12-03&token=sy-check-8090`
> 程序会自动按「2026-04 往前 31 天 ~ 往后 180 天」去 T+ 查进货/产成品/销货单，再按明细批号匹配。
> 想缩窄范围或核对特定单据，可加 `&from=2026-04-01&to=2026-04-30`。

### 第 5 步：查推送日志 / 排错

```
http://123.207.55.49:8090/shenya/batch/logs?token=sy-check-8090
```

记录每次推送的请求报文和 T+ 返回（表 `shenya_batch_push_log`），T+ 报错直接看这里。

> 定时任务每天 10:00 只处理「已完成」的批次；`auto-push=false` 时只写日志，配置 `shenya.batch.auto-push=true` 后才会自动推 T+。

---

## 四、35 列数据来源

| 来源 | 字段 |
|---|---|
| 称重数据自动 | 订单日期 ddrq（匹配到进货单后取进货单日期）、批号 ph、车牌号 cph（T+ 进货单有车牌时以 T+ 为准）、车+猪总重量 mz、车辆重量 pz、生猪重量 jz1 |
| T+ 进货单自动 | 供应商 gys、始发地 sfd、公里数 gls、车牌号 cph、进货（头）jhts、购进重量 gjzl、购进单价 gjdj |
| T+ 产成品入库/销货单自动 | 总重量（分割后）zzlfgh、白条销售额 btxsje |
| 必须手录（7 项） | 运输费 ysf、掉秤奖 dcj、介绍费 jsf、其他开支 qtkz、死/急宰 sjz、支付方式 zffs、开票日期 kprq |
| 手录可覆盖 | sfd、gls、gys、cph、jhts、gjzl、gjdj、zzlfgh、btxsje（自动取不到时手填） |
| 程序计算 | jz、jshj、dtdc、zhcb、zhdj、ce、dtcb、crl、zxsje、dplr、ml（公式见下） |

> 猪头/下水暂不取数（约定：白条带批次，猪头/下水不带批次）。因此目前 **总销售额 zxsje = 白条销售额**，猪头单价/猪头销售额/下水销售额留空，毛利偏低属预期。

## 五、计算公式（已按批次 333 样例核对）

| 列 | 公式 | 精度 |
|---|---|---|
| 均重 jz | 购进重量 ÷ 进货头数 | 截断取整 |
| 价税合计 jshj | 购进重量 × 购进单价 | 四舍五入到元 |
| 单头掉秤 dtdc | (购进重量 − 生猪重量) ÷ 进货头数 | 4 位小数 |
| 综合成本 zhcb | 运输费 + 掉秤奖 + 介绍费 + 其他开支 + 价税合计 | 2 位小数 |
| 综合单价 zhdj | 综合成本 ÷ 生猪重量 | 5 位小数 |
| 差额 ce | 综合单价 − 购进单价 | 5 位小数 |
| 单头成本 dtcb | 综合成本 ÷ 进货头数 | 4 位小数 |
| 出肉率 crl | 分割后重量 ÷ 购进重量 | 6 位小数 |
| 总销售额 zxsje | 白条 + 猪头 + 下水（目前只有白条） | 2 位小数 |
| 当批利润 dplr | 总销售额 − 综合成本 | 2 位小数 |
| 毛利 ml | 当批利润 ÷ 综合成本 | 6 位小数 |

批次 333 核对结果：

| 列 | 程序结果 | Excel 样例 |
|---|---|---|
| 均重 jz | 142 | 142 |
| 价税合计 jshj | 102286 | 102286 |
| 单头掉秤 dtdc | 2.2222 | 2.2222 |
| 综合成本 zhcb | 105096.00 | 105096.00 |
| 综合单价 zhdj | 10.38498 | 10.38498 |
| 差额 ce | 0.43498 | 0.43498 |
| 单头成本 dtcb | 1459.6667 | 1459.6667 |
| 出肉率 crl | 0.763414 | 0.763414 |

## 六、接口一览

| 接口 | 说明 |
|---|---|
| POST /shenya/weighbridge/upload | 采集器上传称重记录（HMAC 签名） |
| GET /shenya/weighbridge/ping | 采集器连通性检查 |
| GET /shenya/report/check?date=yyyy-MM-dd&token=xxx | 按批号汇总当天称重数据，检查缺数/缺批号 |
| GET /shenya/report/records?date=yyyy-MM-dd&token=xxx | 逐条查看当天称重明细 |
| GET /shenya/report/records/clear?date=yyyy-MM-dd&token=xxx&confirm=yes | 清除某天称重记录（清理测试数据用） |
| GET /shenya/batch/pending?token=xxx&days=365 | 待生成批次列表（按批号汇总称重记录，不访问 T+，`&format=html` 出网页） |
| GET /shenya/batch/fields?token=xxx | 35 列字段定义（编码/中文标题/是否数值） |
| GET /shenya/batch/preview?token=xxx | 35 列批次表（浏览器 HTML，`&format=json` 返回 JSON，含 `purchaseHeads/saleHeads/transferHeads/completed/completionMessage`）；`&batch=批号` 按批号汇总，`&refresh=true` 忽略取数缓存 |
| GET /shenya/batch/check?token=xxx&confirm=yes | 手动触发一次批次完成检查（与每天 10:00 定时任务同一逻辑；`auto-push=false` 只检查不写 T+） |
| GET/POST /shenya/batch/manual?token=xxx | 补录页面（`&batch=批号` 按批号） |
| GET /shenya/batch/payload?token=xxx | 查看推送报文，不写 T+ |
| GET/POST /shenya/batch/push?token=xxx&confirm=yes | 推送 T+（必须 confirm=yes）；`&batch=批号` 按批号推送，**指定批号每次都会真正推送、不受历史推送记录限制**（删掉 T+ 旧单后直接再推即可）；不带 batch 的按日期批量推送用 `&force=true` 才会重推已成功批次；未完成批次默认不推送，需 `&allow-incomplete=yes` 才强制推 |
| GET /shenya/batch/reset?token=xxx&batch=批号&confirm=yes | 可选工具：清除某批号推送记录，让每天 10:00 定时任务重新检查该批号；**手动按批号重推不需要 reset**（推送记录仅作历史，不拦推送） |
| GET /shenya/batch/logs?token=xxx | 推送日志 |
| GET /shenya/batch/probe?what=xxx&token=xxx | 探测 T+ 接口（toplist / topfields / columnset / searchitems / purchase / product / sale / transfer / listraw / purchasedto / productdto / saledto / transferdto） |
| GET /shenya/batch/probe?what=listraw&kind=purchase&dateFrom=&dateTo= | 返回列表查询的原始请求体和响应（排错日期/批号条件用）；`kind=transfer` 查调拨单 |

所有带 `token` 的接口使用 `shenya.weighbridge.debug-token`（当前 `sy-check-8090`）。

## 七、配置（application.yml → shenya.*）

```yaml
shenya:
  report:
    lookback-days: 7          # 报表核对回看天数
  batch:
    enabled: true             # 定时任务：每天10:00扫描未推送批号，满足完成条件才生成
    auto-push: false          # true 才自动推 T+，字段核对前保持 false
    cron: '0 0 10 * * ?'
    window-start-hour: 10     # 仅旧的按日期预览使用: 前一天10点 ~ 当天10点
    # 批号驱动T+检索窗口(按单据类型分别设置，批号年月前后扩展天数)
    purchase-lookup-days-before: 31  # 进货单: 往前
    purchase-lookup-days-after: 7    # 进货单: 往后
    product-lookup-days-before: 7    # 产成品入库: 往前
    product-lookup-days-after: 31    # 产成品入库: 往后
    sale-lookup-days-before: 3       # 销货单: 往前
    sale-lookup-days-after: 14       # 销货单: 往后(销货量大，不宜放长)
    transfer-lookup-days-before: 0   # 调拨单: 往前
    transfer-lookup-days-after: 31   # 调拨单: 往后
    completion-lookback-days: 365    # 定时任务回看天数(按最近称重修选候选批号)
    completion-max-batches: 20       # 单次最多检查的批号数
    # 称重批号在T+进货单找不到时自动清除称重数据(防止错号长期占用待检池)
    orphan-cleanup-enabled: true
    orphan-cleanup-grace-days: 1     # 入库满1天(24h)仍无进货单匹配才清除；取数失败当轮不清理
    # 调拨单接口(批次完成判断: 进货头数 = 销货头数 + 调拨头数)
    transfer-list-path: '/tplus/api/v2/TransVoucherOpenApi/FindVoucherList'
    transfer-dto-path: '/tplus/api/v2/TransVoucherOpenApi/GetVoucherDTO'
    transfer-root: 'TransVoucher'
    transfer-list-detail-prefix: 'TransVoucher.TransDetails'
    transfer-detail-key: 'TransDetails'
    page-size: 500                   # 列表分页大小(T+不接受时自动回退100)
    max-pages: 60                    # 单次查询最多翻页
    enrich-cache-minutes: 30         # T+取数结果缓存: 预览→补录→推送复用, refresh=yes 强制重查
    max-detail-fetches: 50           # 每类单据逐单拉详情上限
    lookup-time-budget-seconds: 180  # 单次取数总时间预算，超时停止剩余查询
    voucher-type-code: TOPVchPCC
    header-dto-class: PCMLDTO
    detail-dto-class: PCMLZDYMX1DTO
    detail-list-key: PCMLZDYMX1DTOs   # 明细数组在报文里的 key，T+ 报错时优先检查这里
    white-bar-keywords: 白条
    white-bar-include-warehouses: 屠宰车间  # 白条销售额只算这些仓库，逗号分隔；空=不限(含门店零售)
    external-code-prefix: SYPC
    # 进货单只统计生猪购进: 排除含这些关键字的存货明细(白条肉等)
    purchase-exclude-inventory-keywords: '白条'
    # 进货单表头自定义项(已按真实单据核对)
    origin-property-key: 'priuserdefnvc2'    # 始发地
    mileage-property-key: 'priuserdefnvc3'   # 公里数
    plate-property-key: 'priuserdefnvc1'     # 车牌号
    heads-property-key: ''                   # 头数由单位(kg/头)解析，留空
    sale-heads-property-key: 'priuserdefdecm1'   # 销货明细"头数"自定义项(列表优先直取该列)
    transfer-heads-property-key: 'priuserdefdecm1' # 调拨明细"头数"自定义项
```

## 八、上线前待办

1. **填自定义项 key**：调 `/shenya/batch/probe?what=columnset&bizCode=TOPVchPCC&token=sy-check-8090`，把始发地/公里数/车牌/头数对应的 `DynamicPropertyKey` 填进上面 4 个配置，这 4 项才能从 T+ 自动取。
   - **销货/调拨头数**：已按实测配好 `priuserdefdecm1`（销货明细/调拨明细同一键）。换环境若自定义项不同，`completionMessage` 会打出该批号销货/调拨明细的真实动态项样例 `明细动态项[键=值] 表头动态项[键=值]`，把「头数」对应的键填到 `sale-heads-property-key` / `transfer-heads-property-key` 即可。
2. **核对明细 key**：第一次 `/push` 若 T+ 报“找不到明细”，对照 `/payload` 的报文调整 `detail-list-key`。
3. **猪头/下水金额**：需要时提供取数口径，再补进计算。
4. **核对调拨单接口**（批次完成判定的关键）：部署后在服务器上调用
   `/shenya/batch/probe?what=transfer&dateFrom=2026-11-01&dateTo=2026-11-30&token=sy-check-8090`
   确认返回体根节点 `TransVoucher`、明细 `TransDetails` 与代码默认一致；不一致时改 `transfer-root` / `transfer-list-detail-prefix` / `transfer-detail-key`，
   再用 `what=transferdto&voucherId=单据ID` 核对明细头数字段。若调拨接口不通，批次会一直判“未完成”（不会误推）。
5. **开启自动推送**：T+ 里确认单据字段无误后，把 `auto-push` 改为 `true`。
6. **规范批号录入（重要）**：称重系统录入的批号必须与 T+ 进货单批号完全一致；进货单需在称重入库后 1 天内录入。否则该批号在 T+ 进货单找不到、入库满 1 天后会被定时任务自动清除（日志 WARN 可见）。

### 替换服务器 jar 的步骤

新包为 `target/integration-1.0.0.jar`（Java 8 字节码，配置在包内）。

1. 备份服务器旧包（改名为 `integration-1.0.0.jar.bak-日期`）
2. `部署包\nssm\nssm.exe stop TplusSync`（确认 java 进程退出）
3. 上传新包覆盖原位置，文件名保持 `integration-1.0.0.jar`
4. `部署包\nssm\nssm.exe start TplusSync`
5. 打开 `/shenya/batch/preview?token=sy-check-8090` 验证

> **不要删 `data/` 目录**（称重记录、补录数据、推送日志都在里面）。首次启动会自动新建 `shenya_batch_manual`、`shenya_batch_push_log` 两张表。

### 部署后验证顺序

1. **服务自检**：打开 `/shenya/batch/preview?token=sy-check-8090`，状态列出现「已完成/未完成」徽标即新版已生效。
2. **调拨接口探测**：`/shenya/batch/probe?what=transfer&dateFrom=2026-11-01&dateTo=2026-11-30&token=sy-check-8090`，`data.ids` 非空；再取一个单据 `/probe?what=transferdto&voucherId=ID&token=...`，确认明细含 `Batch` 与单位字段。
3. **单批次核对**：`/shenya/batch/preview?batch=历史批号&format=json&token=sy-check-8090&refresh=yes`，看 `purchaseHeads / saleHeads / transferHeads / completed / completionMessage`，并与 T+ 里该批号的进货/销货/调拨头数手工对一遍。一次只查一个批号，避免浪费 T+ 调用量。
4. **手动跑一轮定时检查**：`/shenya/batch/check?token=sy-check-8090&confirm=yes`（同步执行，可能几十秒），然后看日志「批次完成检查」段落或预览页。
5. `auto-push=false` 时全程不写 T+；核对无误后再改 `true`。

## 九、排错速查

| 现象 | 处理 |
|---|---|
| 预览某些格子是黄色 | 该字段没取到，去 `/shenya/batch/manual` 手填 |
| 批次被“跳过” | 未满足完成条件（进货头数 ≠ 销货头数+调拨头数）、缺 进货头数/购进重量/购进单价，补齐再推；或已推送过，加 `force=true` |
| T+ 返回报错 | 看 `/shenya/batch/logs` 里的 requestJson / responseJson |
| 所有批次都提示“无法获取 Token” | T+ 回调 appTicket 未收到，检查 T+ 开放平台回调地址和外网可达性 |
| 供应商/始发地/头数一直空 | 自定义项 key 未填或填错，用 `/probe?what=columnset` 核对 |
| 批次一直判“未完成” | 先看 `completionMessage` 差异头数；若提示“销货/调拨取数不完整”，用 `/probe?what=transfer` 和 `/probe?what=listraw&kind=sale` 核对接口与批号字段 |
| 批次数比预期少 | 检查称重记录批号是否为空（空批号不参与统计） |

## 十、代码位置

```
src/main/java/com/tplus/integration/shenya/
├── controller/ShenyaWeighbridgeController.java # 称重上传 + ping
├── controller/ShenyaReportController.java      # 缺数检查 / 明细核对
├── service/WeighbridgeIngestService.java       # 按 recordId 幂等入库
├── service/ServerSigner.java                   # HMAC 签名校验
├── batch/                                      # 批次毛利率
│   ├── BatchFieldCodes.java                    # 35 个字段编码与中文标题
│   ├── controller/ShenyaBatchController.java   # preview/manual/payload/push/logs/probe/pending/fields
│   ├── service/BatchAggregationService.java    # 按批号汇总(aggregateBatch) + 旧的10点窗口汇总
│   ├── service/BatchTplusEnrichmentService.java# 进货/产成品/销货/调拨取数与头数统计
│   ├── service/BatchFormulaCalculator.java     # 公式计算
│   ├── service/BatchVoucherService.java        # 完成判定 + 组装 TOPVchPCC 并推送
│   └── service/BatchScheduler.java             # 每天 10:00 扫描候选批号、判完成、（可选）推送
│   ├── entity/BatchManualEntry.java            # 补录表
│   └── entity/BatchPushLog.java                # 推送日志表
└── ...
```

## 更新记录

### v1.13.9 - 2026-12-08 - 进货单找不到的称重批号自动清除

- 定时任务每轮检查时，若某批号在 T+ 进货单**确认未匹配到**，且其称重记录入库已满 1 天（24 小时），则自动清除该批号的全部称重数据，避免录错批号长期占用待检池、浪费 T+ 调用
- 安全保护：进货单取数失败/超时间预算（`purchaseReliable=false`）时本轮不清理，避免把"没查到"误当"不存在"而误删
- 清除前按批号打 WARN 日志（记录数、车牌、净重合计、过磅区间、最后入库时间），便于核对与重录
- 配置：`orphan-cleanup-enabled`（默认 true）、`orphan-cleanup-grace-days`（默认 1）
- **重要**：称重批号必须严格按 T+ 进货单录入；进货单需在入库后 1 天内录入（且落在进货检索窗口内），否则该批称重数据会被清除，需重录并补录进货单

### v1.13.8 - 2026-12-08 - 多车牌进货单按称重车牌匹配

- 一张进货单可能录多个批次，表头车牌为多个（如“渝DX2162、渝AR5Z69”），旧逻辑把整串车牌原样写入批次单
- 改为：用该批号的称重车牌去匹配表头车牌，能匹配到就只取匹配到的那个；匹配不上（或表头为空）仍以进货单为准
- 匹配忽略空白与大小写（“渝DX2162”与“渝 DX2162”视为同一车牌）；单批进货单、补录手填车牌的优先级不变

### v1.13.7 - 2026-12-08 - 降低T+调用量、加快取数

- 产成品入库、调拨：改为**在列表内直接按明细行汇总**（列表每条明细一行），不再逐单 `GetVoucherDTO`；列表缺列或缺批号时自动回退逐单详情，结果不变
- 定时任务与 `/check` 完成检查：默认走**仅头数模式**（跳过产成品入库取数），只判"进货头=销货头+调拨头"；`auto-push=true` 时仍取全量，避免推送缺列单据
- 效果：单批取数的详情调用大幅减少；完成检查更快、T+ 调用更省

### v1.13.6 - 2026-12-08 - 日志改为每批一张汇总表

- 每次取数结束后打印一张对齐的中文汇总表（批号/进货头/销货头/调拨头/白条额/分割后重/完成状态），未完成批次在下方缩进给出原因
- 各接口逐行取数日志（窗口、单据数、过账剔除、仓库跳过、列表回退等）由 `info` 降为 `debug`；默认日志级别改为 `info`，排查时临时改 `debug`
- 定时任务的逐批"已完成/未完成"行降为 `debug`，只保留一行"本轮完成 X/Y"

### v1.13.5 - 2026-12-08 - 销货/调拨头数改读明细「头数」自定义项

- 销货/调拨明细均为公斤记（单位=kg、第二单位为空），原先按单位折头数恒为 0，导致已完成批次被判未完成
- 实测明细「头数」为「私有数值自定义项1」`priuserdefdecm1`：`20261001-000` 销货 50.50+0.50+10.00=61、调拨 5.00，正好 66=61+5
- 新增配置 `sale-heads-property-key`、`transfer-heads-property-key`（默认 `priuserdefdecm1`）：销货优先在列表直接取该列头数（省调用），列表不接受该列时自动回退逐单详情读动态项；调拨直接在明细详情读
- 销货头数口径与白条销售额一致：只累加「存货含白条 + 仓库含屠宰车间 + 剔除购销过账行」的明细；此前在过滤前累加会把零售/过账行算进来导致翻倍（实测 121.5 = 两倍 61）
- 未配键且折不出头数时，`completionMessage` 会打出真实动态项样例 `明细动态项[键=值] 表头动态项[键=值]`（销货最多抽 3 张单据），据此填键，不再靠猜字段

### v1.13.4 - 2026-12-07 - 修复销货列表直取被 T+ ORM 拒绝

- 按官方接口文档核对：销货明细(SaleDeliveryDetails)没有 `Amount`/`Price`/`BaseQuantity`，金额/单价只有 `OrigTaxAmount`/`OrigDiscountAmount`/`OrigDiscountPrice`/`OrigTaxPrice`
- 直取字段曾含 `Amount`/`Price`/`BaseQuantity`，触发 `code=999 ORM语法错误`，导致每批回退逐单详情、逐张拉 40+ 单据；已按文档收敛字段，销货直取恢复，显著减少 T+ 调用
- 进货明细(Details/VoucherDetails)另有 `Amount`/`Price`/`BaseQuantity`/`Quantity2`；调拨明细(TransDetails)含 `Batch`/`Unit`/`Unit2`/`Quantity`/`Quantity2`，取数不受影响

### v1.13.3 - 2026-12-07 - 单批号取数窗口延伸到今天

- 按单个批号预览/推送时，T+ 销货/调拨检索窗口末端改为延伸到今天（最多回看 `single-batch-lookup-max-days`，默认120天）
- 解决老批次跨月后才卖完/调拨完、固定"批次月+后N天"窗口漏掉销货/调拨，导致完成判断显示"销货0头+调拨0头"的问题
- 定时任务仍按原短窗口批量检查，`from`/`to` 参数仍可手动覆盖窗口

### v1.13.2 - 2026-12-07 - 手动推送加完成校验 + 推送记录可清除

- 手动 `/batch/push` 默认只推完成批次（进货头数 = 销货头数 + 调拨头数），未完成批次给出跳过原因；确需强制推送加 `allow-incomplete=yes`
- 指定 `batch=批号` 的手动推送不再受历史推送记录限制，每次都会真正推送：删掉 T+ 旧单后直接再推即可，推送记录仅作历史保留
- 新增 `/batch/reset?batch=批号&confirm=yes`，清除某批号推送记录让定时任务重新检查（可选工具，手动按批号重推不需要它）

### v1.13.1 - 2026-12-07 - 车牌以 T+ 进货单为准

- 同批次称重车牌与 T+ 进货单车牌不一致时，改为 **T+ 有值就覆盖称重车牌**（原逻辑称重有值则忽略 T+），不再静默保留称重车牌
- 取值优先级固定为：补录页手填 > T+ 进货单 > 称重众数车牌；T+ 车牌为空时仍用称重数据

### v1.13.0 - 2026-12-07 - 白条销售额排除门店零售仓

- 20261001-000 核对：程序算出 201,340.09，手工表为 101,613.41
- 根因：T+ 销货明细里同一批号既有屠宰车间批发（3 行 101,613.41），也有盛新库房门店零售单（67 行 99,726.68）；旧逻辑只按批号+存货名「白条」累加，未区分仓库
- 新增配置 `white-bar-include-warehouses`（默认「屠宰车间」）：白条销售额只统计仓库名命中的明细；留空则恢复不限仓库
- 销货列表直取新增 `Warehouse.Name` 列；列缺失或仓库值为空时自动回退逐单详情按仓库过滤，保证口径正确
- 修正后 20261001-000 白条销售额 = 101,613.41，与手工表一致

### v1.12.0 - 2026-12-07 - 回归定时任务 + 批次完成判定

- 取消独立的「批次完工工具」（`shenya-batch-tool/` 源码与交付包已删除），回归服务端定时任务
- 新增批次完成判定：`进货单头数 = 销货单头数 + 调拨单头数`，仅完成批次进入生成流程
- 新增 T+ 调拨单取数（TransVoucherOpenApi，按明细批号匹配头数），新增配置 `transfer-lookup-days-*`、`transfer-list-path`、`transfer-dto-path`、`transfer-root`、`transfer-list-detail-prefix`、`transfer-detail-key`
- 销货单新增头数统计（按单位解析，仅头数单位行），并记录取数可靠性；取数不完整时保守判未完成，防止提前推送
- 定时任务重写：回看 `completion-lookback-days` 天内未推送批号（按最近称重倒序，单次最多 `completion-max-batches` 个），一次取数合并窗口逐批判定
- `shenya.batch.enabled` 改为 true；`auto-push` 仍为 false（只打印完成/未完成日志，不写 T+）
- 预览新增完成状态列（已完成/未完成，悬停显示头数方程），JSON 返回 `purchaseHeads/saleHeads/transferHeads/completed/completionMessage`
- 新增 `GET /shenya/batch/check?confirm=yes` 手动触发一轮定时检查；待检批号超过单次上限时按游标轮转
- probe 新增 `what=transfer` / `what=transferdto`，`listraw` 支持 `kind=transfer`

### v1.11.0 - 2026-12-02 - 批次完工工具（按批号跨月汇总）〔已被 v1.12.0 取代〕

- 服务端新增按批号汇总：`BatchAggregationService.aggregateBatch`（该批号全部称重记录，不受 10 点窗口限制），预览/补录/报文/推送新增 `batch=批号` 参数，生成单据时按批号一次汇总
- 新增 `GET /shenya/batch/pending`：按批号汇总称重记录并带出首次/最近称重日期、跨度天数、毛/皮/净重、推送状态（不访问 T+）；新增 `GET /shenya/batch/fields` 输出 35 列字段定义
- 推送状态回填改为按批号（不限生成日期），同一批号成功过即跳过，避免跨日重复推送
- ~~定时任务默认关闭（`shenya.batch.enabled: false`）：批次跨天/跨月完成，改为完工后手动生成~~（v1.12.0 恢复定时任务）
- ~~新增独立小工具 `shenya-batch-tool/`~~（v1.12.0 已删除）
- ~~工具 v1.1.0：打开即用、不发任何请求；填批号后**先查云端称重数据**（返回 `weighRecords`），批号不存在直接提示且不调用 T+，旧服务端缺该字段时提示“服务器版本过旧”；移除启动时的“待生成批次列表”~~
- ~~工具 v1.1.0：macOS 测试包 `dist-mac/盛亚批次完工工具-v1.1.0-mac.zip`（双击 `.command` 启动，自动查找 JAVA_HOME/Homebrew/系统 Java）~~
- 修复 `renderManualHtml` 局部变量与参数重名、`renderPreviewHtml` 表头循环变量重名的编译错误

### v1.10.13 - 2026-12-02 - 降低 T+ 调用量与等待时间

- 取数结果缓存：同一批号集合+检索窗口在 `enrich-cache-minutes`（默认 30 分钟）内复用，预览→补录→推送不再重复查 T+（`refresh=yes` 强制重查）
- 列表页大小改为 `page-size: 500`（T+ 拒绝时自动回退 100）；翻页上限 `max-pages` 不变，单窗口容量从 6000 张提升到 3 万张
- 销货单改为列表直取白条金额：列表 `selectFields` 带出明细存货/数量/单价/金额，命中批号直接按行汇总，不再逐张拉详情；列不全或接口拒绝时自动回退逐单详情
- 列表直取同样执行购销过账配对剔除（先复制候选，扫描失败回退详情不影响剔除）
- 触发翻页上限或时间预算时，预览行内提示"取数可能不完整"，不再静默漏数

### v1.10.12 - 2026-12-02 - 白条销售额剔除购销过账

- 202604-杨 写入 T+ 的白条销售额 59772.54，与 T+ 按批号查询的 30221.88 差 29550.66（04-30 卖白条 2626.2kg × 11.25 = 29550.66）
- 原因：向重庆盛新买白条再原价卖出属购销过账，销货单明细照常计入了白条销售额
- 新增规则：进货单中「存货名/编码含白条」的采购行记录为过账候选（批号+日期+数量+单价）；销货单中同批号、同日期、同数量、同单价的行一一配对剔除，不计入白条销售额，日志打印 `剔除白条购销过账明细`
- 修正后 202604-杨 白条销售额 = 30221.88

### v1.10.11 - 2026-12-02 - 修正自定义单据类型编码

- T+ 实际注册的批次单编码是 `TOPVchPCC`（DTO=PCMLDTO），原配置为 `TOPVchCC`，保存时 T+ 返回 `EXERROR0001 领域未提供新增接口`
- 已把 `voucher-type-code` 改为 `TOPVchPCC`；`probe?what=toplist` 可直接查看注册的编码/名称/DTO 类名

### v1.10.10 - 2026-12-02 - 进货单排除白条等分割品采购

- 202604-杨 全窗口预览时多算了同批次的白条肉进货单（04-30 2626.2kg、05-02 59.4kg），购进重量变成 5525.6、均重 251，供应商/单据日期也被覆盖
- 新增 `purchase-exclude-inventory-keywords`（默认「白条」）：明细存货名/编码命中的行不计入头数、重量、单价、供应商和单据日期
- 修复后 202604-杨 恢复为 22 头 / 2840kg / 11.89 / 均重 129 / 王叔兰 / 04-06

### v1.10.9 - 2026-12-02 - 修复明细批号预过滤从未生效

- 根因：T+ 列表返回的批号列名是 `details_batch`/`rdrecorddetails_batch`/`saledeliverydetails_batch`（下划线），旧代码只匹配 `.batch` 结尾，导致所有单据都被当作批号未知、逐张拉详情（一次预览 126 次详情，超时）
- 批号列改为按 `*batch` 后缀识别；有批号列时只保留命中目标批号的单据（空批号不再保留）
- 重复刷新撞上取数锁时返回 409"已有批次取数正在进行中"，不再出现 500 白页；其他异常也会返回具体错误信息
- 时间预算放宽到 180 秒

### v1.10.8 - 2026-12-02 - 修复跨批次窗口被并成跨年大窗口

- 根因：预览里同时存在 `202604-杨`（按年月锚定）和 `222/777/AB3`（按称重日锚定），旧逻辑取所有批次窗口的并集，变成 3 月~12 月扫全量（销货 2 万多张）
- 改为**按窗口分组**：逐批算窗口 → 重叠合并 → 多段分别查询，月份不同的批次不再互相拖累
- 日志会打印每类单据的窗口段，如 `销货窗口=[2026-03-29~2026-05-14, 2026-11-29~2026-12-02]`

### v1.10.7 - 2026-12-02 - 防止重复刷新把 T+ 刷爆

- **取数单飞锁**：同一时间只允许一个批次取数；预览没返回时再次刷新会直接提示"已有批次取数正在进行中"，不会叠加新的 T+ 查询
- **时间预算熔断**：单次取数超过 `lookup-time-budget-seconds`（默认 120 秒）即停止剩余翻页/详情拉取，避免 HTTP 请求长时间挂起
- **状态端点**：`/shenya/batch/probe?what=stats&token=...` 实时显示当前在查哪类单据、已翻页数、已拉详情数、已耗时
- `max-detail-fetches` 默认降到 50

### v1.10.6 - 2026-12-02 - 按单据类型分设检索窗口

- 查明销货单 8 个月有 22028 张（1102 页），是 T+ 调用量失控的真正大头
- 进货/产成品/销货分别设窗口: 进货 31/7 天、产成品 7/31 天、销货 3/14 天（配置项见上）
- 去掉「返回行数 < pageSize 就停止」的判断（T+ 单页可能返回多于 pageSize 的行，会导致提前截断）
- 重复页识别改为「首尾 ID + 行数」，更准确地拦截 pageIndex 被忽略的情况
- `max-pages` 默认 60；`probe?what=listraw` 新增 `pageSize` 参数，便于验证分页

### v1.10.5 - 2026-12-02 - 修复 T+ 调用量失控

- 撤销按月拆分，检索窗口一次查询（日期条件只传起止两项）
- 翻页遇到重复内容立即停止（防 pageIndex 被忽略时空转）
- 每类单据逐单拉详情上限 `max-detail-fetches`（默认 100），超出打 WARN
- 盛亚模块的 T+ OpenAPI 调用改为独立 RestTemplate，连接 10s / 读取 60s 超时（不影响调拨单）
- `probe?what=listraw` 支持 `pageIndex`，便于核对翻页与明细批号列

### v1.10.4 - 2026-12-02 - 填充进货单自定义项

- 按真实单据核对：表头 `priuserdefnvc1`=车牌号、`priuserdefnvc2`=始发地、`priuserdefnvc3`=公里数，已填入配置
- 头数继续由单位（kg + 头）解析，`heads-property-key` 留空

### v1.10.3 - 2026-12-02 - 修复 T+ 列表日期条件

- 日期查询项改为文档写法（起始、结束两项），不再逐日展开
- 长区间按月拆分查询，避免 T+ 对跨月/长区间静默返回空
- 检索窗口不再包含未来日期（T+ 对含未来日期的条件会返回空）
- 新增 `probe?what=listraw` 返回列表查询原始请求/响应，便于核对条件是否生效

### v1.10.2 - 2026-12-02 - T+ 改为按批号驱动取数

- 修复：批次跨天时，按「称重当天」查 T+ 会漏掉进货/产成品/销货单
- 检索窗口改由批号推断：批号含 yyyyMM 取该月，否则取称重日期，前后按 `batch-lookup-days-before/after` 扩展（默认 31/180 天）
- 列表查询带出明细批号预过滤，只拉命中批号的单据详情；不支持时自动退回日期查询 + 详情批号匹配
- `from` / `to` 改为手工覆盖推断窗口的对应一侧

### v1.10.1 - 2026-12-02 - T+ 取数日期范围参数

- preview / manual / payload / push 新增可选 `from` / `to` 参数，可指定 T+ 取数日期段，用于补历史批次或测试老批号（不影响统计窗口和调拨单）

### v1.10.0 - 2026-12-02 - Phase 3：批次单生成与推送

- 新增按批号汇总（前一天 10:00 ~ 当天 10:00）与 35 列公式计算
- 新增补录页 `/shenya/batch/manual`、预览、报文查看、手动推送、推送日志、T+ 接口探测
- 新增 T+ 取数：进货单、产成品入库单、销货单（白条）
- 新增定时预览（每天 10:00），`auto-push=false` 时不自动写 T+
- 推送目标 TOPVchPCC，外部单号 `SYPC-批号-yyyyMMdd`
- `TplusTransferClient` 仅新增通用 `postJson` 方法，调拨单原有逻辑未改

### v1.9.0 - 2026-11-30 - Phase 1：称重数据采集上云

- 新增采集器（Windows，只读 Weight20）、签名上传接口、H2 表 `shenya_weigh_record`
- 新增缺数检查 `/shenya/report/check` 与明细核对 `/shenya/report/records`
