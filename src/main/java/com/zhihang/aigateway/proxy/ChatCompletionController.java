package com.zhihang.aigateway.proxy;

import com.zhihang.aigateway.auth.ApiKeyAuthInterceptor;
import com.zhihang.aigateway.auth.ApiKeyContext;
import com.zhihang.aigateway.entity.ModelChannelEntity;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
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

    private final ChannelLookupService channelLookupService;
    private final ChatProxyService chatProxyService;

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

        List<ModelChannelEntity> channels = channelLookupService.findEnabledChannels(request.getModel());
        if (channels.isEmpty()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(errorBody(503, "no_available_channel",
                            "no enabled upstream channel for model: " + request.getModel(), traceId));
        }

        ModelChannelEntity selected = channels.get(0);
        if (request.isStreamRequested()) {
            httpResponse.setHeader("X-Gateway-Channel", selected.getChannelName());
            httpResponse.setHeader("X-Accel-Buffering", "no");
            return chatProxyService.proxyStream(request, selected, apiKey, traceId);
        }

        return chatProxyService.proxySync(request, selected, apiKey, traceId);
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
