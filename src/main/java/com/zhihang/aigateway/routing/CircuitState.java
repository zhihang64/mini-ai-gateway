package com.zhihang.aigateway.routing;

/**
 * 熔断器三态状态机：
 * CLOSED（正常放行）-> 失败率达阈值 -> OPEN（快速失败跳过通道）
 * OPEN -> 冷却时间到期 -> HALF_OPEN（放行少量探测请求）
 * HALF_OPEN -> 探测全成功 -> CLOSED；任意探测失败 -> 重新 OPEN
 */
public enum CircuitState {
    CLOSED,
    OPEN,
    HALF_OPEN
}
