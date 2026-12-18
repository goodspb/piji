package com.goodspb.piji.coding;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.Context;
import com.goodspb.piji.ai.Message;
import com.goodspb.piji.ai.PijiAi;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.Tool;
import com.goodspb.piji.ai.Transcripts;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.ai.provider.FauxProvider;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

@Timeout(10)
class AgentSessionTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir
    Path dir;

    private final FauxProvider faux = new FauxProvider();
    private final List<Context> requests = new CopyOnWriteArrayList<>();

    private AgentSession session() {
        return AgentSession.create(SessionOptions.builder(FauxProvider.SCRIPTED)
                .ai(PijiAi.builder().provider(faux).build())
                .cwd(dir)
                .build());
    }

    private void enqueue(AssistantMessage reply) {
        faux.enqueue((context, model) -> {
            requests.add(context);
            return reply;
        });
    }

    private static List<SystemMessage> systemMessages(List<AgentMessage> messages) {
        return AgentMessage.llmMessages(messages).stream()
                .filter(SystemMessage.class::isInstance)
                .map(SystemMessage.class::cast)
                .toList();
    }

    @Test
    void transcriptStartsWithEverySectionAndTheDefaultTools() {
        var session = session();

        var head = systemMessages(session.state().messages());

        assertThat(head).hasSize(1);
        assertThat(head.getFirst().sections().keySet()).containsExactly("preamble", "tools", "rules", "model", "cwd");
        assertThat(head.getFirst().toolsAdded()).extracting(Tool::name).containsExactly("read", "bash", "edit", "write");
        assertThat(session.systemPrompt())
                .startsWith(SystemPrompt.PREAMBLE)
                .endsWith("<cwd>\n" + dir.toString().replace('\\', '/') + "\n</cwd>");
    }

    @Test
    void runsToolsInTheWorkingDirectoryAndSendsThePrompt() throws Exception {
        var args = JSON.createObjectNode().put("path", "hello.txt").put("content", "hi");
        enqueue(FauxProvider.reply(StopReason.TOOL_USE, FauxProvider.toolCall("write", args)));
        enqueue(FauxProvider.text("Done."));
        var session = session();

        session.prompt("Create hello.txt").join();

        assertThat(Files.readString(dir.resolve("hello.txt"))).isEqualTo("hi");
        List<Message> first = Transcripts.collapse(requests.getFirst()).messages();
        assertThat(first.getFirst()).isInstanceOf(SystemMessage.class);
        assertThat(Transcripts.systemText((SystemMessage) first.getFirst())).isEqualTo(session.systemPrompt());
        assertThat(first.get(1)).isInstanceOf(UserMessage.class);
        // An unchanged prompt adds no system message.
        assertThat(systemMessages(session.state().messages())).hasSize(1);
    }

    @Test
    void switchingModelsAppendsOnlyTheModelSection() {
        enqueue(FauxProvider.text("one"));
        enqueue(FauxProvider.text("two"));
        var session = session();
        session.prompt("first").join();

        session.setModel(FauxProvider.ECHO);
        session.prompt("second").join();

        var systems = systemMessages(session.state().messages());
        assertThat(systems).hasSize(2);
        assertThat(systems.get(1).sections())
                .containsOnlyKeys("model")
                .containsValue("<model>\nYou are powered by the model Faux (echo) (id: echo, provider: faux).\n</model>");
        assertThat(systems.get(1).toolsAdded()).isEmpty();
        assertThat(session.systemPrompt()).contains("Faux (echo)").doesNotContain("Faux (scripted)");
    }

    @Test
    void customPromptReplacesThePreambleAndListsNoTools() {
        var session = AgentSession.create(SessionOptions.builder(FauxProvider.SCRIPTED)
                .ai(PijiAi.builder().provider(faux).build())
                .cwd(dir)
                .customPrompt("You review code.")
                .appendSystemPrompt("Reply in English.")
                .build());

        assertThat(session.systemPrompt())
                .startsWith("You review code.\n\n<addendum>\nReply in English.\n</addendum>")
                .doesNotContain("<tools>");
        // The tools are still declared.
        assertThat(session.state().tools()).hasSize(4);
    }
}
