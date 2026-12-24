package com.zhihang.aigateway.auth;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhihang.aigateway.entity.ApiKeyEntity;
import com.zhihang.aigateway.mapper.ApiKeyMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 虚拟 API Key 鉴权服务：
 * - 明文计算 SHA-256 哈希，库内与缓存均不落明文
 * - Cache-Aside 模式：先查 Redis（TTL 5min + 随机抖动防雪崩），未命中回源 MySQL
 * - 空值缓存防穿透：不存在的 Key 写入 __NULL__ 哨兵（TTL 60s）
 * - Redis 故障时降级直连 MySQL，保障主链路可用
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ApiKeyAuthService {

    static final String CACHE_PREFIX = "gw:key:";
    static final String NULL_SENTINEL = "__NULL__";
    private static final long BASE_TTL_SECONDS = 300L;
    private static final long NULL_TTL_SECONDS = 60L;

    private final ApiKeyMapper apiKeyMapper;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    public Optional<ApiKeyContext> authenticate(String rawKey) {
        if (rawKey == null || rawKey.isBlank()) {
            return Optional.empty();
        }
        String keyHash = sha256Hex(rawKey.trim());
        String cacheKey = CACHE_PREFIX + keyHash;

        // 1. 先查 Redis 缓存
        String cached = safeRedisGet(cacheKey);
        if (NULL_SENTINEL.equals(cached)) {
            return Optional.empty();
        }
        if (cached != null) {
            try {
                ApiKeyContext ctx = objectMapper.readValue(cached, ApiKeyContext.class);
                return ctx.isActive() ? Optional.of(ctx) : Optional.empty();
            } catch (Exception e) {
                log.warn("Failed to deserialize cached API key context for hash prefix {}, falling back to MySQL",
                        keyHash.substring(0, 8), e);
            }
        }

        // 2. 缓存未命中，回源 MySQL
        ApiKeyEntity entity = apiKeyMapper.selectOne(
                Wrappers.<ApiKeyEntity>lambdaQuery().eq(ApiKeyEntity::getKeyHash, keyHash)
        );
        if (entity == null) {
            safeRedisSet(cacheKey, NULL_SENTINEL, Duration.ofSeconds(NULL_TTL_SECONDS));
            return Optional.empty();
        }

        ApiKeyContext ctx = toContext(entity);
        long jitterSeconds = ThreadLocalRandom.current().nextLong(0, 31);
        try {
            String json = objectMapper.writeValueAsString(ctx);
            safeRedisSet(cacheKey, json, Duration.ofSeconds(BASE_TTL_SECONDS + jitterSeconds));
        } catch (Exception e) {
            log.warn("Failed to serialize API key context for cache", e);
        }

        return ctx.isActive() ? Optional.of(ctx) : Optional.empty();
    }

    public void evictByRawKey(String rawKey) {
        if (rawKey == null || rawKey.isBlank()) {
            return;
        }
        evictByHash(sha256Hex(rawKey.trim()));
    }

    public void evictByHash(String keyHash) {
        if (keyHash == null || keyHash.isBlank()) {
            return;
        }
        String cacheKey = CACHE_PREFIX + keyHash;
        try {
            redisTemplate.delete(cacheKey);
        } catch (Exception e) {
            log.warn("Redis delete failed for key cache eviction: {}", e.getMessage());
        }
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", e);
        }
    }

    private ApiKeyContext toContext(ApiKeyEntity entity) {
        return ApiKeyContext.builder()
                .id(entity.getId())
                .tenantName(entity.getTenantName())
                .keyPrefix(entity.getKeyPrefix())
                .qpsLimit(entity.getQpsLimit())
                .dailyTokenLimit(entity.getDailyTokenLimit())
                .allowedModels(parseStringList(entity.getAllowedModels()))
                .allowedMcpTools(parseStringList(entity.getAllowedMcpTools()))
                .status(entity.getStatus())
                .build();
    }

    private List<String> parseStringList(String json) {
        if (json == null || json.isBlank()) {
            return Collections.emptyList();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<>() {
            });
        } catch (Exception e) {
            log.warn("Failed to parse JSON array '{}': {}", json, e.getMessage());
            return Collections.emptyList();
        }
    }

    private String safeRedisGet(String key) {
        try {
            return redisTemplate.opsForValue().get(key);
        } catch (Exception e) {
            log.warn("Redis unavailable during key lookup, degrading to MySQL: {}", e.getMessage());
            return null;
        }
    }

    private void safeRedisSet(String key, String value, Duration ttl) {
        try {
            redisTemplate.opsForValue().set(key, value, ttl);
        } catch (Exception e) {
            log.warn("Redis unavailable during key cache write: {}", e.getMessage());
        }
    }
}
