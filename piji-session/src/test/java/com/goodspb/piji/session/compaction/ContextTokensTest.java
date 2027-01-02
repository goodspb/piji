package com.goodspb.piji.session.compaction;

import static com.goodspb.piji.session.compaction.Messages.assistant;
import static com.goodspb.piji.session.compaction.Messages.call;
import static com.goodspb.piji.session.compaction.Messages.result;
import static com.goodspb.piji.session.compaction.Messages.toolCalls;
import static com.goodspb.piji.session.compaction.Messages.user;
import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.ai.ImageContent;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ThinkingContent;
import com.goodspb.piji.ai.Usage;
import com.goodspb.piji.ai.UsageCost;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.session.SessionMessage;
import java.util.List;
import org.junit.jupiter.api.Test;

class ContextTokensTest {

    @Test
    void estimatesFourCharactersPerTokenRoundedUp() {
        assertThat(ContextTokens.estimate(user("abcd"))).isEqualTo(1);
        assertThat(ContextTokens.estimate(user("abcde"))).isEqualTo(2);
        assertThat(ContextTokens.estimate(user(""))).isZero();
    }

    @Test
    void countsChineseJapaneseAndKoreanAsATokenPerCharacter() {
        assertThat(ContextTokens.estimate(user("你好世界"))).isEqualTo(4);
        assertThat(ContextTokens.estimate(user("你好，世界。"))).isEqualTo(6);
        assertThat(ContextTokens.estimate(user("こんにちは"))).isEqualTo(5);
        assertThat(ContextTokens.estimate(user("カタカナ"))).isEqualTo(4);
        assertThat(ContextTokens.estimate(user("안녕하세요"))).isEqualTo(5);
        // Outside the BMP: one character, two UTF-16 units.
        assertThat(ContextTokens.estimate(user("𠮷"))).isEqualTo(1);
        // Four Chinese characters, then eight others.
        assertThat(ContextTokens.estimate(user("修复错误 in main"))).isEqualTo(6);
        assertThat(ContextTokens.estimate(user("привет, мир!"))).isEqualTo(3);
    }

    @Test
    void countsChineseInEveryKindOfMessage() {
        var reply = assistant(List.of(new ThinkingContent("想一想", "sig", false), new TextContent("好的")),
                Usage.EMPTY, StopReason.STOP);
        assertThat(ContextTokens.estimate(reply)).isEqualTo(5);
        assertThat(ContextTokens.estimate(toolCalls(call("c1", "read", "文件"))))
                .isEqualTo(("read{\"path\":\"\"}".length() + 2 * 4 + 3) / 4);
        assertThat(ContextTokens.estimate(AgentMessage.of(SystemMessage.of("你是助手")))).isEqualTo(4);
        assertThat(ContextTokens.estimate(new SessionMessage.CompactionSummary("摘要", 10, Messages.TIME)))
                .isEqualTo(2);
    }

    @Test
    void countsImagesThinkingAndToolCalls() {
        var image = AgentMessage.of(new UserMessage(
                List.of(new TextContent("look"), new ImageContent("aGk=", "image/png")), Messages.TIME));
        assertThat(ContextTokens.estimate(image)).isEqualTo((4 + 4800 + 3) / 4);

        var thinking = assistant(List.of(new ThinkingContent("12345678", "sig", false), new TextContent("1234")),
                Usage.EMPTY, StopReason.STOP);
        assertThat(ContextTokens.estimate(thinking)).isEqualTo(3);

        // "read" plus {"path":"a"}
        var calls = toolCalls(call("c1", "read", "a"));
        assertThat(ContextTokens.estimate(calls)).isEqualTo((4 + "{\"path\":\"a\"}".length() + 3) / 4);
        assertThat(ContextTokens.estimate(result("c1", 5))).isEqualTo(5);
    }

    @Test
    void usageOnlyCountsCompletedNonEmptyResponses() {
        var usage = new Usage(10, 5, 0, 0, 0, UsageCost.ZERO);
        assertThat(ContextTokens.fromUsage(usage)).isEqualTo(15);
        assertThat(ContextTokens.usage(assistant(List.of(), usage, StopReason.STOP))).contains(usage);
        assertThat(ContextTokens.usage(assistant(List.of(), usage, StopReason.ERROR))).isEmpty();
        assertThat(ContextTokens.usage(assistant(List.of(), usage, StopReason.ABORTED))).isEmpty();
        assertThat(ContextTokens.usage(assistant(List.of(), Usage.EMPTY, StopReason.STOP))).isEmpty();
        assertThat(ContextTokens.usage(user(3))).isEmpty();
    }

    @Test
    void contextIsTheNewestUsagePlusTheMessagesAfterIt() {
        var messages = List.of(user(50), assistant("first", 1000), user(10), assistant("second", 2000),
                user(7), result("c", 3));
        var estimate = ContextTokens.estimate(messages);
        assertThat(estimate.usageTokens()).isEqualTo(2000);
        assertThat(estimate.trailingTokens()).isEqualTo(10);
        assertThat(estimate.tokens()).isEqualTo(2010);
        assertThat(estimate.lastUsageIndex()).isEqualTo(3);
    }

    @Test
    void contextWithoutUsageIsEstimated() {
        var estimate = ContextTokens.estimate(List.of(user(5), assistant(6)));
        assertThat(estimate).isEqualTo(new ContextTokens.Estimate(11, 0, 11, null));
    }
}
