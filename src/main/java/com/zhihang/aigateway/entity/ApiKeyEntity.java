package com.zhihang.aigateway.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("api_keys")
public class ApiKeyEntity {

    @TableId(type = IdType.AUTO)
    private Long id;
    private String tenantName;
    private String keyPrefix;
    private String keyHash;
    private Integer qpsLimit;
    private Long dailyTokenLimit;
    private String allowedModels;
    private String allowedMcpTools;
    private String status;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
