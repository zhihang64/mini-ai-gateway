package com.zhihang.aigateway.billing;

import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Map;

/**
 * 大模型实时费用核算引擎（区分 Input / Output 单价，单位：USD / 1M tokens）：
 * 生产中输出 token 单价通常是输入 token 的 2~4 倍，仅统计总 token 无法准确衡量租户成本。
 */
@Component
public class ModelCostCalculator {

    private static final BigDecimal ONE_MILLION = new BigDecimal("1000000");

    // 单价单位：USD per 1,000,000 tokens
    private static final Map<String, ModelPrice> PRICING_TABLE = Map.of(
            "deepseek-chat", new ModelPrice(new BigDecimal("0.27"), new BigDecimal("1.10")),
            "deepseek-reasoner", new ModelPrice(new BigDecimal("0.55"), new BigDecimal("2.19")),
            "gpt-4o-mini", new ModelPrice(new BigDecimal("0.15"), new BigDecimal("0.60")),
            "gpt-4o", new ModelPrice(new BigDecimal("2.50"), new BigDecimal("10.00")),
            "claude-3.5-sonnet", new ModelPrice(new BigDecimal("3.00"), new BigDecimal("15.00"))
    );

    private static final ModelPrice DEFAULT_PRICE =
            new ModelPrice(new BigDecimal("0.50"), new BigDecimal("1.50"));

    public BigDecimal calculateUsd(String modelName, long promptTokens, long completionTokens) {
        if (promptTokens <= 0 && completionTokens <= 0) {
            return BigDecimal.ZERO.setScale(6, RoundingMode.HALF_UP);
        }
        ModelPrice price = resolvePrice(modelName);
        BigDecimal inputCost = BigDecimal.valueOf(Math.max(0L, promptTokens))
                .multiply(price.inputPerMillionUsd())
                .divide(ONE_MILLION, 8, RoundingMode.HALF_UP);
        BigDecimal outputCost = BigDecimal.valueOf(Math.max(0L, completionTokens))
                .multiply(price.outputPerMillionUsd())
                .divide(ONE_MILLION, 8, RoundingMode.HALF_UP);
        return inputCost.add(outputCost).setScale(6, RoundingMode.HALF_UP);
    }

    private ModelPrice resolvePrice(String modelName) {
        if (modelName == null || modelName.isBlank()) {
            return DEFAULT_PRICE;
        }
        String normalized = modelName.trim().toLowerCase();
        ModelPrice exact = PRICING_TABLE.get(normalized);
        if (exact != null) {
            return exact;
        }
        for (Map.Entry<String, ModelPrice> entry : PRICING_TABLE.entrySet()) {
            if (normalized.startsWith(entry.getKey())) {
                return entry.getValue();
            }
        }
        return DEFAULT_PRICE;
    }

    public record ModelPrice(BigDecimal inputPerMillionUsd, BigDecimal outputPerMillionUsd) {
    }
}
