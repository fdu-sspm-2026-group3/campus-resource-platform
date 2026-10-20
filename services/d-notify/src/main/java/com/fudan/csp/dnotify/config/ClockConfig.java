package com.fudan.csp.dnotify.config;

import java.time.Clock;
import java.time.ZoneId;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 注入 {@link Clock}，禁止业务代码直接调用 {@code Instant.now()}。
 *
 * <p>依据 AGENTS.md R-21：定时发送、超时判定必须可测试，
 * 测试中用 {@code Clock.fixed(...)} 替换即可控制时间。</p>
 */
@Configuration
public class ClockConfig {

    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    @Bean
    public Clock clock() {
        return Clock.system(ZONE);
    }
}
