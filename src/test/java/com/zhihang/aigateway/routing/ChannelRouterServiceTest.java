package com.zhihang.aigateway.routing;

import com.zhihang.aigateway.entity.ModelChannelEntity;
import com.zhihang.aigateway.proxy.ChannelLookupService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ChannelRouterServiceTest {

    @Mock
    private ChannelLookupService lookupService;

    private CircuitBreakerRegistry registry;
    private ChannelRouterService routerService;

    @BeforeEach
    void setUp() {
        CircuitBreakerProperties props = new CircuitBreakerProperties();
        props.setWindowSize(4);
        props.setMinimumCalls(2);
        props.setFailureRateThreshold(0.5);
        props.setOpenStateDurationMs(60_000L);
        registry = new CircuitBreakerRegistry(props);
        routerService = new ChannelRouterService(lookupService, registry);
    }

    private ModelChannelEntity channel(long id, String name, int priority) {
        ModelChannelEntity c = new ModelChannelEntity();
        c.setId(id);
        c.setChannelName(name);
        c.setModelName("deepseek-chat");
        c.setPriority(priority);
        c.setWeight(100);
        c.setStatus("ENABLED");
        return c;
    }

    @Test
    void ordersByPriorityAndSkipsOpenCircuit() {
        ModelChannelEntity primary = channel(1L, "mock-primary", 1);
        ModelChannelEntity backup = channel(2L, "mock-backup", 2);
        when(lookupService.findEnabledChannels("deepseek-chat")).thenReturn(List.of(primary, backup));

        // Healthy: primary first, then backup
        assertThat(routerService.resolveCandidates("deepseek-chat"))
                .extracting(ModelChannelEntity::getChannelName)
                .containsExactly("mock-primary", "mock-backup");

        // Trip primary circuit breaker
        routerService.recordFailure(primary);
        routerService.recordFailure(primary);

        // Now primary is OPEN and automatically skipped
        assertThat(routerService.resolveCandidates("deepseek-chat"))
                .extracting(ModelChannelEntity::getChannelName)
                .containsExactly("mock-backup");
    }
}
