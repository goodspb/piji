package com.goodspb.piji.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.goodspb.piji.ai.ImageContent;
import com.goodspb.piji.ai.Message;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.ai.provider.FauxProvider;
import com.goodspb.piji.ai.schema.Schema;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class AgentTypesTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** A tool that echoes its "text" argument. */
    record EchoTool(String name) implements AgentTool {
        @Override
        public String label() {
            return "Echo";
        }

        @Override
        public String description() {
            return "Echo the text back.";
        }

        @Override
        public JsonNode parameters() {
            return Schema.object().prop("text", Schema.string()).required("text").build();
        }

        @Override
        public ToolResult execute(String toolCallId, JsonNode args, ToolContext ctx) {
            return ToolResult.text(args.get("text").asString());
        }
    }

    record Notice(String text) implements AppMessage {
        @Override
        public String kind() {
            return "notice";
        }
    }

    @Test
    void toolResultFactories() {
        assertThat(ToolResult.text("ok")).isEqualTo(new ToolResult(List.of(new TextContent("ok")), null, false));
        assertThat(ToolResult.error("bad").isError()).isTrue();
        var details = JSON.createObjectNode().put("diff", "+a");
        assertThat(ToolResult.text("ok").withDetails(details).details()).isEqualTo(details);
    }

    @Test
    void toolResultTextJoinsTheTextBlocks() {
        var result = new ToolResult(List.of(new TextContent("one"), new ImageContent("image/png", "AAAA"),
                new TextContent("two")), null, false);

        assertThat(result.text()).isEqualTo("one\ntwo");
        assertThat(new ToolResult(List.of(), null, false).text()).isEmpty();
    }

    @Test
    void toolDefinitionCarriesTheSchema() {
        var tool = new EchoTool("echo");
        assertThat(tool.definition().name()).isEqualTo("echo");
        assertThat(tool.definition().parameters()).isEqualTo(tool.parameters());
    }

    @Test
    void replacementKeepsOmittedFields() {
        var details = JSON.createObjectNode().put("k", 1);
        var original = ToolResult.text("out").withDetails(details);

        assertThat(new AfterToolCall.Replacement(null, null, true).applyTo(original))
                .isEqualTo(new ToolResult(original.content(), details, true));
        assertThat(new AfterToolCall.Replacement(List.of(new TextContent("new")), null, null).applyTo(original))
                .isEqualTo(new ToolResult(List.of(new TextContent("new")), details, false));
    }

    @Test
    void defaultConversionDropsAppMessages() {
        Message user = UserMessage.of("hi");
        List<AgentMessage> transcript = List.of(new Notice("compacted"), AgentMessage.of(user));
        assertThat(AgentMessage.llmMessages(transcript)).containsExactly(user);
    }

    @Test
    void stateReplaysTheSystemPrompt() {
        var state = new AgentState(FauxProvider.ECHO, ThinkingLevel.OFF, List.of(),
                List.of(AgentMessage.of(SystemMessage.of("Be brief.")), AgentMessage.of(UserMessage.of("hi"))),
                false, null, Set.of(), null);
        assertThat(state.systemPrompt()).isEqualTo("Be brief.");

        var empty = new AgentState(FauxProvider.ECHO, ThinkingLevel.OFF, List.of(), List.of(), false, null,
                Set.of(), null);
        assertThat(empty.systemPrompt()).isEmpty();
    }

    @Test
    void optionsHaveDefaults() {
        var options = AgentOptions.builder(FauxProvider.ECHO).build();
        assertThat(options.tools()).isEmpty();
        assertThat(options.thinking()).isEqualTo(ThinkingLevel.OFF);
        assertThat(options.cwd()).isEqualTo(Path.of("").toAbsolutePath());
        assertThat(options.steeringMode()).isEqualTo(QueueMode.ONE_AT_A_TIME);
        assertThat(options.followUpMode()).isEqualTo(QueueMode.ONE_AT_A_TIME);
        assertThat(options.beforeToolCall()).isSameAs(BeforeToolCall.ALLOW_ALL);

        var copy = options.toBuilder().systemPrompt("x").build();
        assertThat(copy.systemPrompt()).isEqualTo("x");
        assertThat(copy.ai()).isSameAs(options.ai());
    }

    @Test
    void optionsRejectDuplicateToolNames() {
        var builder = AgentOptions.builder(FauxProvider.ECHO).tools(List.of(new EchoTool("a"), new EchoTool("a")));
        assertThatThrownBy(builder::build)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Duplicate tool name: a");
    }
}
