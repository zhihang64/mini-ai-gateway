package com.zhihang.aigateway.guardrail;

import java.util.Map;

/**
 * SSE 流式跨 Chunk 边界滑动缓冲还原器：
 *
 * 痛点：大模型流式输出 token 时，占位符 `<PHONE_1>` 可能被切成两个甚至三个 SSE chunk，
 * 例如 chunk1="联系<PHO"，chunk2="NE_1>即可"。直接逐片 replace 会导致还原失败并把占位符漏给终端用户。
 *
 * 算法（O(N) 且严格有界缓冲）：
 * 1. 将当前分片追加到 pending 缓冲区，优先替换所有已完整的占位符；
 * 2. 扫描尾部是否存在“可能是某个占位符前缀”的未闭合 `<...` 片段（长度严格 < maxPlaceholderLen）；
 * 3. 安全前缀立刻吐出（对正常文本 0 延迟），仅保留尾部极短疑似前缀等待下一分片；
 * 4. 流结束时调用 flush() 强制吐出剩余内容，保证普通文本中的 `<`（如 "a < b"）永不丢失。
 */
public class StreamingUnmasker {

    private final PiiRedactionContext context;
    private final int maxPlaceholderLen;
    private final StringBuilder pending = new StringBuilder();

    public StreamingUnmasker(PiiRedactionContext context) {
        this.context = context != null ? context : PiiRedactionContext.empty();
        this.maxPlaceholderLen = this.context.maxPlaceholderLength();
    }

    public String feed(String chunk) {
        if (chunk == null || chunk.isEmpty()) {
            return "";
        }
        if (!context.hasRedactions()) {
            return chunk;
        }
        pending.append(chunk);
        replaceCompletePlaceholders();

        int holdLen = computeSuffixHoldLength(pending);
        int emitLen = pending.length() - holdLen;
        if (emitLen <= 0) {
            return "";
        }
        String emit = pending.substring(0, emitLen);
        pending.delete(0, emitLen);
        return emit;
    }

    public String flush() {
        if (pending.isEmpty()) {
            return "";
        }
        replaceCompletePlaceholders();
        String remaining = pending.toString();
        pending.setLength(0);
        return remaining;
    }

    private void replaceCompletePlaceholders() {
        String current = pending.toString();
        boolean changed = false;
        for (Map.Entry<String, String> entry : context.getPlaceholderToOriginal().entrySet()) {
            if (current.contains(entry.getKey())) {
                current = current.replace(entry.getKey(), entry.getValue());
                changed = true;
            }
        }
        if (changed) {
            pending.setLength(0);
            pending.append(current);
        }
    }

    /**
     * 计算尾部需要暂存的最短长度：仅当尾部子串确实是某个已注册占位符的严格前缀时才暂存。
     */
    private int computeSuffixHoldLength(CharSequence buf) {
        int len = buf.length();
        int maxCheck = Math.min(len, maxPlaceholderLen - 1);
        for (int suffixLen = maxCheck; suffixLen >= 1; suffixLen--) {
            int start = len - suffixLen;
            if (buf.charAt(start) != '<') {
                continue;
            }
            String tail = buf.subSequence(start, len).toString();
            for (String placeholder : context.getPlaceholderToOriginal().keySet()) {
                if (placeholder.startsWith(tail)) {
                    return suffixLen;
                }
            }
        }
        return 0;
    }
}
