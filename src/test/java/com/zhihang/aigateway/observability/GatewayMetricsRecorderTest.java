package com.zhihang.aigateway.observability;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class GatewayMetricsRecorderTest {

    @Test
    void recordsGoldenSignalCountersAndTimers() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        GatewayMetricsRecorder recorder = new GatewayMetricsRecorder(registry);

        recorder.recordRequest("CHAT", "deepseek-chat", "mock-backup", 200, true, 45, 180, 120, 80);
        recorder.recordRateLimitRejected("qps_limit_exceeded");
        recorder.recordMcpSecurityBlocked("ssrf", "kb_search");

        assertThat(registry.get("gateway_requests_total")
                .tag("channel", "mock-backup")
                .tag("fallback", "true")
                .counter().count()).isEqualTo(1.0);
        assertThat(registry.get("gateway_tokens_total")
                .tag("direction", "prompt").counter().count()).isEqualTo(120.0);
        assertThat(registry.get("gateway_tokens_total")
                .tag("direction", "completion").counter().count()).isEqualTo(80.0);
        assertThat(registry.get("gateway_ttft_seconds").timer().count()).isEqualTo(1L);
        assertThat(registry.get("gateway_rate_limit_rejected_total")
                .tag("reason", "qps_limit_exceeded").counter().count()).isEqualTo(1.0);
        assertThat(registry.get("gateway_mcp_blocked_total")
                .tag("reason", "ssrf").counter().count()).isEqualTo(1.0);
    }
}
