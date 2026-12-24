package com.zhihang.aigateway.ratelimit;

import com.zhihang.aigateway.auth.ApiKeyContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RateLimitServiceTest {

    @Mock
    private StringRedisTemplate redisTemplate;

    private RateLimitService rateLimitService;

    @BeforeEach
    void setUp() {
        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-24T12:00:00Z"), ZoneId.of("Asia/Shanghai"));
        rateLimitService = new RateLimitService(redisTemplate, fixedClock);
    }

    private ApiKeyContext tenantKey() {
        return ApiKeyContext.builder()
                .id(1L)
                .tenantName("dev-tenant")
                .qpsLimit(10)
                .dailyTokenLimit(1000L)
                .status("ACTIVE")
                .build();
    }

    @Test
    @SuppressWarnings("unchecked")
    void allowsWhenBothQpsAndTokenQuotaPass() {
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(), any(), any(), any()))
                .thenReturn(List.of(1L, 9L, 0L));
        when(redisTemplate.execute(any(RedisScript.class), anyList(), eq("0"), eq("1000"), any()))
                .thenReturn(List.of(1L, 950L));

        RateLimitResult res = rateLimitService.checkBeforeRequest(tenantKey());

        assertThat(res.isAllowed()).isTrue();
        assertThat(res.getLimit()).isEqualTo(10L);
        assertThat(res.getRemaining()).isEqualTo(9L);
    }

    @Test
    @SuppressWarnings("unchecked")
    void rejects429WithRetryAfterWhenQpsExceeded() {
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(), any(), any(), any()))
                .thenReturn(List.of(0L, 0L, 850L));

        RateLimitResult res = rateLimitService.checkBeforeRequest(tenantKey());

        assertThat(res.isAllowed()).isFalse();
        assertThat(res.getReason()).isEqualTo("qps_limit_exceeded");
        assertThat(res.getRetryAfterSeconds()).isEqualTo(1L);
    }

    @Test
    @SuppressWarnings("unchecked")
    void rejects429WhenDailyTokenQuotaExhausted() {
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(), any(), any(), any()))
                .thenReturn(List.of(1L, 9L, 0L));
        when(redisTemplate.execute(any(RedisScript.class), anyList(), eq("0"), eq("1000"), any()))
                .thenReturn(List.of(0L, 0L));

        RateLimitResult res = rateLimitService.checkBeforeRequest(tenantKey());

        assertThat(res.isAllowed()).isFalse();
        assertThat(res.getReason()).isEqualTo("daily_token_quota_exceeded");
        assertThat(res.getRetryAfterSeconds()).isGreaterThan(0L);
    }

    @Test
    @SuppressWarnings("unchecked")
    void deductsActualTokensAfterRequestCompletes() {
        rateLimitService.deductTokens(tenantKey(), 42);

        verify(redisTemplate).execute(
                any(RedisScript.class),
                eq(List.of("gw:rl:tok:1:20261224")),
                eq("42"),
                eq("1000"),
                any()
        );
    }

    @Test
    @SuppressWarnings("unchecked")
    void failsOpenWhenRedisThrows() {
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(), any(), any(), any()))
                .thenThrow(new RuntimeException("redis timeout"));

        RateLimitResult res = rateLimitService.checkBeforeRequest(tenantKey());

        assertThat(res.isAllowed()).isTrue();
    }
}
