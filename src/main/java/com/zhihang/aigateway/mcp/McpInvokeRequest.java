package com.zhihang.aigateway.mcp;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

import java.util.Collections;
import java.util.Map;

/**
 * 网关 MCP 工具调用请求体（封装为标准 JSON-RPC 2.0 转发给下游 MCP Server）。
 */
@Data
public class McpInvokeRequest {

    @NotBlank(message = "toolName must not be blank")
    private String toolName;

    @NotBlank(message = "sessionId must not be blank")
    private String sessionId;

    private Map<String, Object> arguments = Collections.emptyMap();
}
