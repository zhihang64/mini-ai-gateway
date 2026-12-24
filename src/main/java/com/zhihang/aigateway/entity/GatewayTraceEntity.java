package com.zhihang.aigateway.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("gateway_traces")
public class GatewayTraceEntity {

    @TableId(type = IdType.AUTO)
    private Long id;
    private String traceId;
    private Long apiKeyId;
    private String requestType;
    private Long channelId;
    private String modelName;
    private Integer ttftMs;
    private Integer totalLatencyMs;
    private Integer promptTokens;
    private Integer completionTokens;
    private Integer httpStatus;
    private Boolean fallbackUsed;
    private String errorMsg;
    private LocalDateTime createdAt;
}
