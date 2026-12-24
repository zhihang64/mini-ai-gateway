package com.zhihang.aigateway.controller;

import com.zhihang.aigateway.common.ApiResponse;
import com.zhihang.aigateway.entity.ModelChannelEntity;
import com.zhihang.aigateway.mapper.ModelChannelMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 上游模型通道热启停管理接口（无需重启网关即可上下线通道）。
 */
@RestController
@RequestMapping("/api/admin/channels")
@RequiredArgsConstructor
public class AdminChannelController {

    private final ModelChannelMapper channelMapper;

    @GetMapping
    public ApiResponse<List<ModelChannelEntity>> list() {
        List<ModelChannelEntity> rows = channelMapper.selectList(null);
        rows.forEach(c -> c.setApiKeyEncrypted("***"));
        return ApiResponse.ok(rows);
    }

    @PutMapping("/{id}/status")
    public ApiResponse<Map<String, Object>> updateStatus(@PathVariable Long id,
                                                         @RequestParam String status) {
        if (!"ENABLED".equalsIgnoreCase(status) && !"DISABLED".equalsIgnoreCase(status)) {
            throw new IllegalArgumentException("status must be ENABLED or DISABLED");
        }
        ModelChannelEntity existing = channelMapper.selectById(id);
        if (existing == null) {
            throw new IllegalArgumentException("model channel not found: " + id);
        }
        existing.setStatus(status.toUpperCase());
        channelMapper.updateById(existing);
        return ApiResponse.ok(Map.of("id", id, "channelName", existing.getChannelName(), "status", existing.getStatus()));
    }
}
