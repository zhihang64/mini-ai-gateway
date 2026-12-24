package com.zhihang.aigateway.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhihang.aigateway.auth.ApiKeyAuthInterceptor;
import com.zhihang.aigateway.auth.ApiKeyContext;
import com.zhihang.aigateway.observability.GatewayMetricsRecorder;
import com.zhihang.aigateway.proxy.ChatCompletionRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * 租户隔离精确 Prompt 缓存 + 进程内 SingleFlight 并发请求合并：
 *
 * 1. 租户强隔离：缓存 Key 包含 apiKeyId，彻底杜绝租户 B 命中租户 A 的私有模型响应
 * 2. 确定性门控：默认仅对非流式且 temperature == null / <= 0 的确定性请求启用缓存（支持 X-Gateway-Cache: bypass / force）
 * 3. SingleFlight 防缓存击穿：使用 ConcurrentHashMap.putIfAbsent + CompletableFuture，
 *    当 N 个相同请求在同一毫秒并发到达且未命中缓存时，仅放行 1 个 Leader 请求打向上游大模型，
 *    其余 N-1 个 Follower 零 OS 线程损耗（Java 21 虚拟线程卸载）共享结果，响应头标明 X-Gateway-Cache: COALESCED
 * 4. 与 PII 脱敏协同：在脱敏后算指纹，Redis 绝不存明文敏感信息，且不同手机号/身份证的模板提问可复用同一份缓存
 */
@Slf4j
@Service
public class PromptCacheService {

    public static final String HEADER_CACHE_STATUS = "X-Gateway-Cache";
    public static final String HEADER_CACHE_CONTROL = "X-Gateway-Cache";
    private static final String REDIS_KEY_PREFIX = "gw:pcache:";

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final GatewayMetricsRecorder metricsRecorder;
    private final boolean enabled;
    private final long ttlSeconds;
    private final long singleFlightTimeoutMs;

    private final ConcurrentHashMap<String, CompletableFuture<CachedEntry>> inFlight = new ConcurrentHashMap<>();

    public PromptCacheService(
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            GatewayMetricsRecorder metricsRecorder,
            @Value("${gateway.cache.enabled:true}") boolean enabled,
            @Value("${gateway.cache.ttl-seconds:300}") long ttlSeconds,
            @Value("${gateway.cache.singleflight-timeout-ms:35000}") long singleFlightTimeoutMs) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.metricsRecorder = metricsRecorder;
        this.enabled = enabled;
        this.ttlSeconds = ttlSeconds;
        this.singleFlightTimeoutMs = singleFlightTimeoutMs;
    }

    public boolean isCacheEligible(ChatCompletionRequest request, String cacheControlHeader) {
        if (!enabled || request == null || request.isStreamRequested()) {
            return false;
        }
        if (cacheControlHeader != null) {
            if ("bypass".equalsIgnoreCase(cacheControlHeader) || "no-cache".equalsIgnoreCase(cacheControlHeader)) {
                return false;
            }
            if ("force".equalsIgnoreCase(cacheControlHeader)) {
                return true;
            }
        }
        return request.getTemperature() == null || request.getTemperature() <= 0.0;
    }

    public ResponseEntity<String> executeWithCacheAndSingleFlight(
            ApiKeyContext apiKey,
            ChatCompletionRequest sanitizedRequest,
            String cacheControlHeader,
            String traceId,
            Supplier<ResponseEntity<String>> upstreamSupplier) {

        if (!isCacheEligible(sanitizedRequest, cacheControlHeader)) {
            metricsRecorder.recordCacheEvent("bypass");
            return withHeader(upstreamSupplier.get(), HEADER_CACHE_STATUS, "BYPASS");
        }

        String cacheKey = buildCacheKey(apiKey.getId(), sanitizedRequest);

        // 1. 先查 Redis 精确缓存（Fail-Open：Redis 故障不阻断主链路）
        CachedEntry redisHit = readFromRedis(cacheKey);
        if (redisHit != null) {
            metricsRecorder.recordCacheEvent("hit");
            log.info("gateway_prompt_cache outcome=HIT apiKeyId={} model={} traceId={}",
                    apiKey.getId(), sanitizedRequest.getModel(), traceId);
            return buildCachedResponse(redisHit, traceId, "HIT");
        }

        // 2. 进程内 SingleFlight：putIfAbsent 原子抢占 Leader，避免 computeIfAbsent 在锁内执行慢 IO
        CompletableFuture<CachedEntry> myFuture = new CompletableFuture<>();
        CompletableFuture<CachedEntry> existingFuture = inFlight.putIfAbsent(cacheKey, myFuture);

        if (existingFuture != null) {
            // Follower：等待 Leader 完成并复用结果
            try {
                CachedEntry shared = existingFuture.get(singleFlightTimeoutMs, TimeUnit.MILLISECONDS);
                if (shared != null && shared.cacheable()) {
                    metricsRecorder.recordCacheEvent("coalesced");
                    log.info("gateway_prompt_cache outcome=COALESCED apiKeyId={} model={} traceId={}",
                            apiKey.getId(), sanitizedRequest.getModel(), traceId);
                    return buildCachedResponse(shared, traceId, "COALESCED");
                }
            } catch (Exception ex) {
                log.warn("SingleFlight follower wait fallback traceId={}: {}", traceId, ex.getMessage());
            }
            // Leader 返回非 2xx 或等待异常时，Follower 回退直连上游
            metricsRecorder.recordCacheEvent("miss");
            return withHeader(upstreamSupplier.get(), HEADER_CACHE_STATUS, "MISS");
        }

        // Leader：唯一放行打向上游大模型
        try {
            ResponseEntity<String> upstreamResp = upstreamSupplier.get();
            if (upstreamResp != null && upstreamResp.getStatusCode().is2xxSuccessful()
                    && upstreamResp.getBody() != null) {
                String channelName = upstreamResp.getHeaders().getFirst("X-Gateway-Channel");
                CachedEntry entry = new CachedEntry(true, upstreamResp.getBody(),
                        channelName != null ? channelName : "cached");
                writeToRedis(cacheKey, entry);
                myFuture.complete(entry);
            } else {
                myFuture.complete(CachedEntry.nonCacheable());
            }
            metricsRecorder.recordCacheEvent("miss");
            return withHeader(upstreamResp, HEADER_CACHE_STATUS, "MISS");
        } catch (Throwable t) {
            myFuture.completeExceptionally(t);
            throw t;
        } finally {
            inFlight.remove(cacheKey, myFuture);
        }
    }

    String buildCacheKey(Long apiKeyId, ChatCompletionRequest request) {
        try {
            Map<String, Object> canonical = new LinkedHashMap<>();
            canonical.put("tenant", apiKeyId);
            canonical.put("model", request.getModel());
            canonical.put("temperature", request.getTemperature() == null ? 0.0 : request.getTemperature());
            canonical.put("maxTokens", request.getMaxTokens());
            canonical.put("messages", request.getMessages());
            String json = objectMapper.writeValueAsString(canonical);
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            String hash = HexFormat.of().formatHex(md.digest(json.getBytes(StandardCharsets.UTF_8)));
            return REDIS_KEY_PREFIX + apiKeyId + ":" + hash;
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to compute prompt cache key", ex);
        }
    }

    int activeInFlightCount() {
        return inFlight.size();
    }

    private CachedEntry readFromRedis(String cacheKey) {
        try {
            String raw = redisTemplate.opsForValue().get(cacheKey);
            if (raw == null || raw.isBlank()) {
                return null;
            }
            return objectMapper.readValue(raw, CachedEntry.class);
        } catch (Exception ex) {
            log.warn("Prompt cache Redis read failed (fail-open): {}", ex.getMessage());
            return null;
        }
    }

    private void writeToRedis(String cacheKey, CachedEntry entry) {
        try {
            String json = objectMapper.writeValueAsString(entry);
            redisTemplate.opsForValue().set(cacheKey, json, Duration.ofSeconds(ttlSeconds));
        } catch (Exception ex) {
            log.warn("Prompt cache Redis write failed (ignored): {}", ex.getMessage());
        }
    }

    private ResponseEntity<String> buildCachedResponse(CachedEntry entry, String traceId, String outcome) {
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .header(ApiKeyAuthInterceptor.HEADER_TRACE_ID, traceId)
                .header("X-Gateway-Channel", entry.channelName())
                .header("X-Gateway-Fallback", "false")
                .header("X-Gateway-Latency-Ms", "0")
                .header("X-Gateway-Cost-Usd", "0.000000")
                .header(HEADER_CACHE_STATUS, outcome)
                .body(entry.body());
    }

    private ResponseEntity<String> withHeader(ResponseEntity<String> original, String name, String value) {
        if (original == null) {
            return null;
        }
        HttpHeaders headers = new HttpHeaders();
        headers.putAll(original.getHeaders());
        headers.set(name, value);
        return ResponseEntity.status(original.getStatusCode()).headers(headers).body(original.getBody());
    }

    public record CachedEntry(boolean cacheable, String body, String channelName) {
        static CachedEntry nonCacheable() {
            return new CachedEntry(false, null, null);
        }
    }
}
