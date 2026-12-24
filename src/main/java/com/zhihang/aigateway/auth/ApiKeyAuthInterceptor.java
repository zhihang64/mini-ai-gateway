package com.zhihang.aigateway.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 网关鉴权拦截器：拦截 /v1/** 与 /mcp/**，解析 Bearer 虚拟 Key 并注入 traceId。
 */
@Component
@RequiredArgsConstructor
public class ApiKeyAuthInterceptor implements HandlerInterceptor {

    public static final String ATTR_API_KEY = "GATEWAY_API_KEY";
    public static final String ATTR_TRACE_ID = "GATEWAY_TRACE_ID";
    public static final String HEADER_TRACE_ID = "X-Trace-Id";
    private static final String BEARER_PREFIX = "Bearer ";

    private final ApiKeyAuthService authService;
    private final ObjectMapper objectMapper;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws IOException {
        // SseEmitter 异步完成时会触发 ASYNC dispatch，首次 REQUEST 已完成鉴权，直接放行
        if (request.getDispatcherType() == DispatcherType.ASYNC) {
            return true;
        }

        String traceId = request.getHeader(HEADER_TRACE_ID);
        if (traceId == null || traceId.isBlank()) {
            traceId = UUID.randomUUID().toString().replace("-", "");
        }
        request.setAttribute(ATTR_TRACE_ID, traceId);
        response.setHeader(HEADER_TRACE_ID, traceId);

        String authHeader = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (authHeader == null || !authHeader.startsWith(BEARER_PREFIX)) {
            writeUnauthorized(response, "missing or malformed Authorization Bearer token", traceId);
            return false;
        }

        String rawKey = authHeader.substring(BEARER_PREFIX.length()).trim();
        Optional<ApiKeyContext> ctxOpt = authService.authenticate(rawKey);
        if (ctxOpt.isEmpty()) {
            writeUnauthorized(response, "invalid or disabled API key", traceId);
            return false;
        }

        ApiKeyContext ctx = ctxOpt.get();
        request.setAttribute(ATTR_API_KEY, ctx);
        ApiKeyHolder.set(ctx);
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response,
                                Object handler, Exception ex) {
        ApiKeyHolder.clear();
    }

    private void writeUnauthorized(HttpServletResponse response, String message, String traceId) throws IOException {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        Map<String, Object> body = Map.of(
                "error", Map.of(
                        "message", message,
                        "type", "authentication_error",
                        "code", 401,
                        "trace_id", traceId
                )
        );
        response.getWriter().write(objectMapper.writeValueAsString(body));
    }
}
