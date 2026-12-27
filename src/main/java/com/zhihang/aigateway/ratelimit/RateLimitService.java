package com.zhihang.aigateway.ratelimit;

import com.zhihang.aigateway.auth.ApiKeyContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;

/**
 * 租户级双维度分布式限流服务（基于 Redis + Lua 脚本保证原子性）：
 * 1. QPS 滑动窗口（ZSET）：消除固定窗口边界 2 倍突刺问题
 * 2. 日 Token 预算（String INCRBY）：请求前预检 + 请求完成后按真实 usage 回扣
 * 3. Redis 故障时执行 Fail-Open 降级放行，确保限流中间件抖动不拖垮网关主链路
 */
@Slf4j
@Service
public class RateLimitService {

    static final String QPS_KEY_PREFIX = "gw:rl:qps:";
    static final String TOKEN_KEY_PREFIX = "gw:rl:tok:";
    private static final long WINDOW_MS = 1000L;
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter DAY_FMT = DateTimeFormatter.BASIC_ISO_DATE;

    private final StringRedisTemplate redisTemplate;
    private final DefaultRedisScript<List> qpsScript;
    private final DefaultRedisScript<List> tokenScript;
    private final Clock clock;

    @Autowired
    public RateLimitService(StringRedisTemplate redisTemplate) {
        this(redisTemplate, Clock.system(SHANGHAI));
    }

    RateLimitService(StringRedisTemplate redisTemplate, Clock clock) {
        this.redisTemplate = redisTemplate;
        this.clock = clock;

        this.qpsScript = new DefaultRedisScript<>();
        this.qpsScript.setLocation(new ClassPathResource("lua/sliding_window_qps.lua"));
        this.qpsScript.setResultType(List.class);

        this.tokenScript = new DefaultRedisScript<>();
        this.tokenScript.setLocation(new ClassPathResource("lua/daily_token_quota.lua"));
        this.tokenScript.setResultType(List.class);
    }

    public RateLimitResult checkBeforeRequest(ApiKeyContext ctx) {
        int qpsLimit = ctx.getQpsLimit() != null && ctx.getQpsLimit() > 0 ? ctx.getQpsLimit() : 20;
        long dailyTokenLimit = ctx.getDailyTokenLimit() != null && ctx.getDailyTokenLimit() > 0
                ? ctx.getDailyTokenLimit() : 1_000_000L;

        try {
            // 1. 滑动窗口 QPS 限流检查
            String qpsKey = QPS_KEY_PREFIX + ctx.getId();
            long nowMs = clock.millis();
            String member = nowMs + ":" + UUID.randomUUID();
            @SuppressWarnings("unchecked")
            List<Object> qpsRes = redisTemplate.execute(
                    qpsScript,
                    List.of(qpsKey),
                    String.valueOf(nowMs),
                    String.valueOf(WINDOW_MS),
                    String.valueOf(qpsLimit),
                    member
            );
            if (qpsRes != null && qpsRes.size() >= 3) {
                long allowed = toLong(qpsRes.get(0));
                long remaining = toLong(qpsRes.get(1));
                long retryAfterMs = toLong(qpsRes.get(2));
                if (allowed == 0L) {
                    long retrySec = Math.max(1L, (long) Math.ceil(retryAfterMs / 1000.0));
                    return RateLimitResult.rejected("qps_limit_exceeded", qpsLimit, retrySec);
                }

                // 2. 日 Token 预算预检（delta = 0）
                String tokenKey = tokenKey(ctx.getId());
                @SuppressWarnings("unchecked")
                List<Object> tokRes = redisTemplate.execute(
                        tokenScript,
                        List.of(tokenKey),
                        "0",
                        String.valueOf(dailyTokenLimit),
                        String.valueOf(secondsUntilMidnight())
                );
                if (tokRes != null && !tokRes.isEmpty() && toLong(tokRes.get(0)) == 0L) {
                    return RateLimitResult.rejected("daily_token_quota_exceeded", dailyTokenLimit, secondsUntilMidnight());
                }
                return RateLimitResult.ok(qpsLimit, remaining);
            }
            return RateLimitResult.ok(qpsLimit, qpsLimit);
        } catch (Exception e) {
            log.warn("Redis unavailable during rate limit check for apiKeyId={}, failing open: {}",
                    ctx.getId(), e.getMessage());
            return RateLimitResult.ok(qpsLimit, qpsLimit);
        }
    }

    public void deductTokens(ApiKeyContext ctx, int totalTokens) {
        if (ctx == null || ctx.getId() == null || totalTokens <= 0) {
            return;
        }
        long dailyTokenLimit = ctx.getDailyTokenLimit() != null && ctx.getDailyTokenLimit() > 0
                ? ctx.getDailyTokenLimit() : 1_000_000L;
        try {
            redisTemplate.execute(
                    tokenScript,
                    List.of(tokenKey(ctx.getId())),
                    String.valueOf(totalTokens),
                    String.valueOf(dailyTokenLimit),
                    String.valueOf(secondsUntilMidnight())
            );
        } catch (Exception e) {
            log.warn("Redis unavailable during token quota deduction for apiKeyId={}: {}",
                    ctx.getId(), e.getMessage());
        }
    }

    String tokenKey(Long apiKeyId) {
        String today = LocalDate.now(clock.withZone(SHANGHAI)).format(DAY_FMT);
        return TOKEN_KEY_PREFIX + apiKeyId + ":" + today;
    }

    long secondsUntilMidnight() {
        ZonedDateTime now = ZonedDateTime.now(clock.withZone(SHANGHAI));
        ZonedDateTime nextMidnight = now.toLocalDate().plusDays(1).atStartOfDay(SHANGHAI);
        return Math.max(60L, Duration.between(now, nextMidnight).getSeconds());
    }

    private long toLong(Object val) {
        if (val instanceof Number n) {
            return n.longValue();
        }
        return Long.parseLong(String.valueOf(val));
    }
}
