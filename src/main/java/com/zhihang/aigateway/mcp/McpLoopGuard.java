package com.zhihang.aigateway.mcp;

import com.zhihang.aigateway.entity.McpServerEntity;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Agent 工具调用防死循环守卫：
 * 按 (apiKeyId, sessionId, toolName) 在 Redis 计数，单会话超过 maxCallsPerSession 立即熔断拦截。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class McpLoopGuard {

    static final String SESSION_KEY_PREFIX = "gw:mcp:sess:";
    private static final Duration SESSION_TTL = Duration.ofMinutes(30);

    private final StringRedisTemplate redisTemplate;

    public LoopCheckResult tryAcquire(Long apiKeyId, String sessionId, McpServerEntity server) {
        int maxCalls = server.getMaxCallsPerSession() != null && server.getMaxCallsPerSession() > 0
                ? server.getMaxCallsPerSession() : 10;
        String key = SESSION_KEY_PREFIX + apiKeyId + ":" + sessionId + ":" + server.getToolName();

        try {
            Long current = redisTemplate.opsForValue().increment(key);
            if (current == null) {
                return new LoopCheckResult(true, 1, maxCalls);
            }
            if (current == 1L) {
                redisTemplate.expire(key, SESSION_TTL);
            }
            boolean allowed = current <= maxCalls;
            return new LoopCheckResult(allowed, current.intValue(), maxCalls);
        } catch (Exception e) {
            log.warn("Redis unavailable during MCP loop check for key={}, failing open: {}", key, e.getMessage());
            return new LoopCheckResult(true, 0, maxCalls);
        }
    }

    public record LoopCheckResult(boolean allowed, int currentCalls, int maxCalls) {
    }
}
