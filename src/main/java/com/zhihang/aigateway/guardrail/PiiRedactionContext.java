package com.zhihang.aigateway.guardrail;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 单次请求生命周期内的 PII 可逆脱敏上下文：
 * - 同一明文敏感值在同一请求内稳定映射到同一个占位符（如 <PHONE_1>），保证大模型上下文指代一致
 * - 仅存活于当前请求内存栈，绝不落库或写入 Redis 缓存，防止二次泄露
 */
public class PiiRedactionContext {

    private final Map<String, String> placeholderToOriginal = new LinkedHashMap<>();
    private final Map<String, String> originalToPlaceholder = new LinkedHashMap<>();
    private final Map<String, Integer> typeCounters = new LinkedHashMap<>();
    private final Set<String> matchedTypes = new LinkedHashSet<>();

    public static PiiRedactionContext empty() {
        return new PiiRedactionContext();
    }

    public String register(String type, String original) {
        String existing = originalToPlaceholder.get(original);
        if (existing != null) {
            return existing;
        }
        int seq = typeCounters.merge(type, 1, Integer::sum);
        String placeholder = "<" + type + "_" + seq + ">";
        originalToPlaceholder.put(original, placeholder);
        placeholderToOriginal.put(placeholder, original);
        matchedTypes.add(type);
        return placeholder;
    }

    public boolean hasRedactions() {
        return !placeholderToOriginal.isEmpty();
    }

    public Map<String, String> getPlaceholderToOriginal() {
        return Collections.unmodifiableMap(placeholderToOriginal);
    }

    public Set<String> getMatchedTypes() {
        return Collections.unmodifiableSet(matchedTypes);
    }

    public int maxPlaceholderLength() {
        int max = 0;
        for (String key : placeholderToOriginal.keySet()) {
            if (key.length() > max) {
                max = key.length();
            }
        }
        return max;
    }

    /**
     * 同步响应全文还原（安全处理 JSON 字符串转义）。
     */
    public String unmaskAll(String text, boolean escapeForJsonString) {
        if (text == null || text.isEmpty() || placeholderToOriginal.isEmpty()) {
            return text;
        }
        String result = text;
        for (Map.Entry<String, String> entry : placeholderToOriginal.entrySet()) {
            String replacement = escapeForJsonString ? escapeJson(entry.getValue()) : entry.getValue();
            result = result.replace(entry.getKey(), replacement);
        }
        return result;
    }

    private static String escapeJson(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
