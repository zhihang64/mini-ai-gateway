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

class ChatProxyServiceTest {

    private HttpServer mockUpstream;
    private ChatProxyService proxyService;
    private int port;

    @BeforeEach
    void setUp() throws Exception {
        mockUpstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        port = mockUpstream.getAddress().getPort();
        mockUpstream.createContext("/v1/chat/completions", exchange -> {
            byte[] responseBytes = ("{\"id\":\"chatcmpl-upstream\",\"object\":\"chat.completion\","
                    + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"pong\"}}],"
                    + "\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5,\"total_tokens\":15}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, responseBytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(responseBytes);
            }
        });
        mockUpstream.start();
        proxyService = new ChatProxyService(
                WebClient.builder().build(),
                new ObjectMapper(),
                Mockito.mock(ChannelRouterService.class),
                Mockito.mock(RateLimitService.class),
                Mockito.mock(TraceEventPublisher.class),
                new GatewayMetricsRecorder(new SimpleMeterRegistry()));
    }

    @AfterEach
    void tearDown() {
        if (mockUpstream != null) {
            mockUpstream.stop(0);
        }
    }

    @Test
    void proxySyncForwardsRequestAndPopulatesGatewayHeaders() {
        ChatCompletionRequest req = new ChatCompletionRequest();
        req.setModel("deepseek-chat");
        req.setMessages(List.of(Map.of("role", "user", "content", "ping")));
        req.setStream(false);

        ModelChannelEntity channel = new ModelChannelEntity();
        channel.setId(1L);
        channel.setChannelName("mock-primary");
        channel.setModelName("deepseek-chat");
        channel.setBaseUrl("http://127.0.0.1:" + port + "/v1");
        channel.setApiKeyEncrypted("upstream-secret");
        channel.setTimeoutMs(3000);

        ApiKeyContext ctx = ApiKeyContext.builder()
                .id(1L)
                .tenantName("dev-tenant")
                .status("ACTIVE")
                .build();

        ResponseEntity<String> resp = proxyService.proxySyncWithFallback(req, List.of(channel), ctx, "trace-proxy-sync");

        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        assertThat(resp.getHeaders().getFirst("X-Trace-Id")).isEqualTo("trace-proxy-sync");
        assertThat(resp.getHeaders().getFirst("X-Gateway-Channel")).isEqualTo("mock-primary");
        assertThat(resp.getHeaders().getFirst("X-Gateway-Latency-Ms")).isNotNull();
        assertThat(resp.getBody()).contains("\"content\":\"pong\"");
    }
}
