package com.zhihang.aigateway.mcp;

import com.zhihang.aigateway.entity.McpServerEntity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class McpLoopGuardTest {

    @Mock
    private StringRedisTemplate redisTemplate;

    @Mock
    private ValueOperations<String, String> valueOps;

    private McpLoopGuard loopGuard;

    @BeforeEach
    void setUp() {
        loopGuard = new McpLoopGuard(redisTemplate);
    }

    @Test
    void allowsUpToMaxCallsAndBlocksLoopOnOverflow() {
        McpServerEntity server = new McpServerEntity();
        server.setToolName("kb_search");
        server.setMaxCallsPerSession(2);

        String expectedKey = "gw:mcp:sess:1:sess-abc:kb_search";
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.increment(expectedKey)).thenReturn(1L, 2L, 3L);

        assertThat(loopGuard.tryAcquire(1L, "sess-abc", server).allowed()).isTrue();
        verify(redisTemplate).expire(eq(expectedKey), any(Duration.class));
        assertThat(loopGuard.tryAcquire(1L, "sess-abc", server).allowed()).isTrue();

        McpLoopGuard.LoopCheckResult third = loopGuard.tryAcquire(1L, "sess-abc", server);
        assertThat(third.allowed()).isFalse();
        assertThat(third.currentCalls()).isEqualTo(3);
    }
}
