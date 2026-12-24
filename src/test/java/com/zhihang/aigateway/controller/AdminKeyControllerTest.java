package com.zhihang.aigateway.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhihang.aigateway.auth.ApiKeyAuthService;
import com.zhihang.aigateway.common.ApiResponse;
import com.zhihang.aigateway.entity.ApiKeyEntity;
import com.zhihang.aigateway.mapper.ApiKeyMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AdminKeyControllerTest {

    @Mock
    private ApiKeyMapper apiKeyMapper;

    @Mock
    private ApiKeyAuthService authService;

    private AdminKeyController controller;

    @BeforeEach
    void setUp() {
        controller = new AdminKeyController(apiKeyMapper, authService, new ObjectMapper());
    }

    @Test
    void createStoresSha256HashAndReturnsPlaintextOnce() throws Exception {
        AdminKeyController.CreateKeyRequest req = new AdminKeyController.CreateKeyRequest();
        req.setTenantName("demo-team");
        req.setQpsLimit(50);
        req.setDailyTokenLimit(500_000L);
        req.setAllowedModels(List.of("deepseek-chat"));
        req.setAllowedMcpTools(List.of("kb_search"));

        ApiResponse<Map<String, Object>> resp = controller.create(req);

        String rawKey = (String) resp.getData().get("apiKeyOnce");
        assertThat(rawKey).startsWith("sk-gw-");

        ArgumentCaptor<ApiKeyEntity> captor = ArgumentCaptor.forClass(ApiKeyEntity.class);
        verify(apiKeyMapper).insert(captor.capture());
        assertThat(captor.getValue().getKeyHash()).isEqualTo(ApiKeyAuthService.sha256Hex(rawKey));
        assertThat(captor.getValue().getStatus()).isEqualTo("ACTIVE");
    }

    @Test
    void disableUpdatesDatabaseBeforeEvictingRedisCache() {
        ApiKeyEntity existing = new ApiKeyEntity();
        existing.setId(9L);
        existing.setKeyHash("abc123hash");
        existing.setStatus("ACTIVE");
        when(apiKeyMapper.selectById(9L)).thenReturn(existing);

        ApiResponse<Map<String, Object>> resp = controller.disable(9L);

        assertThat(resp.getData().get("status")).isEqualTo("DISABLED");
        assertThat(resp.getData().get("cacheEvicted")).isEqualTo(true);

        // 严格验证 Cache-Aside 顺序：先更新 DB，再删缓存
        InOrder order = inOrder(apiKeyMapper, authService);
        order.verify(apiKeyMapper).updateById(existing);
        order.verify(authService).evictByHash("abc123hash");
    }
}
