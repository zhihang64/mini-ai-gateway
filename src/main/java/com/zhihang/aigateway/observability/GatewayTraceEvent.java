package com.zhihang.aigateway.observability;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 写入 Kafka gateway.traces 主题的全链路观测与计费事件。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class GatewayTraceEvent {

    private String traceId;
    private Long apiKeyId;
    private String requestType;
    private Long channelId;
    private String modelName;
    private Integer ttftMs;
    private int totalLatencyMs;
    private int promptTokens;
    private int completionTokens;
    private int httpStatus;
    private boolean fallbackUsed;
    private String errorMsg;
    private long createdAtEpochMs;
}
