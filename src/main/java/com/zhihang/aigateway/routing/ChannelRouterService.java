package com.zhihang.aigateway.routing;

import com.zhihang.aigateway.entity.ModelChannelEntity;
import com.zhihang.aigateway.proxy.ChannelLookupService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 多模型路由器：
 * 1. 按 priority 从小到大分层（priority=1 优先于 priority=2）
 * 2. 同一 priority 层内按 weight 加权排序，实现多上游负载均衡
 * 3. 自动跳过当前处于 OPEN 态的熔断通道；若所有通道均已熔断，返回空列表触发 503 快速失败
 */
@Service
@RequiredArgsConstructor
public class ChannelRouterService {

    private final ChannelLookupService channelLookupService;
    private final CircuitBreakerRegistry circuitBreakerRegistry;

    public List<ModelChannelEntity> resolveCandidates(String modelName) {
        List<ModelChannelEntity> enabled = channelLookupService.findEnabledChannels(modelName);
        if (enabled.isEmpty()) {
            return List.of();
        }

        // 按 priority 分桶（enabled 已按 priority ASC 排序，LinkedHashMap 保持桶顺序）
        Map<Integer, List<ModelChannelEntity>> byPriority = new LinkedHashMap<>();
        for (ModelChannelEntity channel : enabled) {
            ChannelCircuitBreaker breaker = circuitBreakerRegistry.getOrCreate(channel);
            if (!breaker.allowRequest()) {
                continue;
            }
            int priority = channel.getPriority() != null ? channel.getPriority() : Integer.MAX_VALUE;
            byPriority.computeIfAbsent(priority, k -> new ArrayList<>()).add(channel);
        }

        List<ModelChannelEntity> ordered = new ArrayList<>();
        for (List<ModelChannelEntity> tier : byPriority.values()) {
            ordered.addAll(weightedOrder(tier));
        }
        return ordered;
    }

    public void recordSuccess(ModelChannelEntity channel) {
        circuitBreakerRegistry.getOrCreate(channel).recordSuccess();
    }

    public void recordFailure(ModelChannelEntity channel) {
        circuitBreakerRegistry.getOrCreate(channel).recordFailure();
    }

    private List<ModelChannelEntity> weightedOrder(List<ModelChannelEntity> tier) {
        if (tier.size() <= 1) {
            return tier;
        }
        List<ModelChannelEntity> pool = new ArrayList<>(tier);
        List<ModelChannelEntity> result = new ArrayList<>(tier.size());
        while (!pool.isEmpty()) {
            int totalWeight = 0;
            for (ModelChannelEntity c : pool) {
                totalWeight += Math.max(1, c.getWeight() != null ? c.getWeight() : 1);
            }
            int pick = ThreadLocalRandom.current().nextInt(totalWeight);
            int acc = 0;
            int selectedIdx = 0;
            for (int i = 0; i < pool.size(); i++) {
                acc += Math.max(1, pool.get(i).getWeight() != null ? pool.get(i).getWeight() : 1);
                if (pick < acc) {
                    selectedIdx = i;
                    break;
                }
            }
            result.add(pool.remove(selectedIdx));
        }
        return result;
    }
}
