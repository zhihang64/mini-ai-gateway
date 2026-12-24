package com.zhihang.aigateway.routing;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class ChannelCircuitBreakerTest {

    private static class MutableClock extends Clock {
        private final AtomicLong millis = new AtomicLong(1_000_000L);

        void advanceMs(long delta) {
            millis.addAndGet(delta);
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis.get());
        }
    }

    private CircuitBreakerProperties defaultProps() {
        CircuitBreakerProperties p = new CircuitBreakerProperties();
        p.setWindowSize(4);
        p.setMinimumCalls(4);
        p.setFailureRateThreshold(0.5);
        p.setOpenStateDurationMs(10_000L);
        p.setHalfOpenMaxPermits(2);
        return p;
    }

    @Test
    void fullLifecycleClosedToOpenToHalfOpenToClosed() {
        MutableClock clock = new MutableClock();
        ChannelCircuitBreaker cb = new ChannelCircuitBreaker(1L, "mock-primary", defaultProps(), clock);

        // 2 successes + 2 failures -> 50% >= 0.5 -> OPEN
        cb.recordSuccess();
        cb.recordSuccess();
        cb.recordFailure();
        assertThat(cb.getState()).isEqualTo(CircuitState.CLOSED);
        cb.recordFailure();
        assertThat(cb.getState()).isEqualTo(CircuitState.OPEN);
        assertThat(cb.allowRequest()).isFalse();

        // Advance past cooldown -> HALF_OPEN allows exactly 2 permits
        clock.advanceMs(10_000L);
        assertThat(cb.getState()).isEqualTo(CircuitState.HALF_OPEN);
        assertThat(cb.allowRequest()).isTrue();
        assertThat(cb.allowRequest()).isTrue();
        assertThat(cb.allowRequest()).isFalse();

        // Both probes succeed -> resets to CLOSED
        cb.recordSuccess();
        assertThat(cb.getState()).isEqualTo(CircuitState.HALF_OPEN);
        cb.recordSuccess();
        assertThat(cb.getState()).isEqualTo(CircuitState.CLOSED);
        assertThat(cb.allowRequest()).isTrue();
    }

    @Test
    void halfOpenFailureImmediatelyReopensCircuit() {
        MutableClock clock = new MutableClock();
        ChannelCircuitBreaker cb = new ChannelCircuitBreaker(1L, "mock-primary", defaultProps(), clock);

        for (int i = 0; i < 4; i++) {
            cb.recordFailure();
        }
        assertThat(cb.getState()).isEqualTo(CircuitState.OPEN);

        clock.advanceMs(10_000L);
        assertThat(cb.allowRequest()).isTrue();
        cb.recordFailure();
        assertThat(cb.getState()).isEqualTo(CircuitState.OPEN);
        assertThat(cb.allowRequest()).isFalse();
    }

    @Test
    void ringBufferEvictsOldFailuresAsNewSuccessesArrive() {
        MutableClock clock = new MutableClock();
        ChannelCircuitBreaker cb = new ChannelCircuitBreaker(1L, "mock-primary", defaultProps(), clock);

        // 1 failure + 3 successes -> 25% failure rate -> stays CLOSED
        cb.recordFailure();
        cb.recordSuccess();
        cb.recordSuccess();
        cb.recordSuccess();
        assertThat(cb.getState()).isEqualTo(CircuitState.CLOSED);

        // Next success evicts the oldest failure -> 0% failure rate
        cb.recordSuccess();
        assertThat(cb.snapshot().get("failureCount")).isEqualTo(0);
    }
}
