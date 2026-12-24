package com.zhihang.aigateway.observability;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;

/**
 * Kafka 批量消费者：将 gateway.traces 中的观测事件批量落盘至 MySQL gateway_traces。
 * - 先 batchUpdate 落库成功，再手动 ack.acknowledge() 提交 Offset（不丢日志）
 * - 使用 INSERT IGNORE + 业务侧 trace_id 幂等保护（重放不重复计费）
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TraceBatchConsumer {

    static final String INSERT_SQL = """
            INSERT IGNORE INTO gateway_traces (
                trace_id, api_key_id, request_type, channel_id, model_name,
                ttft_ms, total_latency_ms, prompt_tokens, completion_tokens,
                http_status, fallback_used, error_msg, created_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    @KafkaListener(
            topics = "${gateway.kafka.trace-topic:gateway.traces}",
            groupId = "${spring.kafka.consumer.group-id:ai-gateway-trace-writer}",
            containerFactory = "traceBatchKafkaListenerContainerFactory",
            autoStartup = "${gateway.observability.consumer-enabled:true}"
    )
    public void onBatch(List<String> payloads, Acknowledgment acknowledgment) {
        if (payloads == null || payloads.isEmpty()) {
            acknowledgment.acknowledge();
            return;
        }

        List<Object[]> batchArgs = new ArrayList<>(payloads.size());
        for (String payload : payloads) {
            try {
                GatewayTraceEvent e = objectMapper.readValue(payload, GatewayTraceEvent.class);
                batchArgs.add(new Object[]{
                        e.getTraceId(),
                        e.getApiKeyId() != null ? e.getApiKeyId() : 0L,
                        e.getRequestType() != null ? e.getRequestType() : "CHAT",
                        e.getChannelId(),
                        e.getModelName(),
                        e.getTtftMs(),
                        e.getTotalLatencyMs(),
                        e.getPromptTokens(),
                        e.getCompletionTokens(),
                        e.getHttpStatus(),
                        e.isFallbackUsed() ? 1 : 0,
                        TraceEventPublisher.truncate(e.getErrorMsg(), 500),
                        new Timestamp(e.getCreatedAtEpochMs() > 0 ? e.getCreatedAtEpochMs() : System.currentTimeMillis())
                });
            } catch (Exception parseEx) {
                log.warn("Skipping malformed Kafka trace payload: {}", parseEx.getMessage());
            }
        }

        if (!batchArgs.isEmpty()) {
            jdbcTemplate.batchUpdate(INSERT_SQL, batchArgs);
            log.debug("Batch persisted {} gateway trace events to MySQL", batchArgs.size());
        }

        // 严格保证落库成功后再提交 Offset
        acknowledgment.acknowledge();
    }
}
