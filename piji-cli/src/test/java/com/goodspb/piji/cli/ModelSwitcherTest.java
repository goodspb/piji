package com.goodspb.piji.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.ai.PijiAi;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.ai.provider.FauxProvider;
import com.goodspb.piji.coding.AgentSession;
import com.goodspb.piji.coding.SessionOptions;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ModelSwitcherTest {

    @TempDir
    Path dir;

    private AgentSession session() {
        return AgentSession.create(SessionOptions.builder(FauxProvider.SCRIPTED).thinking(ThinkingLevel.LOW)
                .ai(PijiAi.builder().provider(new FauxProvider()).build()).cwd(dir).build());
    }

    @Test
    void cyclingWrapsAroundAndAppliesTheDefaultThinkingLevel() {
        AgentSession session = session();
        var switcher = new ModelSwitcher(session, List.of(FauxProvider.SCRIPTED, FauxProvider.ECHO),
                ThinkingLevel.HIGH);

        assertThat(switcher.cycle()).isEqualTo("Switched to Faux (echo) (thinking: high)");
        assertThat(switcher.cycle()).isEqualTo("Switched to Faux (scripted) (thinking: high)");
        assertThat(session.state().model()).isEqualTo(FauxProvider.SCRIPTED);
    }

    @Test
    void withOneModelThereIsNothingToCycleTo() {
        assertThat(new ModelSwitcher(session(), List.of(FauxProvider.SCRIPTED), null).cycle())
                .isEqualTo("Only one model available");
    }

    @Test
    void selectingListsMatchesSwitchesOnAnExactOrOnlyMatchAndKeepsTheLevelWithoutADefault() {
        AgentSession session = session();
        var switcher = new ModelSwitcher(session, List.of(FauxProvider.SCRIPTED, FauxProvider.ECHO), null);

        assertThat(switcher.select("")).containsExactly("→ faux/faux-1", "  faux/echo",
                "Type /model <provider/id> to switch; Tab completes.");
        assertThat(switcher.select("faux")).hasSize(3);
        assertThat(switcher.select("nothing")).containsExactly("No model matches 'nothing'");
        assertThat(switcher.select("ech")).containsExactly("Switched to Faux (echo) (thinking: low)");
        assertThat(switcher.select("faux/faux-1")).containsExactly("Switched to Faux (scripted) (thinking: low)");
        assertThat(switcher.names()).containsExactly("faux/faux-1", "faux/echo");
    }
}
