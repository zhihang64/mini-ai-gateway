package com.zhihang.aigateway.observability;

import com.zhihang.aigateway.entity.GatewayTraceEntity;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ObservabilityQueryControllerTest {

    private GatewayTraceEntity row(int status, boolean fallback, int ttft, int latency, int pt, int ct) {
        GatewayTraceEntity e = new GatewayTraceEntity();
        e.setHttpStatus(status);
        e.setFallbackUsed(fallback);
        e.setTtftMs(ttft);
        e.setTotalLatencyMs(latency);
        e.setPromptTokens(pt);
        e.setCompletionTokens(ct);
        return e;
    }

    @Test
    void computesPercentilesSuccessRateAndTokenTotalsAccurately() {
        List<GatewayTraceEntity> rows = List.of(
                row(200, false, 30, 100, 10, 5),
                row(200, false, 40, 200, 20, 10),
                row(200, true, 50, 300, 30, 15),
                row(502, true, 60, 400, 0, 0)
        );

        Map<String, Object> summary = ObservabilityQueryController.computeSummary(1L, 24, rows);

        assertThat(summary.get("totalRequests")).isEqualTo(4);
        assertThat(summary.get("successRate")).isEqualTo(0.75);
        assertThat(summary.get("fallbackCount")).isEqualTo(2);
        assertThat(summary.get("avgTtftMs")).isEqualTo(45L);
        assertThat(summary.get("p50LatencyMs")).isEqualTo(200);
        assertThat(summary.get("p95LatencyMs")).isEqualTo(400);
        assertThat(summary.get("totalPromptTokens")).isEqualTo(60L);
        assertThat(summary.get("totalCompletionTokens")).isEqualTo(30L);
    }
}
