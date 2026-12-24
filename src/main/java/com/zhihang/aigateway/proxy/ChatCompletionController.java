package com.zhihang.aigateway.proxy;

import com.zhihang.aigateway.auth.ApiKeyAuthInterceptor;
import com.zhihang.aigateway.auth.ApiKeyContext;
import com.zhihang.aigateway.entity.ModelChannelEntity;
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
 */
@RestController
@RequestMapping("/v1")
@RequiredArgsConstructor
public class ChatCompletionController {

    private final ChannelRouterService channelRouterService;
    private final ChatProxyService chatProxyService;
    private final RateLimitService rateLimitService;
    private final GatewayMetricsRecorder metricsRecorder;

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

        List<ModelChannelEntity> candidates = channelRouterService.resolveCandidates(request.getModel());
        if (candidates.isEmpty()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(errorBody(503, "no_available_channel",
                            "no healthy upstream channel available for model: " + request.getModel(), traceId));
        }

        if (request.isStreamRequested()) {
            httpResponse.setHeader("X-Accel-Buffering", "no");
            return chatProxyService.proxyStreamWithFallback(request, candidates, apiKey, traceId);
        }

        return chatProxyService.proxySyncWithFallback(request, candidates, apiKey, traceId);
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
