package com.zhihang.aigateway.proxy;

import com.zhihang.aigateway.auth.ApiKeyAuthInterceptor;
import com.zhihang.aigateway.auth.ApiKeyContext;
import com.zhihang.aigateway.cache.PromptCacheService;
import com.zhihang.aigateway.entity.ModelChannelEntity;
import com.zhihang.aigateway.guardrail.PiiRedactionContext;
import com.zhihang.aigateway.guardrail.PromptGuardrailService;
import com.zhihang.aigateway.observability.GatewayMetricsRecorder;
import com.zhihang.aigateway.ratelimit.RateLimitResult;
import com.zhihang.aigateway.ratelimit.RateLimitService;
import com.zhihang.aigateway.routing.ChannelRouterService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * OpenAI 兼容网关入口：POST /v1/chat/completions
 *
 * 执行管线（严格有序）：
 * 1. 模型权限白名单（403）
 * 2. Prompt 安全护栏（Prompt 注入阻断 400 + PII 可逆脱敏，脱敏在缓存之前执行，保证 Redis 零明文 PII）
 * 3. Redis + Lua 双维度限流（429 + Retry-After）
 * 4. 优先级/权重/熔断健康路由（503）
 * 5. 同步走 Prompt 精确缓存 + SingleFlight 合并，返回前还原当前请求专属 PII；流式走 SSE 透传 + 跨分片边界还原
 */
@RestController
@RequestMapping("/v1")
@RequiredArgsConstructor
public class ChatCompletionController {

    public static final String HEADER_GUARDRAIL = "X-Gateway-Guardrail";

    private final ChannelRouterService channelRouterService;
    private final ChatProxyService chatProxyService;
    private final RateLimitService rateLimitService;
    private final GatewayMetricsRecorder metricsRecorder;
    private final PromptGuardrailService guardrailService;
    private final PromptCacheService promptCacheService;

    @PostMapping("/chat/completions")
    public Object chatCompletions(@Valid @RequestBody ChatCompletionRequest request,
                                  HttpServletRequest httpRequest,
                                  HttpServletResponse httpResponse) {
        ApiKeyContext apiKey = (ApiKeyContext) httpRequest.getAttribute(ApiKeyAuthInterceptor.ATTR_API_KEY);
        String traceId = (String) httpRequest.getAttribute(ApiKeyAuthInterceptor.ATTR_TRACE_ID);

        if (!apiKey.allowsModel(request.getModel())) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(errorBody(403, "permission_error",
                            "API key is not allowed to access model: " + request.getModel(), traceId));
        }

        PromptGuardrailService.GuardrailResult guardrail = guardrailService.inspectAndSanitize(request);
        if (guardrail.blocked()) {
            metricsRecorder.recordGuardrailEvent("blocked", guardrail.ruleName());
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .contentType(MediaType.APPLICATION_JSON)
                    .header(HEADER_GUARDRAIL, guardrail.headerSummary())
                    .body(errorBody(400, "guardrail_blocked", guardrail.reason(), traceId));
        }
        PiiRedactionContext redactionContext = guardrail.redactionContext();
        if (redactionContext.hasRedactions()) {
            metricsRecorder.recordGuardrailEvent("pii_redacted",
                    String.join(",", redactionContext.getMatchedTypes()));
        }
        httpResponse.setHeader(HEADER_GUARDRAIL, guardrail.headerSummary());
        ChatCompletionRequest effectiveRequest = guardrail.sanitizedRequest();

        RateLimitResult rateLimit = rateLimitService.checkBeforeRequest(apiKey);
        httpResponse.setHeader("X-RateLimit-Limit", String.valueOf(rateLimit.getLimit()));
        httpResponse.setHeader("X-RateLimit-Remaining", String.valueOf(rateLimit.getRemaining()));
        if (!rateLimit.isAllowed()) {
            metricsRecorder.recordRateLimitRejected(rateLimit.getReason());
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .contentType(MediaType.APPLICATION_JSON)
                    .header(HttpHeaders.RETRY_AFTER, String.valueOf(rateLimit.getRetryAfterSeconds()))
                    .body(errorBody(429, rateLimit.getReason(),
                            "rate limit exceeded: " + rateLimit.getReason(), traceId));
        }

        List<ModelChannelEntity> candidates = channelRouterService.resolveCandidates(effectiveRequest.getModel());
        if (candidates.isEmpty()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(errorBody(503, "no_available_channel",
                            "no healthy upstream channel available for model: " + effectiveRequest.getModel(), traceId));
        }

        if (effectiveRequest.isStreamRequested()) {
            httpResponse.setHeader("X-Accel-Buffering", "no");
            return chatProxyService.proxyStreamWithFallback(
                    effectiveRequest, candidates, apiKey, traceId, redactionContext);
        }

        String cacheControl = httpRequest.getHeader(PromptCacheService.HEADER_CACHE_CONTROL);
        ResponseEntity<String> rawResponse = promptCacheService.executeWithCacheAndSingleFlight(
                apiKey,
                effectiveRequest,
                cacheControl,
                traceId,
                () -> chatProxyService.proxySyncWithFallback(effectiveRequest, candidates, apiKey, traceId)
        );
        return restorePiiIfNeeded(rawResponse, redactionContext, guardrail.headerSummary());
    }

    private ResponseEntity<String> restorePiiIfNeeded(ResponseEntity<String> response,
                                                      PiiRedactionContext redactionContext,
                                                      String guardrailHeader) {
        if (response == null) {
            return null;
        }
        HttpHeaders headers = new HttpHeaders();
        headers.putAll(response.getHeaders());
        headers.set(HEADER_GUARDRAIL, guardrailHeader);
        String body = response.getBody();
        if (redactionContext != null && redactionContext.hasRedactions() && body != null) {
            body = guardrailService.restoreSyncResponse(body, redactionContext);
        }
        return ResponseEntity.status(response.getStatusCode()).headers(headers).body(body);
    }

    private Map<String, Object> errorBody(int code, String type, String message, String traceId) {
        return Map.of("error", Map.of(
                "code", code,
                "type", type,
                "message", message,
                "trace_id", traceId == null ? "" : traceId
        ));
    }
}
