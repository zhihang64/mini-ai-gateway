package com.zhihang.aigateway.mcp;

import com.zhihang.aigateway.auth.ApiKeyAuthService;
import com.zhihang.aigateway.auth.ApiKeyContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(McpProxyController.class)
class McpProxyControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private ApiKeyAuthService authService;

    @MockitoBean
    private McpProxyService mcpProxyService;

    @Test
    void rejectsUnauthenticatedMcpInvokeWith401() throws Exception {
        mockMvc.perform(post("/mcp/invoke")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"toolName\":\"kb_search\",\"sessionId\":\"s1\"}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void delegatesAuthenticatedMcpInvokeToProxyService() throws Exception {
        ApiKeyContext ctx = ApiKeyContext.builder()
                .id(1L).tenantName("dev").allowedMcpTools(List.of("kb_search")).status("ACTIVE").build();
        when(authService.authenticate("sk-gw-dev-2026")).thenReturn(Optional.of(ctx));
        when(mcpProxyService.invoke(any(), any(), anyString()))
                .thenReturn(ResponseEntity.ok(Map.of("jsonrpc", "2.0", "result", Map.of("hits", 3))));

        mockMvc.perform(post("/mcp/invoke")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer sk-gw-dev-2026")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"toolName\":\"kb_search\",\"sessionId\":\"s1\",\"arguments\":{\"q\":\"java\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.hits").value(3));
    }
}
