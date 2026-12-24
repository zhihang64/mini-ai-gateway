package com.zhihang.aigateway.proxy;

import lombok.Builder;
import lombok.Value;

/**
 * 单次模型转发的观测指标快照（M5 将直接序列化发往 Kafka gateway.traces 主题）。
 */
@Value
@Builder
public class ProxyMetrics {

    String traceId;
    Long apiKeyId;
    Long channelId;
    String channelName;
    String modelName;
    boolean stream;
    Integer ttftMs;
    int totalLatencyMs;
    int promptTokens;
    int completionTokens;
    int httpStatus;
    boolean fallbackUsed;
    String errorMsg;
}
