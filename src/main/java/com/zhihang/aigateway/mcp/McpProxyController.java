package com.zhihang.aigateway.mcp;

import com.zhihang.aigateway.auth.ApiKeyAuthInterceptor;
import com.zhihang.aigateway.auth.ApiKeyContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * MCP 工具安全代理入口：POST /mcp/invoke（受 ApiKeyAuthInterceptor 保护）
 */
@RestController
@RequestMapping("/mcp")
@RequiredArgsConstructor
public class McpProxyController {

    private final McpProxyService mcpProxyService;

    @PostMapping("/invoke")
    public ResponseEntity<Object> invoke(@Valid @RequestBody McpInvokeRequest request,
                                         HttpServletRequest httpRequest) {
        ApiKeyContext apiKey = (ApiKeyContext) httpRequest.getAttribute(ApiKeyAuthInterceptor.ATTR_API_KEY);
        String traceId = (String) httpRequest.getAttribute(ApiKeyAuthInterceptor.ATTR_TRACE_ID);
        return mcpProxyService.invoke(request, apiKey, traceId);
    }
}
