package com.zhihang.aigateway.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("mcp_servers")
public class McpServerEntity {

    @TableId(type = IdType.AUTO)
    private Long id;
    private String serverName;
    private String toolName;
    private String endpointUrl;
    private String transportType;
    private Integer maxCallsPerSession;
    private Boolean enabled;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
