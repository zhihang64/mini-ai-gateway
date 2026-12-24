package com.zhihang.aigateway.mock;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Mock 上游的可调参数：首字节延迟、chunk 间隔、强制状态码、随机错误率。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class MockChannelProfile {

    @Min(0)
    @Max(60000)
    private int firstTokenDelayMs = 40;

    @Min(0)
    @Max(10000)
    private int chunkIntervalMs = 15;

    @Min(100)
    @Max(599)
    private int forcedStatus = 200;

    @DecimalMin("0.0")
    @DecimalMax("1.0")
    private double errorRate = 0.0;

    public MockChannelProfile copy() {
        return new MockChannelProfile(firstTokenDelayMs, chunkIntervalMs, forcedStatus, errorRate);
    }
}
