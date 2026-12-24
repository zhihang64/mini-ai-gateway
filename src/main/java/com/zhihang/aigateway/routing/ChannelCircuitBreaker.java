package com.zhihang.aigateway.routing;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 单通道线程安全熔断器：基于定长环形数组（Ring Buffer）统计滑动窗口失败率。
 *
 * <p>为什么用环形数组而不是保存全量历史？
 * 空间复杂度 O(windowSize) 恒定，单次记录 O(1) 无 GC 抖动，且通过 synchronized 保证
 * 状态跃迁（OPEN -> HALF_OPEN -> CLOSED）与探测名额扣减的严格原子性。
 */
public class ChannelCircuitBreaker {

    private final Long channelId;
    private final String channelName;
    private final int windowSize;
    private final int minimumCalls;
    private final double failureRateThreshold;
    private final long openStateDurationMs;
    private final int halfOpenMaxPermits;
    private final Clock clock;

    private final boolean[] ringBuffer;
    private int cursor = 0;
    private int recordedCount = 0;
    private int failureCount = 0;

    private CircuitState state = CircuitState.CLOSED;
    private long openedAtMs = 0L;
    private int halfOpenInFlight = 0;
    private int halfOpenSuccesses = 0;

    public ChannelCircuitBreaker(Long channelId, String channelName,
                                 CircuitBreakerProperties props, Clock clock) {
        this.channelId = channelId;
        this.channelName = channelName;
        this.windowSize = Math.max(1, props.getWindowSize());
        this.minimumCalls = Math.max(1, Math.min(props.getMinimumCalls(), this.windowSize));
        this.failureRateThreshold = props.getFailureRateThreshold();
        this.openStateDurationMs = props.getOpenStateDurationMs();
        this.halfOpenMaxPermits = Math.max(1, props.getHalfOpenMaxPermits());
        this.clock = clock;
        this.ringBuffer = new boolean[this.windowSize];
    }

    /**
     * 判断当前请求是否允许访问该通道。
     */
    public synchronized boolean allowRequest() {
        if (state == CircuitState.CLOSED) {
            return true;
        }
        if (state == CircuitState.OPEN) {
            long elapsed = clock.millis() - openedAtMs;
            if (elapsed >= openStateDurationMs) {
                state = CircuitState.HALF_OPEN;
                halfOpenInFlight = 1;
                halfOpenSuccesses = 0;
                return true;
            }
            return false;
        }
        // HALF_OPEN：只允许最多 halfOpenMaxPermits 个探测请求
        if (halfOpenInFlight + halfOpenSuccesses < halfOpenMaxPermits) {
            halfOpenInFlight++;
            return true;
        }
        return false;
    }

    public synchronized void recordSuccess() {
        if (state == CircuitState.HALF_OPEN) {
            halfOpenInFlight = Math.max(0, halfOpenInFlight - 1);
            halfOpenSuccesses++;
            if (halfOpenSuccesses >= halfOpenMaxPermits) {
                resetToClosed();
            }
            return;
        }
        if (state == CircuitState.CLOSED) {
            recordOutcome(false);
        }
    }

    public synchronized void recordFailure() {
        if (state == CircuitState.HALF_OPEN) {
            halfOpenInFlight = Math.max(0, halfOpenInFlight - 1);
            tripToOpen();
            return;
        }
        if (state == CircuitState.CLOSED) {
            recordOutcome(true);
            if (recordedCount >= minimumCalls) {
                double rate = (double) failureCount / recordedCount;
                if (rate >= failureRateThreshold) {
                    tripToOpen();
                }
            }
        }
    }

    public synchronized CircuitState getState() {
        if (state == CircuitState.OPEN && (clock.millis() - openedAtMs) >= openStateDurationMs) {
            return CircuitState.HALF_OPEN;
        }
        return state;
    }

    public synchronized Map<String, Object> snapshot() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("channelId", channelId);
        map.put("channelName", channelName);
        map.put("state", getState().name());
        map.put("recordedCount", recordedCount);
        map.put("failureCount", failureCount);
        map.put("failureRate", recordedCount == 0 ? 0.0 : (double) failureCount / recordedCount);
        return map;
    }

    private void recordOutcome(boolean failed) {
        if (recordedCount < windowSize) {
            recordedCount++;
        } else if (ringBuffer[cursor]) {
            failureCount--;
        }
        ringBuffer[cursor] = failed;
        if (failed) {
            failureCount++;
        }
        cursor = (cursor + 1) % windowSize;
    }

    private void tripToOpen() {
        state = CircuitState.OPEN;
        openedAtMs = clock.millis();
        halfOpenInFlight = 0;
        halfOpenSuccesses = 0;
    }

    private void resetToClosed() {
        state = CircuitState.CLOSED;
        cursor = 0;
        recordedCount = 0;
        failureCount = 0;
        halfOpenInFlight = 0;
        halfOpenSuccesses = 0;
        for (int i = 0; i < ringBuffer.length; i++) {
            ringBuffer[i] = false;
        }
    }
}
