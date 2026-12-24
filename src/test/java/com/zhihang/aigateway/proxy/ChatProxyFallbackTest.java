package com.zhihang.aigateway.proxy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.zhihang.aigateway.auth.ApiKeyContext;
import com.zhihang.aigateway.entity.ModelChannelEntity;
import com.zhihang.aigateway.observability.GatewayMetricsRecorder;
import com.zhihang.aigateway.observability.TraceEventPublisher;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import com.zhihang.aigateway.ratelimit.RateLimitService;
import com.zhihang.aigateway.routing.ChannelRouterService;
import com.zhihang.aigateway.routing.CircuitBreakerProperties;
import com.zhihang.aigateway.routing.CircuitBreakerRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.ResponseEntity;
import org.springframework.web.reactive.function.client.WebClient;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ChatProxyFallbackTest {

    private HttpServer primaryServer;
    private HttpServer backupServer;
    private ChatProxyService proxyService;
    private CircuitBreakerRegistry registry;
    private int primaryStatus = 429;

    @BeforeEach
    void setUp() throws Exception {
        primaryServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        primaryServer.createContext("/v1/chat/completions", exchange -> {
            byte[] body = ("{\"error\":{\"code\":" + primaryStatus + ",\"message\":\"primary failed\"}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(primaryStatus, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        primaryServer.start();

        backupServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backupServer.createContext("/v1/chat/completions", exchange -> {
            byte[] body = ("{\"id\":\"chatcmpl-backup\",\"object\":\"chat.completion\","
                    + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"from-backup\"}}],"
                    + "\"usage\":{\"prompt_tokens\":8,\"completion_tokens\":3,\"total_tokens\":11}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        backupServer.start();

        CircuitBreakerProperties props = new CircuitBreakerProperties();
        registry = new CircuitBreakerRegistry(props);
        ChannelRouterService router = new ChannelRouterService(Mockito.mock(ChannelLookupService.class), registry);
        proxyService = new ChatProxyService(
                WebClient.builder().build(),
                new ObjectMapper(),
                router,
                Mockito.mock(RateLimitService.class),
                Mockito.mock(TraceEventPublisher.class),
                new GatewayMetricsRecorder(new SimpleMeterRegistry()));
    }

    @AfterEach
    void tearDown() {
        if (primaryServer != null) primaryServer.stop(0);
        if (backupServer != null) backupServer.stop(0);
    }

    private ModelChannelEntity channel(long id, String name, int port, int priority) {
        ModelChannelEntity c = new ModelChannelEntity();
        c.setId(id);
        c.setChannelName(name);
        c.setModelName("deepseek-chat");
        c.setBaseUrl("http://127.0.0.1:" + port + "/v1");
        c.setApiKeyEncrypted("k");
        c.setPriority(priority);
        c.setTimeoutMs(3000);
        return c;
    }

    @Test
    void primary429AutomaticallyFallsBackToBackup() {
        primaryStatus = 429;
        ChatCompletionRequest req = new ChatCompletionRequest();
        req.setModel("deepseek-chat");
        req.setMessages(List.of(Map.of("role", "user", "content", "hello")));

        ModelChannelEntity primary = channel(1L, "mock-primary", primaryServer.getAddress().getPort(), 1);
        ModelChannelEntity backup = channel(2L, "mock-backup", backupServer.getAddress().getPort(), 2);
        ApiKeyContext ctx = ApiKeyContext.builder().id(1L).tenantName("dev").status("ACTIVE").build();

        ResponseEntity<String> resp = proxyService.proxySyncWithFallback(
                req, List.of(primary, backup), ctx, "trace-fb-1");

        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        assertThat(resp.getHeaders().getFirst("X-Gateway-Channel")).isEqualTo("mock-backup");
        assertThat(resp.getHeaders().getFirst("X-Gateway-Fallback")).isEqualTo("true");
        assertThat(resp.getHeaders().getFirst("X-Gateway-Attempts")).isEqualTo("2");
        assertThat(resp.getBody()).contains("from-backup");
        assertThat(registry.getOrCreate(primary).snapshot().get("failureCount")).isEqualTo(1);
    }

    @Test
    void client400DoesNotTriggerFallbackOrCircuitFailure() {
        primaryStatus = 400;
        ChatCompletionRequest req = new ChatCompletionRequest();
        req.setModel("deepseek-chat");
        req.setMessages(List.of(Map.of("role", "user", "content", "bad prompt")));

        ModelChannelEntity primary = channel(1L, "mock-primary", primaryServer.getAddress().getPort(), 1);
        ModelChannelEntity backup = channel(2L, "mock-backup", backupServer.getAddress().getPort(), 2);
        ApiKeyContext ctx = ApiKeyContext.builder().id(1L).tenantName("dev").status("ACTIVE").build();

        ResponseEntity<String> resp = proxyService.proxySyncWithFallback(
                req, List.of(primary, backup), ctx, "trace-400");

        assertThat(resp.getStatusCode().value()).isEqualTo(400);
        assertThat(resp.getHeaders().getFirst("X-Gateway-Channel")).isEqualTo("mock-primary");
        assertThat(resp.getHeaders().getFirst("X-Gateway-Fallback")).isEqualTo("false");
        assertThat(registry.getOrCreate(primary).snapshot().get("failureCount")).isEqualTo(0);
    }
}
