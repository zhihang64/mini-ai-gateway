package com.zhihang.aigateway.observability;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhihang.aigateway.entity.GatewayTraceEntity;
import com.zhihang.aigateway.mapper.GatewayTraceMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * 观测事件发布器：
 * - 默认异步投递 Kafka（主链路零阻塞写库；以 apiKeyId 作分区 Key 保证同租户有序）
 * - 支持通过 gateway.observability.sync-write-mode=true 切回同步直写 MySQL，专门用于压测 A/B 对比
 * - Kafka 异常时仅记告警日志，绝不反向拖垮网关主转发链路
 */
@Slf4j
@Service
public class TraceEventPublisher {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final KafkaTemplate<String, String> kafkaTemplate;
    private final GatewayTraceMapper traceMapper;
    private final ObjectMapper objectMapper;
    private final String traceTopic;
    private final boolean syncWriteMode;

    public TraceEventPublisher(KafkaTemplate<String, String> kafkaTemplate,
                               GatewayTraceMapper traceMapper,
                               ObjectMapper objectMapper,
                               @Value("${gateway.kafka.trace-topic:gateway.traces}") String traceTopic,
                               @Value("${gateway.observability.sync-write-mode:false}") boolean syncWriteMode) {
        this.kafkaTemplate = kafkaTemplate;
        this.traceMapper = traceMapper;
        this.objectMapper = objectMapper;
        this.traceTopic = traceTopic;
        this.syncWriteMode = syncWriteMode;
    }

    public void publish(GatewayTraceEvent event) {
        if (event == null || event.getTraceId() == null) {
            return;
        }
        if (event.getCreatedAtEpochMs() <= 0) {
            event.setCreatedAtEpochMs(System.currentTimeMillis());
        }

        if (syncWriteMode) {
            writeSyncToMySql(event);
            return;
        }

        try {
            String partitionKey = event.getApiKeyId() != null ? String.valueOf(event.getApiKeyId()) : event.getTraceId();
            String payload = objectMapper.writeValueAsString(event);
            kafkaTemplate.send(traceTopic, partitionKey, payload)
                    .whenComplete((result, ex) -> {
                        if (ex != null) {
                            log.warn("Async Kafka trace publish failed traceId={}: {}",
                                    event.getTraceId(), ex.getMessage());
                        }
                    });
        } catch (Exception e) {
            log.warn("Failed to enqueue trace event traceId={}: {}", event.getTraceId(), e.getMessage());
        }
    }

    private void writeSyncToMySql(GatewayTraceEvent e) {
        try {
            GatewayTraceEntity entity = new GatewayTraceEntity();
            entity.setTraceId(e.getTraceId());
            entity.setApiKeyId(e.getApiKeyId() != null ? e.getApiKeyId() : 0L);
            entity.setRequestType(e.getRequestType());
            entity.setChannelId(e.getChannelId());
            entity.setModelName(e.getModelName());
            entity.setTtftMs(e.getTtftMs());
            entity.setTotalLatencyMs(e.getTotalLatencyMs());
            entity.setPromptTokens(e.getPromptTokens());
            entity.setCompletionTokens(e.getCompletionTokens());
            entity.setHttpStatus(e.getHttpStatus());
            entity.setFallbackUsed(e.isFallbackUsed());
            entity.setErrorMsg(truncate(e.getErrorMsg(), 500));
            entity.setCreatedAt(LocalDateTime.ofInstant(Instant.ofEpochMilli(e.getCreatedAtEpochMs()), SHANGHAI));
            traceMapper.insert(entity);
        } catch (Exception ex) {
            log.warn("Sync MySQL trace write failed traceId={}: {}", e.getTraceId(), ex.getMessage());
        }
    }

    static String truncate(String s, int maxLen) {
        if (s == null || s.length() <= maxLen) {
            return s;
        }
        return s.substring(0, maxLen);
    }
}
