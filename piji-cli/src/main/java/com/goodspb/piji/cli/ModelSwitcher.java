package com.goodspb.piji.cli;

import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.coding.AgentSession;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Switches the session's model among the available ones: Ctrl+P cycles as Pi's {@code cycleModel}, and
 * {@code /model [search]} stands in for Pi's model selector (Ctrl+L), which needs a redrawn list.
 */
final class ModelSwitcher {

    private final AgentSession session;
    private final List<Model> models;
    private final @Nullable ThinkingLevel defaultThinking;

    /**
     * Creates a switcher.
     *
     * @param session the session to switch
     * @param models the models whose provider has credentials, in registry order
     * @param defaultThinking the settings' default thinking level, applied on a switch as Pi does
     */
    ModelSwitcher(AgentSession session, List<Model> models, @Nullable ThinkingLevel defaultThinking) {
        this.session = session;
        this.models = List.copyOf(models);
        this.defaultThinking = defaultThinking;
    }

    /**
     * Switches to the next available model, wrapping around.
     *
     * @return the status to show
     */
    String cycle() {
        Model current = session.state().model();
        int index = indexOf(current);
        Optional<Integer> next = models.isEmpty() ? Optional.empty()
                : index < 0 ? Optional.of(0)
                : models.size() == 1 ? Optional.empty()
                : Optional.of((index + 1) % models.size());
        return next.map(i -> switchTo(models.get(i))).orElse("Only one model available");
    }

    /**
     * Handles {@code /model}: without a search it lists the models; with one it switches to the exact
     * {@code provider/id} or {@code id}, or to the only fuzzy match, and otherwise lists the matches.
     *
     * @param search the text after {@code /model}, possibly empty
     * @return the lines to show
     */
    List<String> select(String search) {
        String query = search.strip();
        if (!query.isEmpty()) {
            for (Model model : models) {
                if (query.equals(model.provider() + "/" + model.id()) || query.equals(model.id())) {
                    return List.of(switchTo(model));
                }
            }
        }
        List<Model> matches = ModelList.filter(models, query);
        if (!query.isEmpty() && matches.size() == 1) {
            return List.of(switchTo(matches.getFirst()));
        }
        if (matches.isEmpty()) {
            return List.of(query.isEmpty() ? ModelSelection.NO_MODELS : "No model matches '" + query + "'");
        }
        var lines = new ArrayList<String>();
        Model current = session.state().model();
        for (Model model : matches) {
            boolean selected = model.provider().equals(current.provider()) && model.id().equals(current.id());
            lines.add((selected ? "→ " : "  ") + name(model));
        }
        lines.add("Type /model <provider/id> to switch; Tab completes.");
        return lines;
    }

    /**
     * Returns the names {@code /model} accepts, for completion.
     *
     * @return {@code provider/id} of every available model
     */
    List<String> names() {
        return models.stream().map(ModelSwitcher::name).toList();
    }

    private String switchTo(Model model) {
        ThinkingLevel previous = session.state().thinking();
        session.setModel(model);
        session.setThinkingLevel(defaultThinking != null ? defaultThinking : previous);
        ThinkingLevel thinking = session.state().thinking();
        String level = model.reasoning() && thinking != ThinkingLevel.OFF
                ? " (thinking: " + thinking.name().toLowerCase(Locale.ROOT) + ")" : "";
        return "Switched to " + (model.name().isEmpty() ? model.id() : model.name()) + level;
    }

    private int indexOf(Model model) {
        for (int i = 0; i < models.size(); i++) {
            if (models.get(i).provider().equals(model.provider()) && models.get(i).id().equals(model.id())) {
                return i;
            }
        }
        return -1;
    }

    private static String name(Model model) {
        return model.provider() + "/" + model.id();
    }
}
