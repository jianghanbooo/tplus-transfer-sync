---
title: T+调拨单接口
language_tabs:
  - shell: Shell
  - http: HTTP
  - javascript: JavaScript
  - ruby: Ruby
  - python: Python
  - php: PHP
  - java: Java
  - go: Go
toc_footers: []
includes: []
search: true
code_clipboard: true
highlight_theme: darkula
headingLevel: 2
generator: "@tarslib/widdershins v4.0.30"

---

# T+调拨单接口

称重数据接收与T+调拨单同步接口

Base URLs:

# Authentication

# Default

## POST 1. 推送订单(单条)

POST /receive/order

> Body 请求参数

```json
{
  "orderNo": "20261009143025",
  "items": [
    {
      "foodCode": "SP001",
      "foodName": "白条肉",
      "orderCount": 657.8
    }
  ]
}
```

### 请求参数

|名称|位置|类型|必选|说明|
|---|---|---|---|---|
|Content-Type|header|string| 是 |none|
|body|body|object| 否 |none|
|» orderNo|body|string| 是 |none|
|» items|body|[object]| 是 |none|
|»» foodCode|body|string| 否 |none|
|»» foodName|body|string| 否 |none|
|»» orderCount|body|number| 否 |none|

> 返回示例

> 200 Response

```json
{"code": 200, "msg": "接收成功", "orderNo": "20261009143025"}
```

### 返回结果

|状态码|状态码含义|说明|数据模型|
|---|---|---|---|
|200|[OK](https://tools.ietf.org/html/rfc7231#section-6.3.1)|none|Inline|

### 返回数据结构

状态码 **200**

|名称|类型|必选|约束|中文名|说明|
|---|---|---|---|---|---|
|» code|integer|true|none||none|
|» msg|string|true|none||none|
|» orderNo|string|true|none||none|

# 数据模型

