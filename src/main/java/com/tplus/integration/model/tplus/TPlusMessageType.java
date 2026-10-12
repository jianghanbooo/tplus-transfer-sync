package com.tplus.integration.model.tplus;

import lombok.Getter;

/**
 * T+平台消息类型枚举
 * <p>
 * 定义当前程序需要处理的T+Cloud消息类型。
 * 目前仅需处理APP_TICKET(appTicket推送，用于获取Token)。
 * </p>
 */
@Getter
public enum TPlusMessageType {

    /** appTicket推送消息(用于获取Token，约每10分钟推送一次) */
    APP_TICKET("APP_TICKET", "appTicket推送");

    /** 消息类型编码(与T+开放平台对应) */
    private final String code;

    /** 消息类型描述 */
    private final String description;

    /**
     * 构造函数
     *
     * @param code 消息类型编码
     * @param description 消息类型描述
     */
    TPlusMessageType(String code, String description) {
        this.code = code;
        this.description = description;
    }

    /**
     * 根据消息编码获取消息类型枚举
     *
     * @param code 消息类型编码
     * @return 对应的消息类型枚举，未找到返回null
     */
    public static TPlusMessageType fromCode(String code) {
        if (code == null) {
            return null;
        }
        for (TPlusMessageType type : values()) {
            if (type.code.equals(code)) {
                return type;
            }
        }
        return null;
    }
}
