package com.zhihang.aigateway.guardrail;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class StreamingUnmaskerTest {

    @Test
    void restoresPlaceholdersSplitAcrossArbitrarySseChunkBoundaries() {
        PiiRedactionContext ctx = new PiiRedactionContext();
        ctx.register("PHONE", "13812345678");
        ctx.register("EMAIL", "dev@example.com");

        StreamingUnmasker unmasker = new StreamingUnmasker(ctx);
        List<String> chunks = List.of(
                "您好，已向<PH",
                "ONE_",
                "1>发送验证码，并抄送<E",
                "MAIL_1",
                ">，请查收！"
        );

        StringBuilder out = new StringBuilder();
        for (String c : chunks) {
            out.append(unmasker.feed(c));
        }
        out.append(unmasker.flush());

        assertThat(out.toString()).isEqualTo("您好，已向13812345678发送验证码，并抄送dev@example.com，请查收！");
    }

    @Test
    void emitsNormalTextImmediatelyAndPreservesLiteralLessThanOnFlush() {
        PiiRedactionContext ctx = new PiiRedactionContext();
        ctx.register("PHONE", "13812345678");

        StreamingUnmasker unmasker = new StreamingUnmasker(ctx);
        assertThat(unmasker.feed("普通文本立刻输出")).isEqualTo("普通文本立刻输出");
        // 遇到普通 "<" 符号后不匹配占位符前缀时立刻释放
        assertThat(unmasker.feed("a < b 且尾部残留<")).isEqualTo("a < b 且尾部残留");
        assertThat(unmasker.flush()).isEqualTo("<");
    }
}
