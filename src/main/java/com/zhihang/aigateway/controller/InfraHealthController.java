package com.zhihang.aigateway.controller;

import com.zhihang.aigateway.common.ApiResponse;
import com.zhihang.aigateway.mapper.ApiKeyMapper;
import com.zhihang.aigateway.mapper.ModelChannelMapper;
import lombok.RequiredArgsConstructor;
import org.apache.kafka.clients.admin.AdminClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * M0 基础设施探针：一次请求同时验证 MySQL / Redis / Kafka 三个依赖是否可用。
 */
@RestController
@RequestMapping("/api/health")
@RequiredArgsConstructor
public class InfraHealthController {

    private final ApiKeyMapper apiKeyMapper;
    private final ModelChannelMapper modelChannelMapper;
    private final StringRedisTemplate redisTemplate;
    private final KafkaAdmin kafkaAdmin;

    @GetMapping("/infra")
    public ApiResponse<Map<String, Object>> infra() {
        Map<String, Object> result = new LinkedHashMap<>();
        boolean allUp = true;

        try {
            result.put("apiKeys", apiKeyMapper.selectCount(null));
            result.put("modelChannels", modelChannelMapper.selectCount(null));
            result.put("mysql", "UP");
        } catch (Exception e) {
            result.put("mysql", "DOWN: " + e.getMessage());
            allUp = false;
        }

        try {
            String pong = redisTemplate.execute(conn -> conn.ping(), true);
            result.put("redisPing", pong);
        } catch (Exception e) {
            result.put("redisPing", "DOWN: " + e.getMessage());
            allUp = false;
        }

        try (AdminClient admin = AdminClient.create(kafkaAdmin.getConfigurationProperties())) {
            String clusterId = admin.describeCluster().clusterId().get(5, TimeUnit.SECONDS);
            result.put("kafkaClusterId", clusterId);
        } catch (Exception e) {
            result.put("kafkaClusterId", "DOWN: " + e.getMessage());
            allUp = false;
        }

        result.put("status", allUp ? "UP" : "DEGRADED");
        return ApiResponse.ok(result);
    }
}
