package com.zhihang.aigateway.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("model_channels")
public class ModelChannelEntity {

    @TableId(type = IdType.AUTO)
    private Long id;
    private String channelName;
    private String provider;
    private String modelName;
    private String baseUrl;
    private String apiKeyEncrypted;
    private Integer priority;
    private Integer weight;
    private Integer timeoutMs;
    private String status;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
