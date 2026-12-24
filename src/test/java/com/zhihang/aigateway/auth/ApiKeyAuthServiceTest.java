package com.zhihang.aigateway.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhihang.aigateway.entity.ApiKeyEntity;
import com.zhihang.aigateway.mapper.ApiKeyMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ApiKeyAuthServiceTest {

    @Mock
    private ApiKeyMapper apiKeyMapper;

    @Mock
    private StringRedisTemplate redisTemplate;

    @Mock
    private ValueOperations<String, String> valueOps;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private ApiKeyAuthService authService;

    @BeforeEach
    void setUp() {
        authService = new ApiKeyAuthService(apiKeyMapper, redisTemplate, objectMapper);
    }

    @Test
    void cacheHitSkipsMySqlQuery() throws Exception {
        String rawKey = "sk-gw-dev-2026";
        String cacheKey = ApiKeyAuthService.CACHE_PREFIX + ApiKeyAuthService.sha256Hex(rawKey);
        ApiKeyContext cachedCtx = ApiKeyContext.builder()
                .id(1L)
                .tenantName("dev-tenant")
                .keyPrefix("sk-gw-dev")
                .qpsLimit(20)
                .dailyTokenLimit(1000000L)
                .allowedModels(List.of("deepseek-chat"))
                .allowedMcpTools(List.of("kb_search"))
                .status("ACTIVE")
                .build();

        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.get(cacheKey)).thenReturn(objectMapper.writeValueAsString(cachedCtx));

        Optional<ApiKeyContext> result = authService.authenticate(rawKey);

        assertThat(result).isPresent();
        assertThat(result.get().getTenantName()).isEqualTo("dev-tenant");
        assertThat(result.get().allowsModel("deepseek-chat")).isTrue();
        assertThat(result.get().allowsModel("other-model")).isFalse();
        verify(apiKeyMapper, never()).selectOne(any());
    }

    @Test
    void cacheMissLoadsFromMySqlAndWritesCache() {
        String rawKey = "sk-gw-dev-2026";
        String keyHash = ApiKeyAuthService.sha256Hex(rawKey);
        String cacheKey = ApiKeyAuthService.CACHE_PREFIX + keyHash;

        ApiKeyEntity entity = new ApiKeyEntity();
        entity.setId(1L);
        entity.setTenantName("dev-tenant");
        entity.setKeyPrefix("sk-gw-dev");
        entity.setKeyHash(keyHash);
        entity.setQpsLimit(20);
        entity.setDailyTokenLimit(1000000L);
        entity.setAllowedModels("[\"deepseek-chat\",\"gpt-4o-mini\"]");
        entity.setAllowedMcpTools("[\"kb_search\"]");
        entity.setStatus("ACTIVE");

        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.get(cacheKey)).thenReturn(null);
        when(apiKeyMapper.selectOne(any())).thenReturn(entity);

        Optional<ApiKeyContext> result = authService.authenticate(rawKey);

        assertThat(result).isPresent();
        assertThat(result.get().getAllowedModels()).containsExactly("deepseek-chat", "gpt-4o-mini");
        verify(valueOps).set(eq(cacheKey), any(String.class), any(Duration.class));
    }

    @Test
    void missingKeyWritesNullSentinelAndBlocksPenetration() {
        String rawKey = "sk-non-existent";
        String cacheKey = ApiKeyAuthService.CACHE_PREFIX + ApiKeyAuthService.sha256Hex(rawKey);

        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.get(cacheKey)).thenReturn(null);
        when(apiKeyMapper.selectOne(any())).thenReturn(null);

        assertThat(authService.authenticate(rawKey)).isEmpty();
        verify(valueOps).set(eq(cacheKey), eq(ApiKeyAuthService.NULL_SENTINEL), eq(Duration.ofSeconds(60)));
    }

    @Test
    void nullSentinelHitSkipsMySql() {
        String rawKey = "sk-non-existent";
        String cacheKey = ApiKeyAuthService.CACHE_PREFIX + ApiKeyAuthService.sha256Hex(rawKey);

        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.get(cacheKey)).thenReturn(ApiKeyAuthService.NULL_SENTINEL);

        assertThat(authService.authenticate(rawKey)).isEmpty();
        verify(apiKeyMapper, never()).selectOne(any());
    }

    @Test
    void redisFailureDegradesGracefullyToMySql() {
        String rawKey = "sk-gw-dev-2026";
        String keyHash = ApiKeyAuthService.sha256Hex(rawKey);
        ApiKeyEntity entity = new ApiKeyEntity();
        entity.setId(1L);
        entity.setTenantName("dev-tenant");
        entity.setKeyHash(keyHash);
        entity.setAllowedModels("[\"deepseek-chat\"]");
        entity.setStatus("ACTIVE");

        when(redisTemplate.opsForValue()).thenThrow(new RuntimeException("redis down"));
        when(apiKeyMapper.selectOne(any())).thenReturn(entity);

        Optional<ApiKeyContext> result = authService.authenticate(rawKey);
        assertThat(result).isPresent();
        assertThat(result.get().getTenantName()).isEqualTo("dev-tenant");
    }
}
