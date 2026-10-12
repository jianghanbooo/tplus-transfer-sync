package com.tplus.integration;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.web.client.RestTemplate;

/**
 * T+调拨单数据同步对接程序启动类
 * <p>
 * 该程序接收接口方推送的订单数据，存入H2数据库后定时/手动触发推送T+调拨单。
 * 核心流程: 接口方推送订单 → 存入数据库 → 定时(每天10点)/手动触发 → 数据转换 → 调用T+调拨单创建接口
 * </p>
 */
@SpringBootApplication
@EnableScheduling
public class TplusIntegrationApplication {

    public static void main(String[] args) {
        SpringApplication.run(TplusIntegrationApplication.class, args);
    }

    /**
     * 注册RestTemplate Bean用于HTTP调用
     *
     * @return RestTemplate实例
     */
    @Bean
    public RestTemplate restTemplate() {
        return new RestTemplate();
    }
}
