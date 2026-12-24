package com.zhihang.aigateway.proxy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhihang.aigateway.auth.ApiKeyAuthInterceptor;
import com.zhihang.aigateway.auth.ApiKeyContext;
import com.zhihang.aigateway.entity.ModelChannelEntity;
import com.zhihang.aigateway.observability.GatewayMetricsRecorder;
import com.zhihang.aigateway.observability.GatewayTraceEvent;
import com.zhihang.aigateway.observability.TraceEventPublisher;
import com.zhihang.aigateway.ratelimit.RateLimitService;
import com.zhihang.aigateway.routing.ChannelRouterService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 核心代理服务（M2 升级：多通道顺序 Fallback + 熔断状态联动）：
 * - 非流式：遇到 429 / 5xx / 网络超时记录当前通道失败，自动切换下一候选通道；400 等客户端错误不重试、不计入通道故障
 * - SSE 流式：严格区分"首包前失败（可无缝切换备用通道）"与"首包后中断（不可撤回，直接报错防止拼出半截回答）"
 * - 客户端断开时立即 dispose 当前上游订阅，释放连接与上游算力
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatProxyService {

    private static final ParameterizedTypeReference<ServerSentEvent<String>> SSE_TYPE =
            new ParameterizedTypeReference<>() {
            };

    private final WebClient webClient;
    private final ObjectMapper objectMapper;
    private final ChannelRouterService channelRouterService;
    private final RateLimitService rateLimitService;
    private final TraceEventPublisher traceEventPublisher;
    private final GatewayMetricsRecorder metricsRecorder;

    public ResponseEntity<String> proxySyncWithFallback(ChatCompletionRequest request,
                                                        List<ModelChannelEntity> candidates,
                                                        ApiKeyContext apiKey,
                                                        String traceId) {
        long totalStartNs = System.nanoTime();
        String lastError = "all upstream channels failed";
        int lastStatus = HttpStatus.BAD_GATEWAY.value();

        for (int i = 0; i < candidates.size(); i++) {
            ModelChannelEntity channel = candidates.get(i);
            boolean fallbackUsed = i > 0;
            String endpoint = buildChatUrl(channel.getBaseUrl());
            int timeoutMs = resolveTimeoutMs(channel, 30_000);

            try {
                ResponseEntity<String> upstream = webClient.post()
                        .uri(endpoint)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + channel.getApiKeyEncrypted())
                        .header(ApiKeyAuthInterceptor.HEADER_TRACE_ID, traceId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.APPLICATION_JSON)
                        .bodyValue(request)
                        .exchangeToMono(resp -> resp.toEntity(String.class))
                        .timeout(Duration.ofMillis(timeoutMs))
                        .block();

                HttpStatusCode status = upstream != null ? upstream.getStatusCode() : HttpStatus.BAD_GATEWAY;
                String body = upstream != null && upstream.getBody() != null ? upstream.getBody() : "";
                int statusCode = status.value();

                if (isRetryableStatus(statusCode)) {
                    channelRouterService.recordFailure(channel);
                    lastStatus = statusCode;
                    lastError = "channel=" + channel.getChannelName() + " returned HTTP " + statusCode;
                    log.warn("Retryable upstream status={} on channel={} traceId={}, attempt {}/{}",
                            statusCode, channel.getChannelName(), traceId, i + 1, candidates.size());
                    continue;
                }

                // 2xx 计成功；非 429 的 4xx 属于客户端请求问题，不触发熔断也不重试
                if (status.is2xxSuccessful()) {
                    channelRouterService.recordSuccess(channel);
                }

                int latencyMs = elapsedMs(totalStartNs);
                int[] tokens = extractUsage(body);
                rateLimitService.deductTokens(apiKey, tokens[0] + tokens[1]);
                logMetrics(ProxyMetrics.builder()
                        .traceId(traceId)
                        .apiKeyId(apiKey.getId())
                        .channelId(channel.getId())
                        .channelName(channel.getChannelName())
                        .modelName(request.getModel())
                        .stream(false)
                        .ttftMs(latencyMs)
                        .totalLatencyMs(latencyMs)
                        .promptTokens(tokens[0])
                        .completionTokens(tokens[1])
                        .httpStatus(statusCode)
                        .fallbackUsed(fallbackUsed)
                        .build());

                return ResponseEntity.status(status)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(ApiKeyAuthInterceptor.HEADER_TRACE_ID, traceId)
                        .header("X-Gateway-Channel", channel.getChannelName())
                        .header("X-Gateway-Fallback", String.valueOf(fallbackUsed))
                        .header("X-Gateway-Attempts", String.valueOf(i + 1))
                        .header("X-Gateway-Latency-Ms", String.valueOf(latencyMs))
                        .body(body);

            } catch (Exception ex) {
                channelRouterService.recordFailure(channel);
                lastStatus = HttpStatus.BAD_GATEWAY.value();
                lastError = "channel=" + channel.getChannelName() + " exception=" + ex.getMessage();
                log.warn("Upstream exception on channel={} traceId={} attempt {}/{}: {}",
                        channel.getChannelName(), traceId, i + 1, candidates.size(), ex.getMessage());
            }
        }

        int latencyMs = elapsedMs(totalStartNs);
        logMetrics(ProxyMetrics.builder()
                .traceId(traceId)
                .apiKeyId(apiKey.getId())
                .modelName(request.getModel())
                .stream(false)
                .totalLatencyMs(latencyMs)
                .httpStatus(lastStatus)
                .fallbackUsed(candidates.size() > 1)
                .errorMsg(lastError)
                .build());

        return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                .contentType(MediaType.APPLICATION_JSON)
                .header(ApiKeyAuthInterceptor.HEADER_TRACE_ID, traceId)
                .header("X-Gateway-Fallback", String.valueOf(candidates.size() > 1))
                .header("X-Gateway-Attempts", String.valueOf(candidates.size()))
                .body(toErrorJson(502, "upstream_exhausted", lastError, traceId));
    }

    public SseEmitter proxyStreamWithFallback(ChatCompletionRequest request,
                                              List<ModelChannelEntity> candidates,
                                              ApiKeyContext apiKey,
                                              String traceId) {
        long startNs = System.nanoTime();
        SseEmitter emitter = new SseEmitter(60_000L);
        AtomicReference<Disposable> activeSub = new AtomicReference<>();
        AtomicBoolean finished = new AtomicBoolean(false);

        Runnable cancelUpstream = () -> {
            Disposable d = activeSub.get();
            if (d != null && !d.isDisposed()) {
                d.dispose();
            }
        };
        emitter.onCompletion(cancelUpstream);
        emitter.onTimeout(cancelUpstream);
        emitter.onError(ex -> cancelUpstream.run());

        attemptStream(request, candidates, 0, apiKey, traceId, startNs, emitter, activeSub, finished);
        return emitter;
    }

    private void attemptStream(ChatCompletionRequest request,
                               List<ModelChannelEntity> candidates,
                               int index,
                               ApiKeyContext apiKey,
                               String traceId,
                               long startNs,
                               SseEmitter emitter,
                               AtomicReference<Disposable> activeSub,
                               AtomicBoolean finished) {
        ModelChannelEntity channel = candidates.get(index);
        boolean fallbackUsed = index > 0;
        String endpoint = buildChatUrl(channel.getBaseUrl());
        int timeoutMs = resolveTimeoutMs(channel, 30_000);

        AtomicBoolean firstChunkSent = new AtomicBoolean(false);
        AtomicLong ttftMs = new AtomicLong(-1L);
        AtomicInteger promptTokens = new AtomicInteger(0);
        AtomicInteger completionTokens = new AtomicInteger(0);

        Disposable sub = webClient.post()
                .uri(endpoint)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + channel.getApiKeyEncrypted())
                .header(ApiKeyAuthInterceptor.HEADER_TRACE_ID, traceId)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.TEXT_EVENT_STREAM)
                .bodyValue(request)
                .exchangeToFlux(resp -> {
                    int code = resp.statusCode().value();
                    if (resp.statusCode().is2xxSuccessful()) {
                        return resp.bodyToFlux(SSE_TYPE);
                    }
                    return resp.bodyToMono(String.class).defaultIfEmpty("")
                            .flatMapMany(errBody -> Flux.error(
                                    new UpstreamHttpException(code, isRetryableStatus(code), errBody)));
                })
                .timeout(Duration.ofMillis(timeoutMs))
                .subscribe(
                        event -> {
                            String data = event.data();
                            if (data == null || data.isBlank()) {
                                return;
                            }
                            ttftMs.compareAndSet(-1L, elapsedMs(startNs));
                            if (!"[DONE]".equals(data.trim())) {
                                int[] usage = extractUsage(data);
                                if (usage[0] > 0) {
                                    promptTokens.set(usage[0]);
                                }
                                if (usage[1] > 0) {
                                    completionTokens.set(usage[1]);
                                }
                            }
                            try {
                                emitter.send(SseEmitter.event().data(data));
                                firstChunkSent.set(true);
                            } catch (IOException ioEx) {
                                log.debug("Client disconnected during SSE stream traceId={}: {}",
                                        traceId, ioEx.getMessage());
                                finishStream(emitter, finished, null);
                            }
                        },
                        err -> {
                            boolean retryable = !(err instanceof UpstreamHttpException uhe) || uhe.isRetryable();
                            if (retryable) {
                                channelRouterService.recordFailure(channel);
                            }
                            // 仅在尚未向客户端发送任何首包前允许自动 Fallback，避免把两家模型的半截回答拼在一起
                            if (!firstChunkSent.get() && retryable && index + 1 < candidates.size()) {
                                log.warn("SSE pre-first-token fallback: channel={} -> {} traceId={} reason={}",
                                        channel.getChannelName(), candidates.get(index + 1).getChannelName(),
                                        traceId, err.getMessage());
                                attemptStream(request, candidates, index + 1, apiKey, traceId,
                                        startNs, emitter, activeSub, finished);
                                return;
                            }

                            int totalMs = elapsedMs(startNs);
                            int errStatus = (err instanceof UpstreamHttpException uhe) ? uhe.getStatusCode() : 502;
                            logMetrics(ProxyMetrics.builder()
                                    .traceId(traceId)
                                    .apiKeyId(apiKey.getId())
                                    .channelId(channel.getId())
                                    .channelName(channel.getChannelName())
                                    .modelName(request.getModel())
                                    .stream(true)
                                    .ttftMs(ttftMs.get() >= 0 ? (int) ttftMs.get() : null)
                                    .totalLatencyMs(totalMs)
                                    .promptTokens(promptTokens.get())
                                    .completionTokens(completionTokens.get())
                                    .httpStatus(errStatus)
                                    .fallbackUsed(fallbackUsed)
                                    .errorMsg(err.getMessage())
                                    .build());
                            finishStream(emitter, finished, err);
                        },
                        () -> {
                            channelRouterService.recordSuccess(channel);
                            rateLimitService.deductTokens(apiKey, promptTokens.get() + completionTokens.get());
                            int totalMs = elapsedMs(startNs);
                            logMetrics(ProxyMetrics.builder()
                                    .traceId(traceId)
                                    .apiKeyId(apiKey.getId())
                                    .channelId(channel.getId())
                                    .channelName(channel.getChannelName())
                                    .modelName(request.getModel())
                                    .stream(true)
                                    .ttftMs(ttftMs.get() >= 0 ? (int) ttftMs.get() : totalMs)
                                    .totalLatencyMs(totalMs)
                                    .promptTokens(promptTokens.get())
                                    .completionTokens(completionTokens.get())
                                    .httpStatus(200)
                                    .fallbackUsed(fallbackUsed)
                                    .build());
                            finishStream(emitter, finished, null);
                        }
                );

        activeSub.set(sub);
    }

    static boolean isRetryableStatus(int statusCode) {
        return statusCode == 429 || statusCode >= 500;
    }

    static String buildChatUrl(String baseUrl) {
        String trimmed = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        return trimmed + "/chat/completions";
    }

    private int resolveTimeoutMs(ModelChannelEntity channel, int defaultMs) {
        return channel.getTimeoutMs() != null && channel.getTimeoutMs() > 0 ? channel.getTimeoutMs() : defaultMs;
    }

    private void finishStream(SseEmitter emitter, AtomicBoolean finished, Throwable error) {
        if (!finished.compareAndSet(false, true)) {
            return;
        }
        if (error != null) {
            emitter.completeWithError(error);
        } else {
            emitter.complete();
        }
    }

    private int[] extractUsage(String json) {
        if (json == null || !json.contains("\"usage\"")) {
            return new int[]{0, 0};
        }
        try {
            JsonNode root = objectMapper.readTree(json);
            JsonNode usage = root.get("usage");
            if (usage != null && usage.isObject()) {
                int prompt = usage.path("prompt_tokens").asInt(0);
                int completion = usage.path("completion_tokens").asInt(0);
                return new int[]{prompt, completion};
            }
        } catch (Exception ignored) {
            // 非标准 JSON 片段直接跳过统计
        }
        return new int[]{0, 0};
    }

    private String toErrorJson(int code, String type, String message, String traceId) {
        try {
            return objectMapper.writeValueAsString(Map.of("error", Map.of(
                    "code", code,
                    "type", type,
                    "message", message,
                    "trace_id", traceId == null ? "" : traceId
            )));
        } catch (Exception e) {
            return "{\"error\":{\"code\":502,\"message\":\"upstream error\"}}";
        }
    }

    private int elapsedMs(long startNs) {
        return (int) Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
    }

    private void logMetrics(ProxyMetrics m) {
        log.info("gateway_proxy traceId={} apiKeyId={} channel={} model={} stream={} status={} fallback={} ttftMs={} totalMs={} tokens={}/{}",
                m.getTraceId(), m.getApiKeyId(), m.getChannelName(), m.getModelName(),
                m.isStream(), m.getHttpStatus(), m.isFallbackUsed(), m.getTtftMs(), m.getTotalLatencyMs(),
                m.getPromptTokens(), m.getCompletionTokens());
        metricsRecorder.recordRequest(
                "CHAT", m.getModelName(), m.getChannelName(), m.getHttpStatus(),
                m.isFallbackUsed(), m.getTtftMs(), m.getTotalLatencyMs(),
                m.getPromptTokens(), m.getCompletionTokens());
        traceEventPublisher.publish(GatewayTraceEvent.builder()
                .traceId(m.getTraceId())
                .apiKeyId(m.getApiKeyId())
                .requestType("CHAT")
                .channelId(m.getChannelId())
                .modelName(m.getModelName())
                .ttftMs(m.getTtftMs())
                .totalLatencyMs(m.getTotalLatencyMs())
                .promptTokens(m.getPromptTokens())
                .completionTokens(m.getCompletionTokens())
                .httpStatus(m.getHttpStatus())
                .fallbackUsed(m.isFallbackUsed())
                .errorMsg(m.getErrorMsg())
                .createdAtEpochMs(System.currentTimeMillis())
                .build());
    }

    static class UpstreamHttpException extends RuntimeException {
        private final int statusCode;
        private final boolean retryable;

        UpstreamHttpException(int statusCode, boolean retryable, String body) {
            super("upstream HTTP " + statusCode + (body == null || body.isBlank() ? "" : ": " + body));
            this.statusCode = statusCode;
            this.retryable = retryable;
        }

        int getStatusCode() {
            return statusCode;
        }

        boolean isRetryable() {
            return retryable;
        }
    }
}
