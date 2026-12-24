package com.zhihang.aigateway.billing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.zhihang.aigateway.auth.ApiKeyContext;
import com.zhihang.aigateway.entity.ModelChannelEntity;
import com.zhihang.aigateway.guardrail.PiiRedactionContext;
import com.zhihang.aigateway.guardrail.PromptGuardrailService;
import com.zhihang.aigateway.observability.GatewayMetricsRecorder;
import com.zhihang.aigateway.observability.GatewayTraceEvent;
import com.zhihang.aigateway.observability.TraceEventPublisher;
import com.zhihang.aigateway.proxy.ChatCompletionRequest;
import com.zhihang.aigateway.proxy.ChatProxyService;
import com.zhihang.aigateway.ratelimit.RateLimitService;
import com.zhihang.aigateway.routing.ChannelRouterService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

class BillingEngineTest {

    @Test
    void estimatesMixedChineseEnglishTokensAndComputesExactModelCost() {
        TokenEstimator estimator = new TokenEstimator();
        int tokens = estimator.estimateTextTokens("你好世界，Spring Boot 3 Gateway!");
        assertThat(tokens).isGreaterThanOrEqualTo(8);

        ModelCostCalculator calculator = new ModelCostCalculator();
        // deepseek-chat: $0.27/1M input + $1.10/1M output
        BigDecimal cost = calculator.calculateUsd("deepseek-chat", 1_000_000, 1_000_000);
        assertThat(cost).isEqualByComparingTo("1.370000");
    }

    @Test
    void sseWithoutUpstreamUsageStillDeductsFallbackEstimatedTokens() throws Exception {
        HttpServer sseServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = sseServer.getAddress().getPort();
        sseServer.createContext("/v1/chat/completions", exchange -> {
            String ssePayload = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"您好，手机号<PHO\"}}]}\n\n"
                    + "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"NE_1>已确认\"}}]}\n\n"
                    + "data: [DONE]\n\n";
            byte[] bytes = ssePayload.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream;charset=UTF-8");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        sseServer.start();

        try {
            RateLimitService rateLimitService = Mockito.mock(RateLimitService.class);
            TraceEventPublisher tracePublisher = Mockito.mock(TraceEventPublisher.class);
            SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
            ChatProxyService proxyService = new ChatProxyService(
                    WebClient.builder().build(),
                    new ObjectMapper(),
                    Mockito.mock(ChannelRouterService.class),
                    rateLimitService,
                    tracePublisher,
                    new GatewayMetricsRecorder(meterRegistry),
                    new PromptGuardrailService(true, true, true, true),
                    new TokenEstimator(),
                    new ModelCostCalculator()
            );

            ChatCompletionRequest req = new ChatCompletionRequest();
            req.setModel("deepseek-chat");
            req.setStream(true);
            req.setMessages(List.of(Map.of("role", "user", "content", "请核对我的手机号<PHONE_1>")));

            ModelChannelEntity ch = new ModelChannelEntity();
            ch.setId(1L);
            ch.setChannelName("mock-sse");
            ch.setModelName("deepseek-chat");
            ch.setBaseUrl("http://127.0.0.1:" + port + "/v1");
            ch.setApiKeyEncrypted("k");
            ch.setTimeoutMs(3000);

            ApiKeyContext apiKey = ApiKeyContext.builder().id(1L).tenantName("dev").status("ACTIVE").build();
            PiiRedactionContext piiCtx = new PiiRedactionContext();
            piiCtx.register("PHONE", "13812345678");

            proxyService.proxyStreamWithFallback(req, List.of(ch), apiKey, "trace-sse-est", piiCtx);

            ArgumentCaptor<Integer> deductedCaptor = ArgumentCaptor.forClass(Integer.class);
            verify(rateLimitService, timeout(5000)).deductTokens(any(), deductedCaptor.capture());
            assertThat(deductedCaptor.getValue()).isGreaterThan(0);

            ArgumentCaptor<GatewayTraceEvent> traceCaptor = ArgumentCaptor.forClass(GatewayTraceEvent.class);
            verify(tracePublisher, timeout(5000)).publish(traceCaptor.capture());
            assertThat(traceCaptor.getValue().getPromptTokens()).isGreaterThan(0);
            assertThat(traceCaptor.getValue().getCompletionTokens()).isGreaterThan(0);
            assertThat(meterRegistry.get("gateway_cost_usd_total").counter().count()).isGreaterThan(0.0);
        } finally {
            sseServer.stop(0);
        }
    }
}
