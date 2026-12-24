package com.zhihang.aigateway.observability;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.zhihang.aigateway.common.ApiResponse;
import com.zhihang.aigateway.entity.GatewayTraceEntity;
import com.zhihang.aigateway.mapper.GatewayTraceMapper;
import com.zhihang.aigateway.billing.ModelCostCalculator;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 可观测聚合查询接口：
 * 查询条件 (api_key_id, created_at >= ?) 精准命中复合索引 idx_key_created。
 */
@RestController
@RequestMapping("/api/admin/traces")
@RequiredArgsConstructor
public class ObservabilityQueryController {

    private final GatewayTraceMapper traceMapper;
    private final ModelCostCalculator costCalculator;

    @GetMapping("/summary")
    public ApiResponse<Map<String, Object>> summary(
            @RequestParam Long apiKeyId,
            @RequestParam(defaultValue = "24") int hours) {
        int clampedHours = Math.max(1, Math.min(hours, 24 * 30));
        LocalDateTime since = LocalDateTime.now().minusHours(clampedHours);

        List<GatewayTraceEntity> rows = traceMapper.selectList(
                Wrappers.<GatewayTraceEntity>lambdaQuery()
                        .eq(GatewayTraceEntity::getApiKeyId, apiKeyId)
                        .ge(GatewayTraceEntity::getCreatedAt, since)
                        .orderByDesc(GatewayTraceEntity::getCreatedAt)
                        .last("LIMIT 10000")
        );
        return ApiResponse.ok(computeSummary(apiKeyId, clampedHours, rows, costCalculator));
    }

    @GetMapping("/recent")
    public ApiResponse<List<GatewayTraceEntity>> recent(
            @RequestParam Long apiKeyId,
            @RequestParam(defaultValue = "20") int limit) {
        int clampedLimit = Math.max(1, Math.min(limit, 100));
        List<GatewayTraceEntity> rows = traceMapper.selectList(
                Wrappers.<GatewayTraceEntity>lambdaQuery()
                        .eq(GatewayTraceEntity::getApiKeyId, apiKeyId)
                        .orderByDesc(GatewayTraceEntity::getCreatedAt)
                        .last("LIMIT " + clampedLimit)
        );
        return ApiResponse.ok(rows);
    }

    static Map<String, Object> computeSummary(Long apiKeyId, int hours, List<GatewayTraceEntity> rows) {
        return computeSummary(apiKeyId, hours, rows, new ModelCostCalculator());
    }

    static Map<String, Object> computeSummary(Long apiKeyId, int hours, List<GatewayTraceEntity> rows,
                                              ModelCostCalculator costCalculator) {
        int total = rows.size();
        int success = 0;
        int fallbacks = 0;
        long totalPromptTokens = 0;
        long totalCompletionTokens = 0;
        long ttftSum = 0;
        int ttftCount = 0;
        int[] latencies = new int[total];
        java.math.BigDecimal totalCostUsd = java.math.BigDecimal.ZERO;

        for (int i = 0; i < total; i++) {
            GatewayTraceEntity r = rows.get(i);
            if (r.getHttpStatus() != null && r.getHttpStatus() >= 200 && r.getHttpStatus() < 300) {
                success++;
            }
            if (Boolean.TRUE.equals(r.getFallbackUsed())) {
                fallbacks++;
            }
            int pt = r.getPromptTokens() != null ? r.getPromptTokens() : 0;
            int ct = r.getCompletionTokens() != null ? r.getCompletionTokens() : 0;
            totalPromptTokens += pt;
            totalCompletionTokens += ct;
            if (pt > 0 || ct > 0) {
                totalCostUsd = totalCostUsd.add(costCalculator.calculateUsd(r.getModelName(), pt, ct));
            }
            if (r.getTtftMs() != null) {
                ttftSum += r.getTtftMs();
                ttftCount++;
            }
            latencies[i] = r.getTotalLatencyMs() != null ? r.getTotalLatencyMs() : 0;
        }

        Arrays.sort(latencies);
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("apiKeyId", apiKeyId);
        summary.put("windowHours", hours);
        summary.put("totalRequests", total);
        summary.put("successRate", total == 0 ? 1.0 : Math.round((success * 10000.0) / total) / 10000.0);
        summary.put("fallbackCount", fallbacks);
        summary.put("avgTtftMs", ttftCount == 0 ? 0 : Math.round((double) ttftSum / ttftCount));
        summary.put("p50LatencyMs", percentile(latencies, 0.50));
        summary.put("p95LatencyMs", percentile(latencies, 0.95));
        summary.put("p99LatencyMs", percentile(latencies, 0.99));
        summary.put("totalPromptTokens", totalPromptTokens);
        summary.put("totalCompletionTokens", totalCompletionTokens);
        summary.put("estimatedCostUsd", totalCostUsd.setScale(6, java.math.RoundingMode.HALF_UP));
        return summary;
    }

    static int percentile(int[] sorted, double p) {
        if (sorted.length == 0) {
            return 0;
        }
        int idx = (int) Math.ceil(p * sorted.length) - 1;
        idx = Math.max(0, Math.min(idx, sorted.length - 1));
        return sorted[idx];
    }
}
