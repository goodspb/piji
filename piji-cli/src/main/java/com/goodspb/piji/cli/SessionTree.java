package com.goodspb.piji.cli;

import com.goodspb.piji.agent.AppMessage;
import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ToolCall;
import com.goodspb.piji.ai.ToolResultMessage;
import com.goodspb.piji.ai.UserContent;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.coding.session.SessionEntry;
import com.goodspb.piji.coding.session.SessionTreeNode;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;

/**
 * Prints a session's tree for {@code /tree}, after Pi's tree selector in its default filter: settings and
 * bookkeeping entries, piji's system messages and assistant messages with neither text nor an error are left
 * out, and their children take their place. A chain of single children stays in one column; where an entry has
 * several children, each starts a branch with {@code ├─} or {@code └─}. Entries on the current branch carry a
 * {@code •}, and the last of them is marked as the current point.
 */
final class SessionTree {

    private static final String BRANCH = "├─ ";
    private static final String LAST_BRANCH = "└─ ";
    private static final String GUTTER = "│  ";
    private static final String SPACE = "   ";
    private static final String ON_PATH = "• ";
    private static final String OFF_PATH = "  ";
    private static final String CURRENT = " ← current";

    private final Theme theme;
    private final int width;
    private final Map<String, ToolCall> toolCalls = new HashMap<>();
    private final Set<String> path = new HashSet<>();
    private @Nullable String current;

    private SessionTree(Theme theme, int width) {
        this.theme = theme;
        this.width = width;
    }

    /** One line to print, with the prefix that goes before it and before its children. */
    private record Frame(SessionTreeNode node, String prefix, String childPrefix) {}

    /**
     * Renders a tree.
     *
     * @param roots the session's roots, as {@code SessionManager.tree()} gives them
     * @param branch the entries from the root to the leaf
     * @param theme the styles
     * @param width the terminal width; lines are cut to fit, 0 for no limit
     * @return the lines, empty when nothing is shown
     */
    static List<String> render(List<SessionTreeNode> roots, List<SessionEntry> branch, Theme theme, int width) {
        var tree = new SessionTree(theme, width);
        return tree.lines(roots, branch);
    }

    private List<String> lines(List<SessionTreeNode> roots, List<SessionEntry> branch) {
        collectToolCalls(roots);
        branch.forEach(entry -> path.add(entry.id()));
        current = branch.reversed().stream().filter(SessionTree::visible).map(SessionEntry::id)
                .findFirst().orElse(null);
        var lines = new ArrayList<String>();
        Deque<Frame> stack = new ArrayDeque<>();
        push(stack, lift(roots), "");
        while (!stack.isEmpty()) {
            Frame frame = stack.pop();
            lines.add(line(frame));
            push(stack, lift(frame.node().children()), frame.childPrefix());
        }
        return lines;
    }

    /** Pushes the shown children so the first is printed first; several children each start a branch. */
    private static void push(Deque<Frame> stack, List<SessionTreeNode> children, String prefix) {
        if (children.size() == 1) {
            stack.push(new Frame(children.getFirst(), prefix, prefix));
            return;
        }
        for (int i = children.size() - 1; i >= 0; i--) {
            boolean last = i == children.size() - 1;
            stack.push(new Frame(children.get(i), prefix + (last ? LAST_BRANCH : BRANCH),
                    prefix + (last ? SPACE : GUTTER)));
        }
    }

    /** The nearest shown descendants, in order: a hidden entry is replaced by its children. */
    private static List<SessionTreeNode> lift(List<SessionTreeNode> children) {
        var shown = new ArrayList<SessionTreeNode>();
        Deque<SessionTreeNode> pending = new ArrayDeque<>();
        children.reversed().forEach(pending::push);
        while (!pending.isEmpty()) {
            SessionTreeNode node = pending.pop();
            if (visible(node.entry())) {
                shown.add(node);
            } else {
                node.children().reversed().forEach(pending::push);
            }
        }
        return shown;
    }

    private void collectToolCalls(Collection<SessionTreeNode> roots) {
        Deque<SessionTreeNode> pending = new ArrayDeque<>(roots);
        while (!pending.isEmpty()) {
            SessionTreeNode node = pending.pop();
            if (node.entry() instanceof SessionEntry.MessageEntry(var id, var parent, var time,
                    LlmMessage(AssistantMessage assistant))) {
                assistant.content().stream().filter(ToolCall.class::isInstance).map(ToolCall.class::cast)
                        .forEach(call -> toolCalls.put(call.id(), call));
            }
            pending.addAll(node.children());
        }
    }

    private String line(Frame frame) {
        SessionEntry entry = frame.node().entry();
        boolean onPath = path.contains(entry.id());
        String label = frame.node().label() == null ? "" : "[" + frame.node().label() + "] ";
        String suffix = entry.id().equals(current) ? CURRENT : "";
        String head = frame.prefix() + (onPath ? ON_PATH : OFF_PATH) + entry.id() + " " + label;
        Text text = text(entry);
        int room = width <= 0 ? Integer.MAX_VALUE
                : width - 1 - head.length() - text.role().length() - suffix.length();
        return theme.muted(frame.prefix()) + (onPath ? theme.accent(ON_PATH) : OFF_PATH)
                + theme.muted(entry.id()) + " " + (label.isEmpty() ? "" : theme.warning(label))
                + text.style(theme, cut(text.body(), room)) + (suffix.isEmpty() ? "" : theme.accent(suffix));
    }

    /** What an entry shows: a role and a one-line body, styled by kind. */
    private record Text(Kind kind, String role, String body) {
        String style(Theme theme, String cut) {
            return switch (kind) {
                case USER -> theme.accent(role) + cut;
                case ASSISTANT -> theme.green(role) + cut;
                case ASSISTANT_NOTE -> theme.green(role) + theme.muted(cut);
                case ASSISTANT_ERROR -> theme.green(role) + theme.error(cut);
                case MUTED -> theme.muted(role + cut);
                case SUMMARY -> theme.warning(role) + cut;
            };
        }
    }

    private enum Kind { USER, ASSISTANT, ASSISTANT_NOTE, ASSISTANT_ERROR, MUTED, SUMMARY }

    private Text text(SessionEntry entry) {
        return switch (entry) {
            case SessionEntry.MessageEntry message -> messageText(message);
            case SessionEntry.CustomMessageEntry custom ->
                    new Text(Kind.MUTED, "[" + custom.customType() + "]: ", normalize(text(custom.content())));
            case SessionEntry.CompactionEntry compaction -> new Text(Kind.MUTED,
                    "[compaction: " + Math.round(compaction.tokensBefore() / 1000.0) + "k tokens]", "");
            case SessionEntry.BranchSummaryEntry summary ->
                    new Text(Kind.SUMMARY, "[branch summary]: ", normalize(summary.summary()));
            default -> new Text(Kind.MUTED, "[" + entry.getClass().getSimpleName() + "]", "");
        };
    }

    private Text messageText(SessionEntry.MessageEntry entry) {
        return switch (entry.message()) {
            case LlmMessage(UserMessage user) -> new Text(Kind.USER, "user: ", normalize(text(user.content())));
            case LlmMessage(AssistantMessage assistant) -> {
                String text = normalize(assistantText(assistant));
                if (!text.isEmpty()) {
                    yield new Text(Kind.ASSISTANT, "assistant: ", text);
                }
                if (assistant.stopReason() == StopReason.ABORTED) {
                    yield new Text(Kind.ASSISTANT_NOTE, "assistant: ", "(aborted)");
                }
                yield assistant.errorMessage() != null
                        ? new Text(Kind.ASSISTANT_ERROR, "assistant: ", normalize(assistant.errorMessage()))
                        : new Text(Kind.ASSISTANT_NOTE, "assistant: ", "(no content)");
            }
            case LlmMessage(ToolResultMessage result) -> {
                ToolCall call = toolCalls.get(result.toolCallId());
                yield call == null ? new Text(Kind.MUTED, "[" + result.toolName() + "]", "")
                        : new Text(Kind.MUTED, "[" + call.name() + "] ", ToolBlock.summary(call.name(),
                                call.arguments()));
            }
            case LlmMessage llm -> new Text(Kind.MUTED, "[" + llm.message().getClass().getSimpleName() + "]", "");
            case AppMessage app -> new Text(Kind.MUTED, "[" + app.kind() + "]", "");
        };
    }

    /** Pi's default filter, plus piji's system messages, which Pi does not have. */
    private static boolean visible(SessionEntry entry) {
        return switch (entry) {
            case SessionEntry.MessageEntry(var id, var parent, var time, LlmMessage(SystemMessage system)) -> false;
            case SessionEntry.MessageEntry(var id, var parent, var time, LlmMessage(AssistantMessage assistant)) ->
                    !assistantText(assistant).isBlank() || assistant.stopReason() == StopReason.ABORTED
                            || assistant.stopReason() == StopReason.ERROR;
            case SessionEntry.MessageEntry message -> true;
            case SessionEntry.CustomMessageEntry custom -> true;
            case SessionEntry.CompactionEntry compaction -> true;
            case SessionEntry.BranchSummaryEntry summary -> true;
            default -> false;
        };
    }

    private static String assistantText(AssistantMessage message) {
        return message.content().stream().filter(TextContent.class::isInstance)
                .map(c -> ((TextContent) c).text()).collect(Collectors.joining());
    }

    static String text(List<UserContent> content) {
        return content.stream().filter(TextContent.class::isInstance)
                .map(c -> ((TextContent) c).text()).collect(Collectors.joining("\n"));
    }

    /** Pi's normalize: newlines and tabs become spaces, then the ends are trimmed. */
    static String normalize(String text) {
        return text.replaceAll("[\n\t]", " ").strip();
    }

    static String cut(String text, int room) {
        if (text.length() <= room) {
            return text;
        }
        return room <= 1 ? "" : text.substring(0, room - 1) + "…";
    }
}
