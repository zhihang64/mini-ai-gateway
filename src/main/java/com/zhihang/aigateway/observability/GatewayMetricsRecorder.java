package com.zhihang.aigateway.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/**
 * Micrometer / Prometheus 四黄金指标埋点（流量、错误率、延迟、限流/安全拦截）：
 * 暴露于 GET /actuator/prometheus，可直接接入 Grafana 监控看板。
 */
@Component
@RequiredArgsConstructor
public class GatewayMetricsRecorder {

    private final MeterRegistry meterRegistry;

    public void recordRequest(String type, String model, String channel, int httpStatus,
                              boolean fallbackUsed, Integer ttftMs, int totalLatencyMs,
                              int promptTokens, int completionTokens) {
        String safeModel = model != null ? model : "unknown";
        String safeChannel = channel != null ? channel : "none";
        String statusClass = (httpStatus / 100) + "xx";

        Counter.builder("gateway_requests_total")
                .description("Total requests processed by Mini AI Gateway")
                .tag("type", type)
                .tag("model", safeModel)
                .tag("channel", safeChannel)
                .tag("status_class", statusClass)
                .tag("fallback", String.valueOf(fallbackUsed))
                .register(meterRegistry)
                .increment();

        Timer.builder("gateway_latency_seconds")
                .description("End-to-end gateway request latency")
                .publishPercentiles(0.5, 0.95, 0.99)
                .tag("type", type)
                .tag("model", safeModel)
                .register(meterRegistry)
                .record(Math.max(0, totalLatencyMs), TimeUnit.MILLISECONDS);

        if (ttftMs != null && ttftMs >= 0) {
            Timer.builder("gateway_ttft_seconds")
                    .description("Time to first token for LLM streaming responses")
                    .publishPercentiles(0.5, 0.95, 0.99)
                    .tag("model", safeModel)
                    .tag("channel", safeChannel)
                    .register(meterRegistry)
                    .record(ttftMs, TimeUnit.MILLISECONDS);
        }

        if (promptTokens > 0) {
            Counter.builder("gateway_tokens_total")
                    .description("Total LLM tokens consumed")
                    .tag("direction", "prompt")
                    .tag("model", safeModel)
                    .register(meterRegistry)
                    .increment(promptTokens);
        }
        if (completionTokens > 0) {
            Counter.builder("gateway_tokens_total")
                    .description("Total LLM tokens consumed")
                    .tag("direction", "completion")
                    .tag("model", safeModel)
                    .register(meterRegistry)
                    .increment(completionTokens);
        }
    }

    public void recordRateLimitRejected(String reason) {
        Counter.builder("gateway_rate_limit_rejected_total")
                .description("Requests rejected by Redis Lua rate limiter")
                .tag("reason", reason != null ? reason : "unknown")
                .register(meterRegistry)
                .increment();
    }

    public void recordMcpSecurityBlocked(String reason, String toolName) {
        Counter.builder("gateway_mcp_blocked_total")
                .description("MCP tool calls blocked by security policies")
                .tag("reason", reason)
                .tag("tool", toolName != null ? toolName : "unknown")
                .register(meterRegistry)
                .increment();
    }

    public void recordCacheEvent(String outcome) {
        Counter.builder("gateway_cache_events_total")
                .description("Prompt cache and SingleFlight coalescing events")
                .tag("outcome", outcome != null ? outcome : "unknown")
                .register(meterRegistry)
                .increment();
    }

    public void recordGuardrailEvent(String action, String rule) {
        Counter.builder("gateway_guardrail_events_total")
                .description("Prompt guardrail injection blocks and PII redactions")
                .tag("action", action != null ? action : "unknown")
                .tag("rule", rule != null ? rule : "unknown")
                .register(meterRegistry)
                .increment();
    }

    public void recordCostUsd(String model, double costUsd) {
        if (costUsd <= 0.0) {
            return;
        }
        Counter.builder("gateway_cost_usd_total")
                .description("Estimated LLM token spend in USD")
                .tag("model", model != null ? model : "unknown")
                .register(meterRegistry)
                .increment(costUsd);
    }
}
