package com.tplus.integration.model.source;

import lombok.Data;
import java.util.List;

/**
 * 源系统订单列表响应体
 * <p>
 * 对应 GET /plug_requestOrder_today.do 的响应体。
 * 字段: code(状态码), msg(异常信息), data(今日订单列表)
 * </p>
 */
@Data
public class OrderListResponse {

    /** 状态码，200表示成功 */
    private int code;

    /** 异常信息 */
    private String msg;

    /** 今日订单列表 */
    private List<OrderInfo> data;
}
