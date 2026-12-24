package com.zhihang.aigateway.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhihang.aigateway.auth.ApiKeyAuthService;
import com.zhihang.aigateway.common.ApiResponse;
import com.zhihang.aigateway.entity.ApiKeyEntity;
import com.zhihang.aigateway.mapper.ApiKeyMapper;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 虚拟 API Key 生命周期管理接口：
 * - 创建时使用 SecureRandom 生成高熵随机 Key，仅本次响应返回一次明文，库内只存 SHA-256 哈希
 * - 禁用时严格遵守 Cache-Aside「先更新 MySQL，再主动删除 Redis 缓存」保证缓存一致性
 */
@RestController
@RequestMapping("/api/admin/keys")
@RequiredArgsConstructor
public class AdminKeyController {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final ApiKeyMapper apiKeyMapper;
    private final ApiKeyAuthService authService;
    private final ObjectMapper objectMapper;

    @GetMapping
    public ApiResponse<List<ApiKeyEntity>> list() {
        List<ApiKeyEntity> rows = apiKeyMapper.selectList(null);
        // 脱敏：列表不暴露完整哈希
        rows.forEach(r -> r.setKeyHash(r.getKeyHash() != null && r.getKeyHash().length() > 12
                ? r.getKeyHash().substring(0, 12) + "..." : "***"));
        return ApiResponse.ok(rows);
    }

    @PostMapping
    public ApiResponse<Map<String, Object>> create(@Valid @RequestBody CreateKeyRequest req) throws Exception {
        byte[] randomBytes = new byte[24];
        SECURE_RANDOM.nextBytes(randomBytes);
        String rawKey = "sk-gw-" + HexFormat.of().formatHex(randomBytes);
        String keyHash = ApiKeyAuthService.sha256Hex(rawKey);

        ApiKeyEntity entity = new ApiKeyEntity();
        entity.setTenantName(req.getTenantName());
        entity.setKeyPrefix(rawKey.substring(0, 14));
        entity.setKeyHash(keyHash);
        entity.setQpsLimit(req.getQpsLimit());
        entity.setDailyTokenLimit(req.getDailyTokenLimit());
        entity.setAllowedModels(objectMapper.writeValueAsString(req.getAllowedModels()));
        entity.setAllowedMcpTools(objectMapper.writeValueAsString(
                req.getAllowedMcpTools() == null ? List.of() : req.getAllowedMcpTools()));
        entity.setStatus("ACTIVE");
        apiKeyMapper.insert(entity);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", entity.getId());
        result.put("tenantName", entity.getTenantName());
        result.put("apiKeyOnce", rawKey);
        result.put("notice", "Store this key safely; plaintext is never persisted and will not be shown again.");
        return ApiResponse.ok(result);
    }

    @PostMapping("/{id}/disable")
    public ApiResponse<Map<String, Object>> disable(@PathVariable Long id) {
        ApiKeyEntity existing = apiKeyMapper.selectById(id);
        if (existing == null) {
            throw new IllegalArgumentException("API key not found: " + id);
        }
        // Cache-Aside 一致性规范：先更库，再删缓存
        existing.setStatus("DISABLED");
        apiKeyMapper.updateById(existing);
        authService.evictByHash(existing.getKeyHash());

        return ApiResponse.ok(Map.of(
                "id", id,
                "status", "DISABLED",
                "cacheEvicted", true
        ));
    }

    @Data
    public static class CreateKeyRequest {
        @NotBlank
        private String tenantName;
        @Min(1)
        private int qpsLimit = 20;
        @Min(100)
        private long dailyTokenLimit = 1_000_000L;
        @NotEmpty
        private List<String> allowedModels;
        private List<String> allowedMcpTools = List.of();
    }
}
