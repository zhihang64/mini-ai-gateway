package com.zhihang.aigateway.mock;

import com.zhihang.aigateway.common.ApiResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 可控的 OpenAI 兼容 Mock 上游：用于 M2 降级测试与 M5 压测，避免消耗真实付费 API。
 */
@Slf4j
@RestController
@RequestMapping("/mock")
@RequiredArgsConstructor
public class MockLlmController {

    private static final String[] TOKENS = {"Hello", " from", " mock", " LLM"};

    private final MockRegistry registry;

    @GetMapping("/admin/profiles")
    public ApiResponse<Map<String, MockChannelProfile>> profiles() {
        return ApiResponse.ok(registry.all());
    }

    @PutMapping("/admin/profiles/{channel}")
    public ApiResponse<MockChannelProfile> updateProfile(@PathVariable String channel,
                                                         @Valid @RequestBody MockChannelProfile profile) {
        return ApiResponse.ok(registry.update(channel, profile));
    }

    @PostMapping("/{channel}/v1/chat/completions")
    public Object chatCompletions(@PathVariable String channel,
                                  @RequestBody Map<String, Object> body) {
        MockChannelProfile profile = registry.get(channel);
        String model = String.valueOf(body.getOrDefault("model", "mock-model"));
        boolean stream = Boolean.TRUE.equals(body.get("stream"));

        boolean injectError = profile.getForcedStatus() != 200
                || ThreadLocalRandom.current().nextDouble() < profile.getErrorRate();
        if (injectError) {
            sleep(profile.getFirstTokenDelayMs());
            int status = profile.getForcedStatus() != 200 ? profile.getForcedStatus() : 500;
            return ResponseEntity.status(status)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(errorBody(status, channel));
        }

        if (stream) {
            return streamCompletion(channel, model, profile);
        }

        sleep(profile.getFirstTokenDelayMs() + 3L * profile.getChunkIntervalMs());
        return ResponseEntity.ok(completionBody(channel, model));
    }

    private SseEmitter streamCompletion(String channel, String model, MockChannelProfile profile) {
        SseEmitter emitter = new SseEmitter(60_000L);
        String id = "chatcmpl-" + UUID.randomUUID();
        long created = System.currentTimeMillis() / 1000;

        Thread.ofVirtual().start(() -> {
            try {
                sleep(profile.getFirstTokenDelayMs());
                for (int i = 0; i < TOKENS.length; i++) {
                    if (i > 0) {
                        sleep(profile.getChunkIntervalMs());
                    }
                    emitter.send(SseEmitter.event().data(chunk(id, created, model, TOKENS[i], null, null),
                            MediaType.APPLICATION_JSON));
                }
                Map<String, Object> usage = usage();
                emitter.send(SseEmitter.event().data(chunk(id, created, model, null, "stop", usage),
                        MediaType.APPLICATION_JSON));
                emitter.send(SseEmitter.event().data("[DONE]"));
                emitter.complete();
            } catch (Exception e) {
                log.warn("mock stream on channel {} aborted: {}", channel, e.getMessage());
                emitter.completeWithError(e);
            }
        });
        return emitter;
    }

    private Map<String, Object> chunk(String id, long created, String model, String content,
                                      String finishReason, Map<String, Object> usage) {
        Map<String, Object> delta = new LinkedHashMap<>();
        if (content != null) {
            delta.put("content", content);
        }
        Map<String, Object> choice = new LinkedHashMap<>();
        choice.put("index", 0);
        choice.put("delta", delta);
        choice.put("finish_reason", finishReason);

        Map<String, Object> chunk = new LinkedHashMap<>();
        chunk.put("id", id);
        chunk.put("object", "chat.completion.chunk");
        chunk.put("created", created);
        chunk.put("model", model);
        chunk.put("choices", List.of(choice));
        if (usage != null) {
            chunk.put("usage", usage);
        }
        return chunk;
    }

    private Map<String, Object> completionBody(String channel, String model) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "assistant");
        message.put("content", "Hello from mock LLM [" + channel + "]");

        Map<String, Object> choice = new LinkedHashMap<>();
        choice.put("index", 0);
        choice.put("message", message);
        choice.put("finish_reason", "stop");

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", "chatcmpl-" + UUID.randomUUID());
        body.put("object", "chat.completion");
        body.put("created", System.currentTimeMillis() / 1000);
        body.put("model", model);
        body.put("choices", List.of(choice));
        body.put("usage", usage());
        return body;
    }

    private Map<String, Object> usage() {
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("prompt_tokens", 12);
        usage.put("completion_tokens", TOKENS.length);
        usage.put("total_tokens", 12 + TOKENS.length);
        return usage;
    }

    private Map<String, Object> errorBody(int status, String channel) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("message", "mock channel [" + channel + "] injected failure");
        error.put("type", status == 429 ? "rate_limit_exceeded" : "server_error");
        error.put("code", status);
        return Map.of("error", error);
    }

    private static void sleep(long ms) {
        if (ms <= 0) {
            return;
        }
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
