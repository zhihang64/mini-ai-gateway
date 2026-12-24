package com.zhihang.aigateway.billing;

import com.zhihang.aigateway.proxy.ChatCompletionRequest;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 轻量级中英文混合 Token 估算器（防白嫖计费兜底）：
 *
 * 生产痛点：部分 OpenAI 兼容上游在 SSE 流式模式下不返回 usage 字段，或客户端在收到一半回答后
 * 主动断开 TCP 连接导致流未到达末包。若仅依赖上游 usage，网关会将消耗记为 0 token，存在配额被绕过风险。
 *
 * 估算标定（对齐主流 DeepSeek / GPT-4o BPE 分词统计）：
 * - 中日韩表意文字（CJK）：约 1.5 字 ≈ 1 token
 * - 英文/数字/标点：约 4 字符 ≈ 1 token
 * - 每条消息附加 4 token 的角色与分隔符固定开销
 */
@Component
public class TokenEstimator {

    public int estimatePromptTokens(ChatCompletionRequest request) {
        if (request == null || request.getMessages() == null) {
            return 0;
        }
        int total = 3; // 对话前缀引导开销
        for (Map<String, Object> msg : request.getMessages()) {
            total += 4;
            Object content = msg.get("content");
            if (content instanceof String text) {
                total += estimateTextTokens(text);
            }
        }
        return total;
    }

    public int estimateTextTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int cjkChars = 0;
        int otherChars = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (isCjk(ch)) {
                cjkChars++;
            } else {
                otherChars++;
            }
        }
        int cjkTokens = (int) Math.ceil(cjkChars / 1.5);
        int otherTokens = (int) Math.ceil(otherChars / 4.0);
        return Math.max(1, cjkTokens + otherTokens);
    }

    private static boolean isCjk(char ch) {
        Character.UnicodeBlock block = Character.UnicodeBlock.of(ch);
        return block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS
                || block == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS
                || block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A
                || block == Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION
                || block == Character.UnicodeBlock.HALFWIDTH_AND_FULLWIDTH_FORMS;
    }
}
