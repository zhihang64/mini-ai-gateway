package com.zhihang.aigateway.observability;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.support.Acknowledgment;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TraceBatchConsumerTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private Acknowledgment acknowledgment;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private TraceBatchConsumer consumer;

    @BeforeEach
    void setUp() {
        consumer = new TraceBatchConsumer(jdbcTemplate, objectMapper);
    }

    @Test
    void batchInsertsAndAcknowledgesOffsetOnlyAfterDbSuccess() throws Exception {
        String p1 = objectMapper.writeValueAsString(GatewayTraceEvent.builder()
                .traceId("t1").apiKeyId(1L).requestType("CHAT").totalLatencyMs(50).httpStatus(200).build());
        String p2 = objectMapper.writeValueAsString(GatewayTraceEvent.builder()
                .traceId("t2").apiKeyId(1L).requestType("MCP").totalLatencyMs(20).httpStatus(200).build());

        consumer.onBatch(List.of(p1, p2), acknowledgment);

        verify(jdbcTemplate).batchUpdate(eq(TraceBatchConsumer.INSERT_SQL), anyList());
        verify(acknowledgment).acknowledge();
    }

    @Test
    void doesNotAcknowledgeOffsetWhenMySqlBatchFails() throws Exception {
        String p1 = objectMapper.writeValueAsString(GatewayTraceEvent.builder()
                .traceId("t-fail").apiKeyId(1L).requestType("CHAT").totalLatencyMs(50).httpStatus(200).build());
        when(jdbcTemplate.batchUpdate(eq(TraceBatchConsumer.INSERT_SQL), anyList()))
                .thenThrow(new RuntimeException("mysql connection lost"));

        assertThatThrownBy(() -> consumer.onBatch(List.of(p1), acknowledgment))
                .isInstanceOf(RuntimeException.class);
        verify(acknowledgment, never()).acknowledge();
    }
}
