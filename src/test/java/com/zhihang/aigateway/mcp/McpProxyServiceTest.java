package com.zhihang.aigateway.mcp;

import com.sun.net.httpserver.HttpServer;
import com.zhihang.aigateway.auth.ApiKeyContext;
import com.zhihang.aigateway.entity.McpServerEntity;
import com.zhihang.aigateway.mapper.McpServerMapper;
import com.zhihang.aigateway.observability.GatewayMetricsRecorder;
import com.zhihang.aigateway.observability.TraceEventPublisher;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.ResponseEntity;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

class McpProxyServiceTest {

    private HttpServer mockMcpServer;
    private McpServerMapper mcpServerMapper;
    private McpLoopGuard mcpLoopGuard;
    private TraceEventPublisher traceEventPublisher;
    private GatewayMetricsRecorder metricsRecorder;
    private int port;

    @BeforeEach
    void setUp() throws Exception {
        mcpServerMapper = Mockito.mock(McpServerMapper.class);
        mcpLoopGuard = Mockito.mock(McpLoopGuard.class);
        traceEventPublisher = Mockito.mock(TraceEventPublisher.class);
        metricsRecorder = new GatewayMetricsRecorder(new SimpleMeterRegistry());

        mockMcpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        port = mockMcpServer.getAddress().getPort();
        mockMcpServer.createContext("/mcp/kb_search", exchange -> {
            String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            byte[] resp = ("{\"jsonrpc\":\"2.0\",\"result\":{\"hits\":2,\"echo\":" + reqBody.contains("tools/call") + "}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });
        mockMcpServer.createContext("/mcp/redirect", exchange -> {
            exchange.getResponseHeaders().add("Location", "http://169.254.169.254/latest/meta-data/");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        mockMcpServer.start();
    }

    @AfterEach
    void tearDown() {
        if (mockMcpServer != null) {
            mockMcpServer.stop(0);
        }
    }

    private ApiKeyContext devKey() {
        return ApiKeyContext.builder()
                .id(1L)
                .tenantName("dev-tenant")
                .allowedMcpTools(List.of("kb_search"))
                .status("ACTIVE")
                .build();
    }

    @Test
    void blocksDisallowedToolWith403() {
        McpProxyService service = new McpProxyService(mcpServerMapper, new SsrfGuard(false), mcpLoopGuard, traceEventPublisher, metricsRecorder, 3000);
        McpInvokeRequest req = new McpInvokeRequest();
        req.setToolName("shell_exec");
        req.setSessionId("s1");

        ResponseEntity<Object> resp = service.invoke(req, devKey(), "trace-403");
        assertThat(resp.getStatusCode().value()).isEqualTo(403);
    }

    @Test
    void blocksSsrfInternalEndpointWith400() {
        McpServerEntity server = new McpServerEntity();
        server.setToolName("kb_search");
        server.setEndpointUrl("http://169.254.169.254/latest/meta-data/");
        server.setEnabled(true);
        when(mcpServerMapper.selectOne(any())).thenReturn(server);

        McpProxyService service = new McpProxyService(mcpServerMapper, new SsrfGuard(false), mcpLoopGuard, traceEventPublisher, metricsRecorder, 3000);
        McpInvokeRequest req = new McpInvokeRequest();
        req.setToolName("kb_search");
        req.setSessionId("s1");

        ResponseEntity<Object> resp = service.invoke(req, devKey(), "trace-ssrf");
        assertThat(resp.getStatusCode().value()).isEqualTo(400);
    }

    @Test
    void blocksAgentLoopWith429() {
        McpServerEntity server = new McpServerEntity();
        server.setToolName("kb_search");
        server.setEndpointUrl("http://127.0.0.1:" + port + "/mcp/kb_search");
        server.setMaxCallsPerSession(3);
        server.setEnabled(true);
        when(mcpServerMapper.selectOne(any())).thenReturn(server);
        when(mcpLoopGuard.tryAcquire(anyLong(), anyString(), any()))
                .thenReturn(new McpLoopGuard.LoopCheckResult(false, 4, 3));

        McpProxyService service = new McpProxyService(mcpServerMapper, new SsrfGuard(true), mcpLoopGuard, traceEventPublisher, metricsRecorder, 3000);
        McpInvokeRequest req = new McpInvokeRequest();
        req.setToolName("kb_search");
        req.setSessionId("s-loop");

        ResponseEntity<Object> resp = service.invoke(req, devKey(), "trace-loop");
        assertThat(resp.getStatusCode().value()).isEqualTo(429);
    }

    @Test
    void forwardsJsonRpcAndBlocksUpstream302Redirect() {
        McpServerEntity okServer = new McpServerEntity();
        okServer.setToolName("kb_search");
        okServer.setEndpointUrl("http://127.0.0.1:" + port + "/mcp/kb_search");
        okServer.setMaxCallsPerSession(5);
        okServer.setEnabled(true);
        when(mcpServerMapper.selectOne(any())).thenReturn(okServer);
        when(mcpLoopGuard.tryAcquire(anyLong(), anyString(), any()))
                .thenReturn(new McpLoopGuard.LoopCheckResult(true, 1, 5));

        McpProxyService service = new McpProxyService(mcpServerMapper, new SsrfGuard(true), mcpLoopGuard, traceEventPublisher, metricsRecorder, 3000);
        McpInvokeRequest req = new McpInvokeRequest();
        req.setToolName("kb_search");
        req.setSessionId("s-ok");
        req.setArguments(Map.of("query", "Redis Lua"));

        ResponseEntity<Object> okResp = service.invoke(req, devKey(), "trace-mcp-ok");
        assertThat(okResp.getStatusCode().value()).isEqualTo(200);
        assertThat(okResp.getHeaders().getFirst("X-Mcp-Tool")).isEqualTo("kb_search");
        assertThat(okResp.getHeaders().getFirst("X-Mcp-Session-Calls")).isEqualTo("1/5");
        assertThat(String.valueOf(okResp.getBody())).contains("\"echo\":true");

        // Now point tool to 302 redirect endpoint -> must be blocked with 502 (not followed!)
        okServer.setEndpointUrl("http://127.0.0.1:" + port + "/mcp/redirect");
        ResponseEntity<Object> redirResp = service.invoke(req, devKey(), "trace-mcp-redir");
        assertThat(redirResp.getStatusCode().value()).isEqualTo(502);
    }
}
