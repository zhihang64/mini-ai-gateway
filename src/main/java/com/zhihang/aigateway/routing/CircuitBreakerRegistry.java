package com.zhihang.aigateway.routing;

import com.zhihang.aigateway.entity.ModelChannelEntity;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Component
@RequiredArgsConstructor
public class CircuitBreakerRegistry {

    private final CircuitBreakerProperties properties;
    private final Map<Long, ChannelCircuitBreaker> breakers = new ConcurrentHashMap<>();

    public ChannelCircuitBreaker getOrCreate(ModelChannelEntity channel) {
        return breakers.computeIfAbsent(channel.getId(),
                id -> new ChannelCircuitBreaker(id, channel.getChannelName(), properties, Clock.systemUTC()));
    }

    public List<Map<String, Object>> snapshots() {
        return breakers.values().stream()
                .map(ChannelCircuitBreaker::snapshot)
                .toList();
    }
}
