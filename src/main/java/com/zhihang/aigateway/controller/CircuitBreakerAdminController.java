package com.zhihang.aigateway.controller;

import com.zhihang.aigateway.common.ApiResponse;
import com.zhihang.aigateway.routing.CircuitBreakerRegistry;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 熔断器状态观测接口：便于本地调试与面试现场展示各通道 CLOSED / OPEN / HALF_OPEN 状态。
 */
@RestController
@RequestMapping("/api/admin")
@RequiredArgsConstructor
public class CircuitBreakerAdminController {

    private final CircuitBreakerRegistry circuitBreakerRegistry;

    @GetMapping("/circuit-breakers")
    public ApiResponse<List<Map<String, Object>>> list() {
        return ApiResponse.ok(circuitBreakerRegistry.snapshots());
    }
}
