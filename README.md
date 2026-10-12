# T+调拨单数据同步对接程序

## 程序简介

本程序接收**称重系统**推送的物资数据，存入内嵌数据库，**每天早上10点自动**或手动触发后在**畅捷通T+cloud**中创建同价调拨单。

### 核心数据流

```
称重点保存 → POST推送订单到我方接口 → 存入H2数据库 → 每天10点定时/手动触发 → T+创建调拨单
     ↑                                                                        ↓
     └── 接口方主动推送(非我方取数)                              appTicket→generateToken→accessToken(动态获取)
```

### 涉及的系统

| 系统 | 说明 |
|---|---|
| 称重系统 | 称重后点保存，通过HTTP POST推送订单数据到我方接口 |
| 本程序 | 接收数据存入H2数据库，手动触发后推送T+调拨单 |
| 畅捷通T+cloud | 接收调拨单数据，在T+中新增同价调拨单 |

---

## 技术栈

- Java 17 (JDK 17)
- Spring Boot 2.7.18
- Maven 构建工具
- H2 内嵌数据库（无需额外安装）
- Lombok / Jackson / RestTemplate
- NSSM Windows服务管理
- Logback 日志模块

---

## 接口说明

### 我方接口（接口方调用）

| 接口 | 方法 | 路径 | 说明 |
|---|---|---|---|
| 接收单条订单 | POST | /receive/order | 接口方点保存时推送 |
| 批量接收 | POST | /receive/orders | 批量推送（Body传数组） |
| 查看所有订单 | GET | /receive/orders | 查看已接收的全部订单 |
| 查看待推送 | GET | /receive/pending | 查看待推送T+的订单 |
| 查看统计 | GET | /receive/status | 统计（总数/待推送/已推送/失败） |
| 推送T+调拨单 | POST | /sync/pending | 手动触发推送所有待推送订单 |
| T+回调 | POST | / | 接收T+平台推送的appTicket消息 |
| H2数据库控制台 | GET | /h2-console | 查看数据库数据 |

### 请求参数（接口方推送格式）

```json
{
  "orderNo": "20261009143025",
  "items": [
    {
      "foodCode": "02005",
      "foodName": "白条肉",
      "orderCount": 657.8
    }
  ]
}
```

| 字段 | 必填 | 说明 |
|---|---|---|
| orderNo | 是 | 订单编码（唯一，用于去重） |
| items[].foodCode | 是 | 物资编码（对应T+存货编码） |
| items[].foodName | 是 | 物资名称 |
| items[].orderCount | 是 | 数量（单位固定kg，无需传） |

### T+调拨单字段映射

| 接收字段 | T+调拨单字段 | 说明 |
|---|---|---|
| orderNo | dto.ExternalCode | 外部单号，加"SRC-"前缀 |
| foodCode | TransDetails[].Inventory.Code | 存货编码 |
| orderCount | TransDetails[].Quantity | 数量（Double类型） |
| 固定值"kg" | TransDetails[].Unit.Name | 计量单位（称重固定为kg） |
| 当天日期 | dto.VoucherDate | 单据日期（为空时取当天） |
| 配置项26 | dto.BusiType.Code | 业务类型：26=同价调拨 |
| 配置项02 | dto.OutWarehouse.Code | 调出仓库：02=分割车间 |
| 配置项03 | dto.InWarehouse.Code | 调入仓库：03=冻库 |

---

## 配置说明

配置文件：`src/main/resources/application.yml`

### 已填好的配置

| 配置项 | 值 | 说明 |
|---|---|---|
| server.port | 8090 | 服务端口 |
| tplus.api.app-key | 9T4objfU | T+应用appKey |
| tplus.api.app-secret | 2369BFF87B351A15143371ADF27CD793 | T+应用appSecret |
| tplus.api.book-id | 1242221386478170 | 账套ID |
| tplus.api.certificate | OXYwHSWAc22U...G9v | 加密证书 |
| tplus.api.message-secret | 1234567890123456 | 消息密钥（16位） |
| tplus.api.transfer.busi-type-code | 26 | 同价调拨 |
| tplus.api.transfer.out-warehouse-code | 02 | 调出仓库=分割车间 |
| tplus.api.transfer.in-warehouse-code | 03 | 调入仓库=冻库 |

### T+认证流程

```
1. T+平台约每10分钟向回调URL(POST /)推送appTicket(加密消息)
2. TPlusCallbackController接收 → EncryptionUtil用messageSecret解密 → 提取appTicket
3. TplusTransferClient用appTicket + certificate调用generateToken → 获取accessToken
4. accessToken缓存有效期约7200秒，过期自动重新获取
5. 调用调拨单创建接口时，请求头包含: appKey, appSecret, openToken, book-id
```

---

## 部署说明

### 部署包结构

```
部署包/
├── install.bat              ← 右键管理员运行，一键安装Windows服务
├── uninstall.bat            ← 卸载服务
├── integration-1.0.0.jar     ← 程序
└── nssm/
    └── nssm.exe              ← 服务注册工具
```

### 部署步骤

1. 把整个「部署包」文件夹传到云服务器
2. 右键 `install.bat` → 以管理员身份运行
3. 程序自动注册为Windows服务（TplusSync），开机自启

### 运行后生成的目录

```
部署包/
├── logs/                    ← 日志目录（自动创建）
│   ├── tplus-all.log        ← 全部日志
│   ├── tplus-error.log      ← 错误日志
│   ├── tplus-receive.log    ← 接收日志
│   ├── tplus-sync.log       ← 同步日志
│   ├── stdout.log           ← 控制台输出
│   └── stderr.log           ← 错误输出
└── data/                     ← 数据库目录（自动创建）
    └── tplus.mv.db          ← H2数据库文件
```

### 服务器信息

- 公网IP：123.207.55.49
- 端口：8090
- 接口地址：http://123.207.55.49:8090/receive/order
- T+回调地址：http://123.207.55.49:8090/

### 服务管理

| 操作 | 命令 |
|---|---|
| 启动 | nssm\nssm.exe start TplusSync |
| 停止 | nssm\nssm.exe stop TplusSync |
| 重启 | nssm\nssm.exe restart TplusSync |
| 卸载 | 运行 uninstall.bat |

---

## 项目结构

```
称-T+接口/
├── pom.xml                                          # Maven配置
├── 部署包/                                           # 部署打包文件夹
│   ├── install.bat                                  # Windows服务安装脚本
│   ├── uninstall.bat                                # 卸载脚本
│   ├── integration-1.0.0.jar                         # 打包后的JAR
│   └── nssm/nssm.exe                                # 服务注册工具
├── src/main/resources/
│   ├── application.yml                               # 配置文件（已填好全部配置）
│   └── logback-spring.xml                            # 日志配置（4个日志文件）
├── src/main/java/com/tplus/integration/
│   ├── TplusIntegrationApplication.java             # Spring Boot启动类
│   ├── config/
│   │   └── TplusApiProperties.java                  # T+API配置属性
│   ├── client/
│   │   └── TplusTransferClient.java                 # T+客户端（动态Token+调拨单创建）
│   ├── controller/
│   │   ├── ReceiveController.java                   # 接收订单控制器
│   │   ├── SyncController.java                      # 同步控制器
│   │   └── TPlusCallbackController.java             # T+回调控制器
│   ├── entity/
│   │   └── OrderRecord.java                         # 订单实体类（H2数据库）
│   ├── repository/
│   │   └── OrderRecordRepository.java               # 数据访问层
│   ├── model/
│   │   ├── source/                                   # 源系统数据模型
│   │   │   ├── OrderInfo.java
│   │   │   └── OrderItem.java
│   │   └── tplus/                                    # T+调拨单数据模型
│   │       ├── CodeObject.java
│   │       ├── TransferDetail.java
│   │       ├── TransferVoucherDTO.java
│   │       ├── TransferVoucherRequest.java
│   │       ├── TPlusMessage.java
│   │       └── TPlusMessageType.java
│   ├── util/
│   │   └── EncryptionUtil.java                       # T+消息AES解密工具
│   └── service/
│       ├── OrderSyncService.java                     # 核心同步编排服务
│       ├── SyncScheduler.java                         # 定时调度器（每天10点）
│       ├── DataTransformService.java                 # 数据转换服务
│       └── SyncResult.java                           # 同步结果汇总
```

---

## 更新记录

### v1.7.0 - 2026-10-09 - 定时同步功能

**新增功能:**
- 新增 `SyncScheduler` 定时调度器，每天早上10点自动推送T+调拨单
- 启动类添加 `@EnableScheduling` 注解开启定时任务
- cron表达式: `0 0 10 * * ?`（每天10:00:00执行）
- 定时任务和手动触发共用同一套逻辑，互不冲突
- 定时任务有异常保护，不会因单次失败影响下次执行

### v1.6.0 - 2026-10-09 - T+调拨单创建Bug修复

**修复问题:**
- 修复 `Quantity` 字段类型：String → Double（T+ API要求数字类型）
- 修复成功判断逻辑：改为判断 `code=="0"`（原逻辑检查`"error"`字段，T+返回`code:999`误判为成功）
- 添加 `@JsonInclude(NON_NULL)` 注解，null字段不再序列化到JSON
- 移除 `VoucherType` 和 `Code` 字段（T+不需要）
- 修复 `VoucherDate` 为null时自动取当天日期
- 修复 `Memo` 中供应商为null时不再拼接"null"字符串
- 新增完整请求体和响应体日志输出

### v1.5.0 - 2026-10-09 - 配置填入与接口简化

**配置完成:**
- 填入T+全部凭证（appKey/appSecret/bookId/certificate/messageSecret）
- 业务类型固定为26（同价调拨）
- 调出仓库=02（分割车间），调入仓库=03（冻库）
- 服务端口改为8090（8080被占用）
- 添加UTF-8编码配置，解决中文乱码
- 部署到云服务器（公网IP: 123.207.55.49）
- 在畅云管家开放8090端口
- 用NSSM注册为Windows服务（TplusSync）
- T+开放平台配置回调地址

**接口简化:**
- 移除 `unit` 字段（固定为kg）
- 必填字段精简为4个：orderNo、foodCode、foodName、orderCount
- supplierName、planReceivingTime 改为可选

### v1.4.0 - 2026-10-09 - 部署包与Postman集合

**新增:**
- 新增 `部署包/` 目录，包含install.bat、uninstall.bat、JAR包、NSSM工具
- 新增 `logback-spring.xml` 日志配置（4个日志文件 + 每日切割 + 保留30天）
- 新增 Postman集合JSON文件（6个接口预配置）
- JSON输出格式化（indent-output）
- items字段自动解析（不再有转义字符）

### v1.3.0 - 2026-10-09 - 架构改为推送模式

**架构变更:**
- 删除 `SourceSystemClient`、`SourceSystemProperties`（不再主动取数）
- 删除 `LoginRequest`、`LoginResponse`（不再需要登录）
- 新增 `ReceiveController` — 接收接口方推送的订单数据
- 新增 `OrderRecord` 实体类 — H2数据库存储
- 新增 `OrderRecordRepository` — JPA数据访问层
- `OrderSyncService` 改为从数据库取数据推送T+
- pom.xml 新增H2数据库 + JPA依赖
- application.yml 移除源系统配置，新增H2配置

### v1.2.0 - 2026-09-29 - 接收接口开发

**新增功能:**
- 新增 `ReceiveController`（POST /receive/order 接收单条，/receive/orders 批量）
- 新增 `OrderRecord` H2实体类（自动建表）
- 新增 `OrderRecordRepository` 数据访问层
- 新增查询接口（/receive/orders、/receive/pending、/receive/status）
- 新增手动触发同步接口（/sync/pending）

### v1.1.0 - 2026-09-22 - T+动态Token认证

**新增功能:**
- 新增 `EncryptionUtil` — T+消息AES解密
- 新增 `TPlusMessage` DTO — T+平台推送消息结构
- 新增 `TPlusMessageType` 枚举 — 消息类型
- 新增 `TPlusCallbackController` — T+回调控制器（POST /）
- 新增 `AppTicketHolder` — 静态存储appTicket
- 重构 `TplusTransferClient` — 动态Token管理（appTicket→generateToken→accessToken）
- 参照 ProductCostCalculatorSystem 项目实现

### v1.0.0 - 2026-09-22 - 初始版本

**新增功能:**
- 创建Spring Boot 2.7.18项目骨架
- 实现源系统HTTP客户端（登录+获取订单）
- 实现T+调拨单创建客户端
- 实现数据转换服务（源订单→T+调拨单DTO）
- 实现核心同步编排服务
- 实现REST接口控制器
- 所有代码添加中文注释
