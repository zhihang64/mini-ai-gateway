package com.zhihang.aigateway.proxy;

import com.zhihang.aigateway.auth.ApiKeyAuthService;
import com.zhihang.aigateway.auth.ApiKeyContext;
import com.zhihang.aigateway.cache.PromptCacheService;
import com.zhihang.aigateway.entity.ModelChannelEntity;
import com.zhihang.aigateway.guardrail.PiiRedactionContext;
import com.zhihang.aigateway.guardrail.PromptGuardrailService;
import com.zhihang.aigateway.observability.GatewayMetricsRecorder;
import com.zhihang.aigateway.ratelimit.RateLimitResult;
import com.zhihang.aigateway.ratelimit.RateLimitService;
import com.zhihang.aigateway.routing.ChannelRouterService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(ChatCompletionController.class)
class ChatCompletionControllerTest {

    private static final String SYNC_REQ =
            "{\"model\":\"deepseek-chat\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}],\"stream\":false}";
    private static final String STREAM_REQ =
            "{\"model\":\"deepseek-chat\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}],\"stream\":true}";

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private ApiKeyAuthService authService;

    @MockitoBean
    private ChannelRouterService channelRouterService;

    @MockitoBean
    private ChatProxyService chatProxyService;

    @MockitoBean
    private RateLimitService rateLimitService;

    @MockitoBean
    private GatewayMetricsRecorder metricsRecorder;

    @MockitoBean
    private PromptGuardrailService guardrailService;

    @MockitoBean
    private PromptCacheService promptCacheService;

    @BeforeEach
    void allowDefaults() {
        when(rateLimitService.checkBeforeRequest(any())).thenReturn(RateLimitResult.ok(20, 19));
        when(guardrailService.inspectAndSanitize(any())).thenAnswer(inv -> {
            ChatCompletionRequest req = inv.getArgument(0);
            return PromptGuardrailService.GuardrailResult.pass(req, PiiRedactionContext.empty());
        });
        when(promptCacheService.executeWithCacheAndSingleFlight(any(), any(), any(), anyString(), any()))
                .thenAnswer(inv -> {
                    java.util.function.Supplier<ResponseEntity<String>> supplier = inv.getArgument(4);
                    return supplier.get();
                });
    }

    private ApiKeyContext devKey() {
        return ApiKeyContext.builder()
                .id(1L)
                .tenantName("dev-tenant")
                .keyPrefix("sk-gw-dev")
                .qpsLimit(20)
                .dailyTokenLimit(1000000L)
                .allowedModels(List.of("deepseek-chat"))
                .allowedMcpTools(List.of("kb_search"))
                .status("ACTIVE")
                .build();
    }

    private ModelChannelEntity primaryChannel() {
        ModelChannelEntity c = new ModelChannelEntity();
        c.setId(1L);
        c.setChannelName("mock-primary");
        c.setModelName("deepseek-chat");
        c.setBaseUrl("http://localhost:9080/mock/primary/v1");
        c.setApiKeyEncrypted("mock-key");
        c.setPriority(1);
        c.setTimeoutMs(3000);
        c.setStatus("ENABLED");
        return c;
    }

    @Test
    void missingAuthorizationHeaderReturns401() throws Exception {
        mockMvc.perform(post("/v1/chat/completions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(SYNC_REQ))
                .andExpect(status().isUnauthorized())
                .andExpect(header().exists("X-Trace-Id"))
                .andExpect(jsonPath("$.error.type").value("authentication_error"));
    }

    @Test
    void invalidApiKeyReturns401() throws Exception {
        when(authService.authenticate("sk-bad")).thenReturn(Optional.empty());

        mockMvc.perform(post("/v1/chat/completions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer sk-bad")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(SYNC_REQ))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value(401));
    }

    @Test
    void disallowedModelReturns403() throws Exception {
        when(authService.authenticate("sk-gw-dev-2026")).thenReturn(Optional.of(devKey()));

        String forbiddenReq =
                "{\"model\":\"gpt-4-turbo\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"stream\":false}";
        mockMvc.perform(post("/v1/chat/completions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer sk-gw-dev-2026")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(forbiddenReq))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.type").value("permission_error"));
    }

    @Test
    void rateLimitExceededReturns429WithRetryAfterHeader() throws Exception {
        when(authService.authenticate("sk-gw-dev-2026")).thenReturn(Optional.of(devKey()));
        when(rateLimitService.checkBeforeRequest(any()))
                .thenReturn(RateLimitResult.rejected("qps_limit_exceeded", 20, 1));

        mockMvc.perform(post("/v1/chat/completions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer sk-gw-dev-2026")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(SYNC_REQ))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "1"))
                .andExpect(header().string("X-RateLimit-Remaining", "0"))
                .andExpect(jsonPath("$.error.type").value("qps_limit_exceeded"));
    }

    @Test
    void noEnabledChannelReturns503() throws Exception {
        when(authService.authenticate("sk-gw-dev-2026")).thenReturn(Optional.of(devKey()));
        when(channelRouterService.resolveCandidates("deepseek-chat")).thenReturn(List.of());

        mockMvc.perform(post("/v1/chat/completions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer sk-gw-dev-2026")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(SYNC_REQ))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.type").value("no_available_channel"));
    }

    @Test
    void validSyncRequestDelegatesToProxy() throws Exception {
        when(authService.authenticate("sk-gw-dev-2026")).thenReturn(Optional.of(devKey()));
        when(channelRouterService.resolveCandidates("deepseek-chat")).thenReturn(List.of(primaryChannel()));
        when(chatProxyService.proxySyncWithFallback(any(), any(), any(), anyString()))
                .thenReturn(ResponseEntity.ok()
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Gateway-Channel", "mock-primary")
                        .body("{\"id\":\"chatcmpl-1\",\"object\":\"chat.completion\"}"));

        mockMvc.perform(post("/v1/chat/completions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer sk-gw-dev-2026")
                        .header("X-Trace-Id", "trace-sync-001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(SYNC_REQ))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Trace-Id", "trace-sync-001"))
                .andExpect(header().string("X-Gateway-Channel", "mock-primary"))
                .andExpect(jsonPath("$.id").value("chatcmpl-1"));
    }

    @Test
    void validStreamRequestReturnsSseEvents() throws Exception {
        when(authService.authenticate("sk-gw-dev-2026")).thenReturn(Optional.of(devKey()));
        when(channelRouterService.resolveCandidates("deepseek-chat")).thenReturn(List.of(primaryChannel()));

        SseEmitter emitter = new SseEmitter(5000L);
        when(chatProxyService.proxyStreamWithFallback(any(), any(), any(), anyString(), any())).thenAnswer(inv -> {
            Thread.ofVirtual().start(() -> {
                try {
                    emitter.send(SseEmitter.event().data("{\"choices\":[{\"delta\":{\"content\":\"Hi\"}}]}"));
                    emitter.send(SseEmitter.event().data("[DONE]"));
                    emitter.complete();
                } catch (Exception e) {
                    emitter.completeWithError(e);
                }
            });
            return emitter;
        });

        MvcResult started = mockMvc.perform(post("/v1/chat/completions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer sk-gw-dev-2026")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(STREAM_REQ))
                .andExpect(request().asyncStarted())
                .andReturn();

        started.getAsyncResult(5000);
        MvcResult finished = mockMvc.perform(asyncDispatch(started)).andReturn();

        assertThat(finished.getResponse().getContentAsString()).contains("\"content\":\"Hi\"");
        assertThat(finished.getResponse().getContentAsString()).contains("data:[DONE]");
    }

    @Test
    void promptInjectionIsBlockedWith400GuardrailError() throws Exception {
        when(authService.authenticate("sk-gw-dev-2026")).thenReturn(Optional.of(devKey()));
        when(guardrailService.inspectAndSanitize(any()))
                .thenReturn(PromptGuardrailService.GuardrailResult.blocked("prompt_override_en", "injection detected"));

        mockMvc.perform(post("/v1/chat/completions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer sk-gw-dev-2026")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(SYNC_REQ))
                .andExpect(status().isBadRequest())
                .andExpect(header().string("X-Gateway-Guardrail", "blocked:prompt_override_en"))
                .andExpect(jsonPath("$.error.type").value("guardrail_blocked"));
    }
}
