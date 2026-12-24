package com.zhihang.aigateway.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhihang.aigateway.auth.ApiKeyContext;
import com.zhihang.aigateway.observability.GatewayMetricsRecorder;
import com.zhihang.aigateway.proxy.ChatCompletionRequest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

class PromptCacheServiceTest {

    private StringRedisTemplate redisTemplate;
    private ValueOperations<String, String> valueOps;
    private PromptCacheService cacheService;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redisTemplate = Mockito.mock(StringRedisTemplate.class);
        valueOps = Mockito.mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        cacheService = new PromptCacheService(
                redisTemplate,
                new ObjectMapper(),
                new GatewayMetricsRecorder(new SimpleMeterRegistry()),
                true,
                300,
                10_000
        );
    }

    @Test
    void isolatesCacheKeysAcrossDifferentTenants() {
        ChatCompletionRequest req = deterministicReq("what is kafka");
        String k1 = cacheService.buildCacheKey(1L, req);
        String k2 = cacheService.buildCacheKey(2L, req);
        assertThat(k1).isNotEqualTo(k2);
        assertThat(k1).startsWith("gw:pcache:1:");
        assertThat(k2).startsWith("gw:pcache:2:");
    }

    @Test
    void returnsRedisHitWithoutInvokingUpstream() throws Exception {
        String cachedJson = new ObjectMapper().writeValueAsString(
                new PromptCacheService.CachedEntry(true, "{\"choices\":[{\"message\":{\"content\":\"cached\"}}]}", "mock-primary"));
        when(valueOps.get(anyString())).thenReturn(cachedJson);

        AtomicInteger upstreamCalls = new AtomicInteger(0);
        ResponseEntity<String> resp = cacheService.executeWithCacheAndSingleFlight(
                tenant(1L), deterministicReq("hi"), null, "trace-hit",
                () -> {
                    upstreamCalls.incrementAndGet();
                    return ResponseEntity.ok("{}");
                });

        assertThat(upstreamCalls.get()).isEqualTo(0);
        assertThat(resp.getHeaders().getFirst("X-Gateway-Cache")).isEqualTo("HIT");
        assertThat(resp.getHeaders().getFirst("X-Gateway-Cost-Usd")).isEqualTo("0.000000");
        assertThat(resp.getBody()).contains("cached");
    }

    @Test
    void singleFlightCoalesces20ConcurrentIdenticalRequestsIntoOneUpstreamCall() throws Exception {
        when(valueOps.get(anyString())).thenReturn(null);

        AtomicInteger upstreamCalls = new AtomicInteger(0);
        int concurrency = 20;
        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        List<Future<ResponseEntity<String>>> futures = new ArrayList<>();

        for (int i = 0; i < concurrency; i++) {
            final int idx = i;
            futures.add(pool.submit(() -> {
                startGate.await();
                return cacheService.executeWithCacheAndSingleFlight(
                        tenant(1L), deterministicReq("same-hot-prompt"), null, "trace-sf-" + idx,
                        () -> {
                            upstreamCalls.incrementAndGet();
                            try {
                                Thread.sleep(120);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                            return ResponseEntity.ok()
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .header("X-Gateway-Channel", "mock-primary")
                                    .body("{\"answer\":\"shared\"}");
                        });
            }));
        }

        startGate.countDown();
        int misses = 0;
        int coalesced = 0;
        for (Future<ResponseEntity<String>> f : futures) {
            ResponseEntity<String> resp = f.get();
            assertThat(resp.getStatusCode().value()).isEqualTo(200);
            assertThat(resp.getBody()).contains("shared");
            String outcome = resp.getHeaders().getFirst("X-Gateway-Cache");
            if ("MISS".equals(outcome)) {
                misses++;
            } else if ("COALESCED".equals(outcome)) {
                coalesced++;
            }
        }
        pool.close();

        assertThat(upstreamCalls.get()).isEqualTo(1);
        assertThat(misses).isEqualTo(1);
        assertThat(coalesced).isEqualTo(concurrency - 1);
        assertThat(cacheService.activeInFlightCount()).isEqualTo(0);
    }

    @Test
    void bypassesCacheForNonDeterministicTemperatureOrBypassHeader() {
        ChatCompletionRequest creative = deterministicReq("write a poem");
        creative.setTemperature(0.8);
        assertThat(cacheService.isCacheEligible(creative, null)).isFalse();
        assertThat(cacheService.isCacheEligible(creative, "force")).isTrue();
        assertThat(cacheService.isCacheEligible(deterministicReq("hi"), "bypass")).isFalse();
    }

    private ChatCompletionRequest deterministicReq(String content) {
        ChatCompletionRequest r = new ChatCompletionRequest();
        r.setModel("deepseek-chat");
        r.setTemperature(0.0);
        r.setStream(false);
        r.setMessages(List.of(Map.of("role", "user", "content", content)));
        return r;
    }

    private ApiKeyContext tenant(long id) {
        return ApiKeyContext.builder().id(id).tenantName("t-" + id).status("ACTIVE").build();
    }
}
