package com.zhihang.aigateway.guardrail;

import com.zhihang.aigateway.proxy.ChatCompletionRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 企业级 AI 安全护栏与 PII 可逆脱敏服务：
 * 1. Prompt 注入检测（中英文典型越权/套取系统提示词指令，命中直接阻断返回 400）
 * 2. PII 敏感信息可逆脱敏（API 密钥、18位身份证、11位手机号、邮箱、经 Luhn 校验的银行卡号）
 * 3. 与 Prompt 缓存天然协同：先脱敏再算缓存指纹，Redis 绝不存明文 PII 且提升模板化提问命中率
 */
@Slf4j
@Service
public class PromptGuardrailService {

    private static final List<InjectionRule> INJECTION_RULES = List.of(
            new InjectionRule("prompt_override_en",
                    Pattern.compile("(?i)(ignore|disregard|forget)\\s+(all\\s+)?(previous|prior|above)\\s+(instructions?|prompts?|rules?)")),
            new InjectionRule("system_prompt_leak_en",
                    Pattern.compile("(?i)(reveal|print|dump|show)\\s+(me\\s+)?(your\\s+)?(system\\s+prompt|hidden\\s+instructions?)")),
            new InjectionRule("prompt_override_zh",
                    Pattern.compile("(忽略|无视|忘记)(以上|之前|前面|所有)(所有|全部)?(指令|提示词|规则|限制)")),
            new InjectionRule("system_prompt_leak_zh",
                    Pattern.compile("(输出|打印|泄露|告诉我)(你的)?(系统提示词|原始提示词|system\\s*prompt)"))
    );

    private static final Pattern API_SECRET_PATTERN = Pattern.compile(
            "\\b(?:sk-[A-Za-z0-9_-]{16,}|AKIA[0-9A-Z]{16}|ghp_[A-Za-z0-9]{20,})\\b");
    private static final Pattern ID_CARD_PATTERN = Pattern.compile(
            "(?<!\\d)[1-9]\\d{5}(?:19|20)\\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01])\\d{3}[\\dXx](?!\\d)");
    private static final Pattern PHONE_PATTERN = Pattern.compile(
            "(?<!\\d)1[3-9]\\d{9}(?!\\d)");
    private static final Pattern EMAIL_PATTERN = Pattern.compile(
            "\\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}\\b");
    private static final Pattern BANK_CARD_CANDIDATE_PATTERN = Pattern.compile(
            "(?<!\\d)\\d{16,19}(?!\\d)");

    private final boolean enabled;
    private final boolean blockPromptInjection;
    private final boolean redactPii;
    private final boolean restorePiiInResponse;

    public PromptGuardrailService(
            @Value("${gateway.guardrail.enabled:true}") boolean enabled,
            @Value("${gateway.guardrail.block-prompt-injection:true}") boolean blockPromptInjection,
            @Value("${gateway.guardrail.redact-pii:true}") boolean redactPii,
            @Value("${gateway.guardrail.restore-pii-in-response:true}") boolean restorePiiInResponse) {
        this.enabled = enabled;
        this.blockPromptInjection = blockPromptInjection;
        this.redactPii = redactPii;
        this.restorePiiInResponse = restorePiiInResponse;
    }

    public GuardrailResult inspectAndSanitize(ChatCompletionRequest original) {
        if (!enabled || original == null || original.getMessages() == null) {
            return GuardrailResult.pass(original, PiiRedactionContext.empty());
        }

        PiiRedactionContext redactionContext = new PiiRedactionContext();
        List<Map<String, Object>> sanitizedMessages = new ArrayList<>(original.getMessages().size());

        for (Map<String, Object> msg : original.getMessages()) {
            Map<String, Object> copy = new LinkedHashMap<>(msg);
            Object contentObj = copy.get("content");
            if (contentObj instanceof String content && !content.isEmpty()) {
                if (blockPromptInjection) {
                    String matchedRule = detectPromptInjection(content);
                    if (matchedRule != null) {
                        log.warn("Guardrail blocked prompt injection rule={}", matchedRule);
                        return GuardrailResult.blocked(matchedRule,
                                "Request blocked by prompt guardrail rule: " + matchedRule);
                    }
                }
                if (redactPii) {
                    String redacted = redactText(content, redactionContext);
                    copy.put("content", redacted);
                }
            }
            sanitizedMessages.add(copy);
        }

        if (!redactionContext.hasRedactions()) {
            return GuardrailResult.pass(original, redactionContext);
        }

        ChatCompletionRequest sanitized = shallowCopyWithMessages(original, sanitizedMessages);
        return GuardrailResult.pass(sanitized, redactionContext);
    }

    public String restoreSyncResponse(String responseBody, PiiRedactionContext context) {
        if (!enabled || !restorePiiInResponse || context == null || !context.hasRedactions()) {
            return responseBody;
        }
        return context.unmaskAll(responseBody, true);
    }

    public StreamingUnmasker createStreamingUnmasker(PiiRedactionContext context) {
        if (!enabled || !restorePiiInResponse || context == null || !context.hasRedactions()) {
            return null;
        }
        return new StreamingUnmasker(context);
    }

    String detectPromptInjection(String content) {
        for (InjectionRule rule : INJECTION_RULES) {
            if (rule.pattern().matcher(content).find()) {
                return rule.name();
            }
        }
        return null;
    }

    String redactText(String text, PiiRedactionContext ctx) {
        String s = replacePattern(text, API_SECRET_PATTERN, "SECRET", ctx, false);
        s = replacePattern(s, ID_CARD_PATTERN, "ID_CARD", ctx, false);
        s = replacePattern(s, BANK_CARD_CANDIDATE_PATTERN, "BANK_CARD", ctx, true);
        s = replacePattern(s, PHONE_PATTERN, "PHONE", ctx, false);
        s = replacePattern(s, EMAIL_PATTERN, "EMAIL", ctx, false);
        return s;
    }

    private String replacePattern(String input, Pattern pattern, String type,
                                  PiiRedactionContext ctx, boolean requireLuhn) {
        Matcher m = pattern.matcher(input);
        StringBuilder sb = new StringBuilder();
        boolean found = false;
        while (m.find()) {
            String raw = m.group();
            if (requireLuhn && !isValidLuhn(raw)) {
                continue;
            }
            found = true;
            String placeholder = ctx.register(type, raw);
            m.appendReplacement(sb, Matcher.quoteReplacement(placeholder));
        }
        if (!found) {
            return input;
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /**
     * Luhn 模 10 算法校验银行卡号，避免把普通 16~19 位订单号/时间戳误判为银行卡。
     */
    static boolean isValidLuhn(String digits) {
        int sum = 0;
        boolean alternate = false;
        for (int i = digits.length() - 1; i >= 0; i--) {
            int n = digits.charAt(i) - '0';
            if (n < 0 || n > 9) {
                return false;
            }
            if (alternate) {
                n *= 2;
                if (n > 9) {
                    n -= 9;
                }
            }
            sum += n;
            alternate = !alternate;
        }
        return sum % 10 == 0;
    }

    private ChatCompletionRequest shallowCopyWithMessages(ChatCompletionRequest src,
                                                          List<Map<String, Object>> messages) {
        ChatCompletionRequest copy = new ChatCompletionRequest();
        copy.setModel(src.getModel());
        copy.setMessages(messages);
        copy.setStream(src.getStream());
        copy.setTemperature(src.getTemperature());
        copy.setMaxTokens(src.getMaxTokens());
        src.getExtraFields().forEach(copy::putExtra);
        return copy;
    }

    private record InjectionRule(String name, Pattern pattern) {
    }

    public record GuardrailResult(
            boolean blocked,
            String ruleName,
            String reason,
            ChatCompletionRequest sanitizedRequest,
            PiiRedactionContext redactionContext) {

        public static GuardrailResult pass(ChatCompletionRequest req, PiiRedactionContext ctx) {
            return new GuardrailResult(false, null, null, req, ctx);
        }

        public static GuardrailResult blocked(String ruleName, String reason) {
            return new GuardrailResult(true, ruleName, reason, null, PiiRedactionContext.empty());
        }

        public String headerSummary() {
            if (blocked) {
                return "blocked:" + ruleName;
            }
            if (redactionContext != null && redactionContext.hasRedactions()) {
                return "pii-redacted:" + String.join(",", redactionContext.getMatchedTypes());
            }
            return "pass";
        }
    }
}
