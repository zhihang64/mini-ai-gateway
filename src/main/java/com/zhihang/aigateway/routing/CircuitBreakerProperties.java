package com.zhihang.aigateway.routing;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Data
@Component
@ConfigurationProperties(prefix = "gateway.circuit-breaker")
public class CircuitBreakerProperties {

    /** 滑动窗口大小（最近 N 次调用） */
    private int windowSize = 10;

    /** 触发熔断的最小样本数，避免冷启动 1 次失败就熔断 */
    private int minimumCalls = 4;

    /** 失败率阈值（0.5 表示 50%） */
    private double failureRateThreshold = 0.5;

    /** OPEN 态冷却时长（毫秒），到期后转入 HALF_OPEN */
    private long openStateDurationMs = 15_000L;

    /** HALF_OPEN 态允许放行的最大探测请求数 */
    private int halfOpenMaxPermits = 2;
}
