package com.zhihang.aigateway.ratelimit;

import lombok.Builder;
import lombok.Value;

@Value
@Builder
public class RateLimitResult {

    boolean allowed;
    String reason;
    long limit;
    long remaining;
    long retryAfterSeconds;

    public static RateLimitResult ok(long limit, long remaining) {
        return RateLimitResult.builder()
                .allowed(true)
                .limit(limit)
                .remaining(Math.max(0, remaining))
                .retryAfterSeconds(0)
                .build();
    }

    public static RateLimitResult rejected(String reason, long limit, long retryAfterSeconds) {
        return RateLimitResult.builder()
                .allowed(false)
                .reason(reason)
                .limit(limit)
                .remaining(0)
                .retryAfterSeconds(Math.max(1, retryAfterSeconds))
                .build();
    }
}
