package com.zhihang.aigateway.mcp;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.zhihang.aigateway.auth.ApiKeyAuthInterceptor;
import com.zhihang.aigateway.auth.ApiKeyContext;
import com.zhihang.aigateway.entity.McpServerEntity;
import com.zhihang.aigateway.mapper.McpServerMapper;
import com.zhihang.aigateway.observability.GatewayMetricsRecorder;
import com.zhihang.aigateway.observability.GatewayTraceEvent;
import com.zhihang.aigateway.observability.TraceEventPublisher;
import io.netty.channel.ChannelOption;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.netty.http.client.HttpClient;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * MCP 工具安全代理服务：
 * 1. 查注册表确认工具启用
 * 2. DNS 级 SSRF 防护 + 禁止 HTTP 301/302 重定向
 * 3. 会话级调用次数限制（防 Agent 死循环）
 * 4. 封装标准 MCP JSON-RPC 2.0 协议转发下游工具服务
 */
@Slf4j
@Service
public class McpProxyService {

    private final McpServerMapper mcpServerMapper;
    private final SsrfGuard ssrfGuard;
    private final McpLoopGuard mcpLoopGuard;
    private final TraceEventPublisher traceEventPublisher;
    private final GatewayMetricsRecorder metricsRecorder;
    private final WebClient noRedirectWebClient;
    private final int timeoutMs;

    @Autowired
    public McpProxyService(McpServerMapper mcpServerMapper,
                           SsrfGuard ssrfGuard,
                           McpLoopGuard mcpLoopGuard,
                           TraceEventPublisher traceEventPublisher,
                           GatewayMetricsRecorder metricsRecorder,
                           @Value("${gateway.mcp.timeout-ms:10000}") int timeoutMs) {
        this(mcpServerMapper, ssrfGuard, mcpLoopGuard, traceEventPublisher, metricsRecorder,
                buildNoRedirectWebClient(timeoutMs), timeoutMs);
    }

    McpProxyService(McpServerMapper mcpServerMapper,
                    SsrfGuard ssrfGuard,
                    McpLoopGuard mcpLoopGuard,
                    TraceEventPublisher traceEventPublisher,
                    GatewayMetricsRecorder metricsRecorder,
                    WebClient noRedirectWebClient,
                    int timeoutMs) {
        this.mcpServerMapper = mcpServerMapper;
        this.ssrfGuard = ssrfGuard;
        this.mcpLoopGuard = mcpLoopGuard;
        this.traceEventPublisher = traceEventPublisher;
        this.metricsRecorder = metricsRecorder;
        this.noRedirectWebClient = noRedirectWebClient;
        this.timeoutMs = timeoutMs;
    }

    private static WebClient buildNoRedirectWebClient(int timeoutMs) {
        HttpClient httpClient = HttpClient.create()
                .followRedirect(false) // 关键：禁止自动跟随 301/302 重定向，防止重定向绕过 SSRF 校验
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, Math.min(timeoutMs, 3000))
                .responseTimeout(Duration.ofMillis(timeoutMs));
        return WebClient.builder()
                .clientConnector(new ReactorClientHttpConnector(httpClient))
                .build();
    }

    public ResponseEntity<Object> invoke(McpInvokeRequest request, ApiKeyContext apiKey, String traceId) {
        long startNs = System.nanoTime();

        // 1. 租户工具白名单校验
        if (!apiKey.allowsMcpTool(request.getToolName())) {
            metricsRecorder.recordMcpSecurityBlocked("permission", request.getToolName());
            return errorResp(HttpStatus.FORBIDDEN, "permission_error",
                    "API key is not allowed to invoke MCP tool: " + request.getToolName(), traceId);
        }

        // 2. 查 MCP 工具注册表
        McpServerEntity server = mcpServerMapper.selectOne(
                Wrappers.<McpServerEntity>lambdaQuery()
                        .eq(McpServerEntity::getToolName, request.getToolName())
                        .eq(McpServerEntity::getEnabled, true)
        );
        if (server == null) {
            return errorResp(HttpStatus.NOT_FOUND, "mcp_tool_not_found",
                    "enabled MCP tool not found: " + request.getToolName(), traceId);
        }

        // 3. DNS 级 SSRF 安全校验
        try {
            ssrfGuard.validateUrl(server.getEndpointUrl());
        } catch (SsrfGuard.SsrfBlockedException ex) {
            metricsRecorder.recordMcpSecurityBlocked("ssrf", server.getToolName());
            return errorResp(HttpStatus.BAD_REQUEST, "ssrf_blocked", ex.getMessage(), traceId);
        }

        // 4. 单会话防 Agent 死循环校验
        McpLoopGuard.LoopCheckResult loopCheck = mcpLoopGuard.tryAcquire(apiKey.getId(), request.getSessionId(), server);
        if (!loopCheck.allowed()) {
            metricsRecorder.recordMcpSecurityBlocked("loop", server.getToolName());
            log.warn("MCP loop blocked traceId={} apiKeyId={} sessionId={} tool={} calls={}/{}",
                    traceId, apiKey.getId(), request.getSessionId(), server.getToolName(),
                    loopCheck.currentCalls(), loopCheck.maxCalls());
            return errorResp(HttpStatus.TOO_MANY_REQUESTS, "agent_loop_detected",
                    "MCP tool call limit exceeded for session (" + loopCheck.maxCalls() + " max)", traceId);
        }

        // 5. 封装标准 MCP JSON-RPC 2.0 请求转发下游
        Map<String, Object> jsonRpcPayload = new LinkedHashMap<>();
        jsonRpcPayload.put("jsonrpc", "2.0");
        jsonRpcPayload.put("id", traceId);
        jsonRpcPayload.put("method", "tools/call");
        jsonRpcPayload.put("params", Map.of(
                "name", server.getToolName(),
                "arguments", request.getArguments() == null ? Map.of() : request.getArguments()
        ));

        try {
            ResponseEntity<String> upstream = noRedirectWebClient.post()
                    .uri(server.getEndpointUrl())
                    .header(ApiKeyAuthInterceptor.HEADER_TRACE_ID, traceId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .bodyValue(jsonRpcPayload)
                    .exchangeToMono(resp -> resp.toEntity(String.class))
                    .timeout(Duration.ofMillis(timeoutMs))
                    .block();

            int latencyMs = (int) Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
            int statusCode = upstream != null ? upstream.getStatusCode().value() : 502;
            String body = upstream != null && upstream.getBody() != null ? upstream.getBody() : "";

            // 如果下游试图 3xx 重定向，直接阻断以防 SSRF 绕过
            if (statusCode >= 300 && statusCode < 400) {
                metricsRecorder.recordMcpSecurityBlocked("redirect", server.getToolName());
                log.warn("MCP upstream redirect blocked traceId={} tool={} status={}",
                        traceId, server.getToolName(), statusCode);
                return errorResp(HttpStatus.BAD_GATEWAY, "ssrf_redirect_blocked",
                        "MCP upstream HTTP redirect is forbidden for SSRF safety", traceId);
            }

            log.info("gateway_mcp traceId={} apiKeyId={} sessionId={} tool={} status={} calls={}/{} latencyMs={}",
                    traceId, apiKey.getId(), request.getSessionId(), server.getToolName(),
                    statusCode, loopCheck.currentCalls(), loopCheck.maxCalls(), latencyMs);
            metricsRecorder.recordRequest("MCP", server.getToolName(), server.getServerName(),
                    statusCode, false, null, latencyMs, 0, 0);
            traceEventPublisher.publish(GatewayTraceEvent.builder()
                    .traceId(traceId)
                    .apiKeyId(apiKey.getId())
                    .requestType("MCP")
                    .modelName(server.getToolName())
                    .totalLatencyMs(latencyMs)
                    .httpStatus(statusCode)
                    .createdAtEpochMs(System.currentTimeMillis())
                    .build());

            return ResponseEntity.status(statusCode)
                    .contentType(MediaType.APPLICATION_JSON)
                    .header(ApiKeyAuthInterceptor.HEADER_TRACE_ID, traceId)
                    .header("X-Mcp-Tool", server.getToolName())
                    .header("X-Mcp-Session-Calls", loopCheck.currentCalls() + "/" + loopCheck.maxCalls())
                    .header("X-Gateway-Latency-Ms", String.valueOf(latencyMs))
                    .body(body);
        } catch (Exception ex) {
            log.warn("MCP downstream invoke error traceId={} tool={}: {}",
                    traceId, server.getToolName(), ex.getMessage());
            return errorResp(HttpStatus.BAD_GATEWAY, "mcp_upstream_error",
                    "MCP downstream error: " + ex.getMessage(), traceId);
        }
    }

    private ResponseEntity<Object> errorResp(HttpStatus status, String type, String message, String traceId) {
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .header(ApiKeyAuthInterceptor.HEADER_TRACE_ID, traceId == null ? "" : traceId)
                .body(Map.of("error", Map.of(
                        "code", status.value(),
                        "type", type,
                        "message", message,
                        "trace_id", traceId == null ? "" : traceId
                )));
    }
}
