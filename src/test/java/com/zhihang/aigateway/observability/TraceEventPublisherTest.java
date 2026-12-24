package com.zhihang.aigateway.observability;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhihang.aigateway.entity.GatewayTraceEntity;
import com.zhihang.aigateway.mapper.GatewayTraceMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.core.KafkaTemplate;

import java.util.concurrent.CompletableFuture;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TraceEventPublisherTest {

    @Mock
    private KafkaTemplate<String, String> kafkaTemplate;

    @Mock
    private GatewayTraceMapper traceMapper;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void publishesAsynchronouslyToKafkaPartitionedByApiKeyId() {
        when(kafkaTemplate.send(eq("gateway.traces"), eq("7"), anyString()))
                .thenReturn(CompletableFuture.completedFuture(null));

        TraceEventPublisher publisher = new TraceEventPublisher(
                kafkaTemplate, traceMapper, objectMapper, "gateway.traces", false);

        publisher.publish(GatewayTraceEvent.builder()
                .traceId("trace-1")
                .apiKeyId(7L)
                .requestType("CHAT")
                .modelName("deepseek-chat")
                .totalLatencyMs(120)
                .httpStatus(200)
                .build());

        verify(kafkaTemplate).send(eq("gateway.traces"), eq("7"), anyString());
        verify(traceMapper, never()).insert(any(GatewayTraceEntity.class));
    }

    @Test
    void syncWriteModePersistsDirectlyToMySqlForBenchmarkComparison() {
        TraceEventPublisher publisher = new TraceEventPublisher(
                kafkaTemplate, traceMapper, objectMapper, "gateway.traces", true);

        publisher.publish(GatewayTraceEvent.builder()
                .traceId("trace-sync")
                .apiKeyId(1L)
                .requestType("CHAT")
                .totalLatencyMs(50)
                .httpStatus(200)
                .build());

        verify(traceMapper).insert(any(GatewayTraceEntity.class));
        verify(kafkaTemplate, never()).send(anyString(), anyString(), anyString());
    }
}
