# T+调拨单数据同步对接方案

## Context

项目目录下有三个接口文档（登录、请求单据、单据回传），属于一个称重/采购验收系统。需求是：调用该系统的"请求单据接口"获取今日订单数据，然后将订单中的物资明细转换后，通过畅捷通T+cloud的调拨单创建接口，在T+中新增调拨单。

**整体数据流：**
```
称重系统(plug_login.do) → 获取今日订单(plug_requestOrder_today.do) → 数据转换 → T+调拨单创建(TransVoucherOpenApi/Create)
```

**字段映射关系：**
| 源订单字段 | T+调拨单字段 | 说明 |
|---|---|---|
| `orderNo` | `dto.ExternalCode` | 外部单号，需唯一 |
| `planReceivingTime` | `dto.VoucherDate` | 单据日期 |
| `items[].foodCode` | `TransDetails[].Inventory.Code` | 存货编码 |
| `items[].unit` | `TransDetails[].Unit.Name` | 计量单位 |
| `items[].orderCount` | `TransDetails[].Quantity` | 数量 |
| 配置项(占位) | `dto.BusiType.Code` | 26=同价调拨/27=异价调拨 |
| 配置项(占位) | `dto.OutWarehouse.Code` | 调出仓库编码 |
| 配置项(占位) | `dto.InWarehouse.Code` | 调入仓库编码 |
| 固定值 | `dto.VoucherType.Code` | ST1031(调拨单) |

## 技术选型

- Java 8 + Spring Boot 2.7.x (企业级兼容性)
- Maven 构建工具
- RestTemplate / WebClient 进行HTTP调用
- Jackson 进行JSON序列化
- Lombok 简化实体类

## 项目结构

```
称-T+接口/
├── pom.xml
├── src/main/java/com/tplus/integration/
│   ├── TplusIntegrationApplication.java          # Spring Boot启动类
│   ├── config/
│   │   ├── SourceSystemProperties.java             # 源系统配置属性(@ConfigurationProperties)
│   │   └── TplusApiProperties.java                 # T+API配置属性
│   ├── client/
│   │   ├── SourceSystemClient.java                 # 调用源系统接口(登录+获取订单)
│   │   └── TplusTransferClient.java                # 调用T+调拨单创建接口
│   ├── model/
│   │   ├── source/
│   │   │   ├── LoginRequest.java                   # 登录请求{account,password}
│   │   │   ├── LoginResponse.java                  # 登录响应{code,msg,data:{uid,uname}}
│   │   │   ├── OrderListResponse.java              # 订单列表响应{code,msg,data[]}
│   │   │   ├── OrderInfo.java                      # 单条订单(supplierName,orderNo,items等)
│   │   │   └── OrderItem.java                      # 订单明细(foodCode,foodName,unit,orderCount等)
│   │   └── tplus/
│   │       ├── TransferVoucherDTO.java             # T+调拨单DTO(ExternalCode,BusiType,Warehouse,TransDetails)
│   │       ├── TransferDetail.java                 # 调拨明细(Inventory,Quantity,Unit)
│   │       ├── CodeObject.java                     # 通用{Code:"xxx"}嵌套对象
│   │       └── TransferVoucherRequest.java         # 包装{dto: TransferVoucherDTO}
│   ├── service/
│   │   ├── OrderSyncService.java                   # 核心同步编排:登录→获取订单→转换→创建调拨单
│   │   └── DataTransformService.java               # 数据转换:源订单→T+调拨单DTO
│   └── controller/
│       └── SyncController.java                     # REST接口触发同步 POST /sync/today
├── src/main/resources/
│   └── application.yml                             # 所有配置项(含占位值)
```

## 实现步骤

### Step 1: 创建Spring Boot项目骨架
- 使用 `create-spring-boot-java-project` skill 创建Maven项目
- GroupId: `com.tplus`, ArtifactId: `integration`
- Java 8, Spring Boot 2.7.x

### Step 2: 配置文件 application.yml
所有不确定的值用占位符，用户后续替换：
```yaml
source:
  system:
    base-url: https://your-source-system.com   # 【占位】源系统地址
    account: your_account                       # 【占位】登录账号
    password: your_password                      # 【占位】登录密码
    org-id: '4'                                  # 【占位】机构ID

tplus:
  api:
    base-url: https://openapi.chanjet.com
    app-key: your_app_key                        # 【占位】T+开放平台appKey
    app-secret: your_app_secret                  # 【占位】T+开放平台appSecret
    open-token: your_open_token                  # 【占位】T+开放平台token
    transfer:
      busi-type-code: '26'                       # 【占位】业务类型 26=同价调拨 27=异价调拨
      out-warehouse-code: '01'                   # 【占位】调出仓库编码
      in-warehouse-code: '02'                    # 【占位】调入仓库编码
```

### Step 3: 源系统数据模型
按接口文档定义Java实体类：
- `LoginRequest`: {account, password}
- `LoginResponse`: {code, msg, data:{uid, uname}}
- `OrderListResponse`: {code, msg, data:[OrderInfo]}
- `OrderInfo`: {supplierName, orderNo, planReceivingTime, id, items:[OrderItem], ...}
- `OrderItem`: {foodId, foodCode, foodName, unit, orderCount, is_weigh, price, money, ...}

### Step 4: T+调拨单数据模型
按T+API文档定义：
- `TransferVoucherRequest`: {dto: TransferVoucherDTO}
- `TransferVoucherDTO`: {ExternalCode, VoucherType:{Code}, VoucherDate, BusiType:{Code}, OutWarehouse:{Code}, InWarehouse:{Code}, Memo, TransDetails:[TransferDetail]}
- `TransferDetail`: {Inventory:{Code}, Quantity, Unit:{Name}}
- `CodeObject`: {Code} — 通用嵌套对象

### Step 5: SourceSystemClient
- `login()`: POST {base-url}/plug_login.do → 返回LoginResponse
- `getTodayOrders(orgId)`: GET {base-url}/plug_requestOrder_today.do?orgId={orgId} → 返回OrderListResponse

### Step 6: TplusTransferClient
- `createTransferVoucher(TransferVoucherRequest)`: POST {base-url}/tplus/api/v2/TransVoucherOpenApi/Create
  - Headers: appKey, appSecret, openToken, Content-Type: application/json
  - 返回创建结果

### Step 7: DataTransformService
- `transform(OrderInfo) → TransferVoucherRequest`
- 映射逻辑：
  - `orderNo` → `ExternalCode`（加前缀"SRC-"保证唯一性）
  - `planReceivingTime` → `VoucherDate`（格式化为yyyy-MM-dd）
  - 遍历`items`，每条生成一个`TransferDetail`：
    - `foodCode` → `Inventory.Code`
    - `orderCount` → `Quantity`（转字符串）
    - `unit` → `Unit.Name`
  - 固定值：`VoucherType.Code = "ST1031"`
  - 从配置取：`BusiType.Code`, `OutWarehouse.Code`, `InWarehouse.Code`
  - `Memo` = 源订单备注信息（如"同步自订单:{orderNo}"）

### Step 8: OrderSyncService
核心编排逻辑：
1. 调用`SourceSystemClient.login()`获取登录结果
2. 用返回的`uid`作为`orgId`，调用`getTodayOrders()`
3. 遍历订单列表，对每条订单调用`DataTransformService.transform()`
4. 对转换后的调拨单DTO调用`TplusTransferClient.createTransferVoucher()`
5. 记录每条订单的同步结果（成功/失败+原因）
6. 返回汇总结果

### Step 9: SyncController
- `POST /sync/today`: 触发今日订单同步，返回同步结果汇总

### Step 10: 所有新增文件添加中文注释
按用户要求：类、方法、变量均添加中文注释。

## 验证方式
1. 启动Spring Boot应用
2. 填入application.yml中的真实配置值后重启
3. 发送 `POST http://localhost:8080/sync/today`
4. 检查返回的同步结果汇总（成功/失败计数+详情）
5. 登录T+系统查看调拨单是否创建成功
