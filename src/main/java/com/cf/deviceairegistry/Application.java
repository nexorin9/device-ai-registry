package com.cf.deviceairegistry;

import com.cf.deviceairegistry.config.ApplicationProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableAsync;

/**
 * 医疗设备 AI 算法可信注册与变更追溯系统 —— Spring Boot 启动入口。
 *
 * <p>本入口仅负责引导 Spring 上下文；启动期凭据 / DLQ / DB 目录的硬性自检
 * 在 {@link com.cf.deviceairegistry.config.Bootstrap} 中以 {@code fail-fast}
 * 形式完成，任一项缺失会立即以非零状态退出（System.exit(1)），绝不静默启动到一半。</p>
 */
@SpringBootApplication
@EnableConfigurationProperties(ApplicationProperties.class)
@EnableAsync
public class Application {

    public static void main(String[] args) {
        System.setProperty("spring.config.name", "application");
        SpringApplication.run(Application.class, args);
    }
}