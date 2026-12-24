package com.zhihang.aigateway.mock;

import com.zhihang.aigateway.auth.ApiKeyAuthService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(MockLlmController.class)
@Import(MockRegistry.class)
class MockLlmControllerTest {

    private static final String NON_STREAM_BODY =
            "{\"model\":\"deepseek-chat\",\"messages\":[{\"role\":\"user\",\"content\":\"ping\"}],\"stream\":false}";
    private static final String STREAM_BODY =
            "{\"model\":\"deepseek-chat\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"stream\":true}";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private MockRegistry registry;

    @MockitoBean
    private ApiKeyAuthService apiKeyAuthService;

    @BeforeEach
    void resetRegistry() {
        registry.reset();
    }

    @Test
    void nonStreamingCompletionReturnsOpenAiShape() throws Exception {
        mockMvc.perform(post("/mock/primary/v1/chat/completions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(NON_STREAM_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.object").value("chat.completion"))
                .andExpect(jsonPath("$.choices[0].message.content").value("Hello from mock LLM [primary]"))
                .andExpect(jsonPath("$.usage.total_tokens").value(16));
    }

    @Test
    void faultInjectionOnlyAffectsTargetChannel() throws Exception {
        mockMvc.perform(put("/mock/admin/profiles/primary")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"firstTokenDelayMs\":0,\"chunkIntervalMs\":0,\"forcedStatus\":429,\"errorRate\":0.0}"))
                .andExpect(status().isOk());

        mockMvc.perform(post("/mock/primary/v1/chat/completions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(NON_STREAM_BODY))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.error.type").value("rate_limit_exceeded"));

        mockMvc.perform(post("/mock/backup/v1/chat/completions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(NON_STREAM_BODY))
                .andExpect(status().isOk());
    }

    @Test
    void streamingCompletionEmitsChunksAndDone() throws Exception {
        MvcResult started = mockMvc.perform(post("/mock/primary/v1/chat/completions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(STREAM_BODY))
                .andExpect(request().asyncStarted())
                .andReturn();

        started.getAsyncResult(5000);
        MvcResult finished = mockMvc.perform(asyncDispatch(started)).andReturn();

        String sse = finished.getResponse().getContentAsString();
        assertThat(sse).contains("data:");
        assertThat(sse).contains("chat.completion.chunk");
        assertThat(sse).contains("\"content\":\"Hello\"");
        assertThat(sse).contains("data:[DONE]");
    }
}
