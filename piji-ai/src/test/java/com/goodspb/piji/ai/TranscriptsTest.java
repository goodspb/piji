package com.goodspb.piji.ai;

import static com.goodspb.piji.ai.TestMessages.sections;
import static com.goodspb.piji.ai.TestMessages.system;
import static com.goodspb.piji.ai.TestMessages.tool;
import static com.goodspb.piji.ai.TestMessages.tools;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class TranscriptsTest {

    @Nested
    class CurrentTools {

        @Test
        void appliesAdditionsAndRemovalsInOrder() {
            List<Message> transcript = List.of(
                    tools(List.of(tool("read"), tool("bash")), List.of()),
                    UserMessage.of("hi"),
                    tools(List.of(tool("grep")), List.of("bash")));

            assertThat(Transcripts.currentTools(transcript)).extracting(Tool::name).containsExactly("read", "grep");
        }

        @Test
        void readdedToolReplacesDefinitionAndKeepsPosition() {
            List<Message> transcript = List.of(
                    tools(List.of(tool("read"), tool("bash")), List.of()),
                    tools(List.of(tool("read", "new description")), List.of()));

            assertThat(Transcripts.currentTools(transcript))
                    .extracting(Tool::name, Tool::description)
                    .containsExactly(
                            org.assertj.core.groups.Tuple.tuple("read", "new description"),
                            org.assertj.core.groups.Tuple.tuple("bash", "bash tool"));
        }

        @Test
        void removedThenAddedInSameMessageEndsPresent() {
            List<Message> transcript = List.of(
                    tools(List.of(tool("read")), List.of()), tools(List.of(tool("read")), List.of("read")));

            assertThat(Transcripts.currentTools(transcript)).extracting(Tool::name).containsExactly("read");
        }

        @Test
        void emptyWithoutSystemMessages() {
            assertThat(Transcripts.currentTools(List.of(UserMessage.of("hi")))).isEmpty();
        }
    }

    @Nested
    class CurrentSystemMessage {

        @Test
        void emptyWithoutSystemMessages() {
            assertThat(Transcripts.currentSystemMessage(List.of(UserMessage.of("hi")))).isEmpty();
        }

        @Test
        void joinsContentAndPatchesSectionsByName() {
            var first = new SystemMessage(
                    "base", sections("tools", "<tools>a</tools>", "cwd", "<cwd>/x</cwd>"), List.of(tool("read")),
                    List.of(), Instant.ofEpochSecond(1));
            var later = new SystemMessage(
                    "more", sections("cwd", "<cwd>/y</cwd>", "model", "<model>m</model>"), List.of(), List.of(),
                    Instant.ofEpochSecond(2));

            var merged = Transcripts.currentSystemMessage(List.of(first, UserMessage.of("hi"), later)).orElseThrow();

            assertThat(merged.content()).isEqualTo("base\n\nmore");
            assertThat(merged.sections())
                    .containsExactly(
                            java.util.Map.entry("tools", "<tools>a</tools>"),
                            java.util.Map.entry("cwd", "<cwd>/y</cwd>"),
                            java.util.Map.entry("model", "<model>m</model>"));
            assertThat(merged.toolsAdded()).extracting(Tool::name).containsExactly("read");
            assertThat(merged.toolsRemoved()).isEmpty();
            assertThat(merged.timestamp()).isEqualTo(Instant.ofEpochSecond(1));
        }

        @Test
        void nullSectionRemovesIt() {
            var merged = Transcripts.currentSystemMessage(List.of(
                            system("", sections("a", "A", "b", "B")), system("", sections("a", null))))
                    .orElseThrow();

            assertThat(merged.sections()).containsOnlyKeys("b");
        }

        @Test
        void emptyContentIsSkipped() {
            var merged = Transcripts.currentSystemMessage(
                            List.of(system("base", sections()), system("", sections()), system("extra", sections())))
                    .orElseThrow();

            assertThat(merged.content()).isEqualTo("base\n\nextra");
        }
    }

    @Nested
    class Collapse {

        @Test
        void mergedSystemMessageLeadsAndOthersAreDropped() {
            var user = UserMessage.of("one");
            var second = UserMessage.of("two");
            var context = new Context(List.of(
                    system("base", sections()), user, tools(List.of(tool("read")), List.of()), second));

            var collapsed = Transcripts.collapse(context);

            assertThat(collapsed.messages()).hasSize(3);
            var head = (SystemMessage) collapsed.messages().get(0);
            assertThat(head.content()).isEqualTo("base");
            assertThat(head.toolsAdded()).extracting(Tool::name).containsExactly("read");
            assertThat(collapsed.messages().subList(1, 3)).containsExactly(user, second);
        }

        @Test
        void withoutSystemMessagesKeepsMessages() {
            var user = UserMessage.of("one");

            assertThat(Transcripts.collapse(new Context(List.of(user))).messages()).containsExactly(user);
        }
    }

    @Nested
    class SystemText {

        @Test
        void rendersContentThenPresentSections() {
            var message = system("base", sections("tools", "T", "gone", null, "empty", "", "cwd", "C"));

            assertThat(Transcripts.systemText(message)).isEqualTo("base\n\nT\n\nC");
        }

        @Test
        void sectionsOnlyWhenContentIsEmpty() {
            assertThat(Transcripts.systemText(system("", sections("preamble", "P")))).isEqualTo("P");
        }
    }
}
