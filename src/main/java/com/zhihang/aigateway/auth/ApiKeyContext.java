package com.zhihang.aigateway.auth;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 鉴权通过后的租户虚拟 Key 上下文（同步缓存于 Redis，TTL 5 分钟）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class ApiKeyContext {

    private Long id;
    private String tenantName;
    private String keyPrefix;
    private Integer qpsLimit;
    private Long dailyTokenLimit;
    private List<String> allowedModels;
    private List<String> allowedMcpTools;
    private String status;

    @JsonIgnore
    public boolean isActive() {
        return "ACTIVE".equalsIgnoreCase(status);
    }

    public boolean allowsModel(String model) {
        if (allowedModels == null || allowedModels.isEmpty() || model == null) {
            return false;
        }
        return allowedModels.contains("*") || allowedModels.contains(model);
    }

    public boolean allowsMcpTool(String toolName) {
        if (allowedMcpTools == null || allowedMcpTools.isEmpty() || toolName == null) {
            return false;
        }
        return allowedMcpTools.contains("*") || allowedMcpTools.contains(toolName);
    }
}
