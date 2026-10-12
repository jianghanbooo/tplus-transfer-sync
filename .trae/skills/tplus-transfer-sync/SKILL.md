---
name: tplus-transfer-sync
description: T+cloud调拨单对接开发指南。当用户需要开发T+调拨单同步、对接称重系统推送数据、配置T+开放平台动态Token认证、部署Windows服务时使用。触发词：T+调拨单、称重对接、畅捷通开放平台、appTicket、NSSM服务、TransVoucherOpenApi
---

# T+调拨单同步对接指南

## 架构

```
称重点保存 → POST /receive/order → H2数据库 → 每天10点定时/手动触发 → T+调拨单创建
```

## 核心文件

| 文件 | 作用 |
|---|---|
| ReceiveController.java | 接收称重系统推送的订单(POST /receive/order) |
| TPlusCallbackController.java | 接收T+平台推送的appTicket(POST /) |
| TplusTransferClient.java | T+动态Token管理 + 调拨单创建 |
| EncryptionUtil.java | T+消息AES-128-ECB解密 |
| DataTransformService.java | 称重数据→T+调拨单DTO转换 |
| OrderSyncService.java | 同步编排(数据库读取→转换→推送T+→更新状态) |
| SyncScheduler.java | 定时任务(每天10点 cron: 0 0 10 * * ?) |
| OrderRecord.java | H2数据库实体(订单存储) |

## T+认证流程

1. T+平台约10分钟推送一次appTicket到回调URL(POST /)
2. 用messageSecret(16位)通过AES-128-ECB解密消息，提取appTicket
3. 用appTicket + certificate调用 generateToken 接口获取accessToken
4. accessToken缓存7200秒，过期自动刷新
5. 调用业务API时请求头包含: appKey, appSecret, openToken, book-id

## 关键注意点

- Quantity字段必须是Double类型，不能用String
- DTO类必须加@JsonInclude(NON_NULL)，null字段不能传给T+
- 成功判断: T+返回code=="0"为成功，code=="999"为失败
- 请求体格式: {"dto": {TransferVoucherDTO}} — dto字段包裹
- Content-Type: application/json
- 单位固定为kg，VoucherDate为空时取当天日期

## 配置项(application.yml)

| 配置 | 值 |
|---|---|
| app-key | T+开放平台appKey |
| app-secret | T+开放平台appSecret |
| book-id | 账套ID |
| certificate | 管理员授权加密证书 |
| message-secret | 16位消息密钥 |
| busi-type-code | 26=同价调拨 27=异价调拨 |
| out-warehouse-code | 调出仓库编码 |
| in-warehouse-code | 调入仓库编码 |

## 部署

1. 部署包目录: install.bat(uninstall.bat) + JAR + nssm/nssm.exe
2. 右键install.bat以管理员运行 → 注册为Windows服务(TplusSync)
3. 日志在部署包/logs/目录，数据在部署包/data/目录
4. 云服务器需开放对应端口(防火墙+云平台安全组两层)

## 参考项目

ProductCostCalculatorSystem/APIDemo1 — 已打通T+接口的成熟项目，认证逻辑参照其TPlusApiClient.java实现
