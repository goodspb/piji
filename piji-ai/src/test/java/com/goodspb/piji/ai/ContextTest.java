package com.goodspb.piji.ai;

import static com.goodspb.piji.ai.TestMessages.tool;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class ContextTest {

    @Test
    void ofFoldsPromptAndToolsIntoLeadingSystemMessage() {
        var user = UserMessage.of("hi");

        var context = Context.of("be brief", List.of(tool("read")), List.of(user));

        assertThat(context.messages()).hasSize(2);
        var head = (SystemMessage) context.messages().get(0);
        assertThat(head.content()).isEqualTo("be brief");
        assertThat(head.toolsAdded()).extracting(Tool::name).containsExactly("read");
        assertThat(head.timestamp()).isEqualTo(Instant.EPOCH);
        assertThat(context.messages().get(1)).isSameAs(user);
    }

    @Test
    void ofWithToolsOnlyStillAddsSystemMessage() {
        var context = Context.of(null, List.of(tool("read")), List.of());

        assertThat(context.messages()).singleElement().isInstanceOf(SystemMessage.class);
        assertThat(((SystemMessage) context.messages().get(0)).content()).isEmpty();
    }

    @Test
    void ofWithoutPromptOrToolsAddsNothing() {
        var user = UserMessage.of("hi");

        assertThat(Context.of("", List.of(), List.of(user)).messages()).containsExactly(user);
        assertThat(Context.of(null, List.of(), List.of(user)).messages()).containsExactly(user);
    }
}
