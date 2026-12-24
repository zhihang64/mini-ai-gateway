package com.zhihang.aigateway.proxy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhihang.aigateway.auth.ApiKeyAuthInterceptor;
import com.zhihang.aigateway.auth.ApiKeyContext;
import com.zhihang.aigateway.entity.ModelChannelEntity;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.Disposable;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 核心代理服务：
 * - 非流式转发：WebClient 透传 JSON，提取 usage 与端到端延迟
 * - 流式转发：WebClient 订阅上游 SSE 逐 chunk 零缓冲推送给 SseEmitter，记录首字节时间 TTFT
 * - 客户端断开时立即 dispose 上游订阅，避免浪费上游算力与连接泄漏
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

    public ResponseEntity<String> proxySync(ChatCompletionRequest request,
                                            ModelChannelEntity channel,
                                            ApiKeyContext apiKey,
                                            String traceId) {
        long startNs = System.nanoTime();
        String endpoint = buildChatUrl(channel.getBaseUrl());
        int timeoutMs = channel.getTimeoutMs() != null && channel.getTimeoutMs() > 0 ? channel.getTimeoutMs() : 30_000;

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

        int latencyMs = elapsedMs(startNs);
        HttpStatusCode status = upstream != null ? upstream.getStatusCode() : HttpStatusCode.valueOf(502);
        String body = upstream != null && upstream.getBody() != null ? upstream.getBody() : "";

        int[] tokens = extractUsage(body);
        ProxyMetrics metrics = ProxyMetrics.builder()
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
                .httpStatus(status.value())
                .fallbackUsed(false)
                .build();
        logMetrics(metrics);

        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .header(ApiKeyAuthInterceptor.HEADER_TRACE_ID, traceId)
                .header("X-Gateway-Channel", channel.getChannelName())
                .header("X-Gateway-Latency-Ms", String.valueOf(latencyMs))
                .body(body);
    }

    public SseEmitter proxyStream(ChatCompletionRequest request,
                                  ModelChannelEntity channel,
                                  ApiKeyContext apiKey,
                                  String traceId) {
        long startNs = System.nanoTime();
        String endpoint = buildChatUrl(channel.getBaseUrl());
        long timeoutMs = channel.getTimeoutMs() != null && channel.getTimeoutMs() > 0 ? channel.getTimeoutMs() : 60_000L;
        SseEmitter emitter = new SseEmitter(Math.max(timeoutMs, 60_000L));

        AtomicLong ttftMs = new AtomicLong(-1L);
        AtomicInteger promptTokens = new AtomicInteger(0);
        AtomicInteger completionTokens = new AtomicInteger(0);
        AtomicBoolean finished = new AtomicBoolean(false);

        Disposable subscription = webClient.post()
                .uri(endpoint)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + channel.getApiKeyEncrypted())
                .header(ApiKeyAuthInterceptor.HEADER_TRACE_ID, traceId)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.TEXT_EVENT_STREAM)
                .bodyValue(request)
                .retrieve()
                .bodyToFlux(SSE_TYPE)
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
                            } catch (IOException ioEx) {
                                log.debug("Client disconnected during SSE stream traceId={}: {}",
                                        traceId, ioEx.getMessage());
                                finishStream(emitter, finished, null);
                            }
                        },
                        err -> {
                            int totalMs = elapsedMs(startNs);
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
                                    .httpStatus(502)
                                    .fallbackUsed(false)
                                    .errorMsg(err.getMessage())
                                    .build());
                            finishStream(emitter, finished, err);
                        },
                        () -> {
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
                                    .fallbackUsed(false)
                                    .build());
                            finishStream(emitter, finished, null);
                        }
                );

        Runnable cancelUpstream = () -> {
            if (!subscription.isDisposed()) {
                subscription.dispose();
            }
        };
        emitter.onCompletion(cancelUpstream);
        emitter.onTimeout(cancelUpstream);
        emitter.onError(ex -> cancelUpstream.run());

        return emitter;
    }

    static String buildChatUrl(String baseUrl) {
        String trimmed = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        return trimmed + "/chat/completions";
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
            // 非标准 JSON 片段直接跳过统计，不影响主链路透传
        }
        return new int[]{0, 0};
    }

    private int elapsedMs(long startNs) {
        return (int) Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
    }

    private void logMetrics(ProxyMetrics m) {
        log.info("gateway_proxy traceId={} apiKeyId={} channel={} model={} stream={} status={} ttftMs={} totalMs={} tokens={}/{}",
                m.getTraceId(), m.getApiKeyId(), m.getChannelName(), m.getModelName(),
                m.isStream(), m.getHttpStatus(), m.getTtftMs(), m.getTotalLatencyMs(),
                m.getPromptTokens(), m.getCompletionTokens());
    }
}
