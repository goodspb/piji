package com.goodspb.piji.session;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.ai.UserContent;
import com.goodspb.piji.session.SessionEntry.BranchSummaryEntry;
import com.goodspb.piji.session.SessionEntry.CompactionEntry;
import com.goodspb.piji.session.SessionEntry.CustomEntry;
import com.goodspb.piji.session.SessionEntry.CustomMessageEntry;
import com.goodspb.piji.session.SessionEntry.LabelEntry;
import com.goodspb.piji.session.SessionEntry.MessageEntry;
import com.goodspb.piji.session.SessionEntry.ModelChangeEntry;
import com.goodspb.piji.session.SessionEntry.ThinkingLevelChangeEntry;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/**
 * A conversation kept as an append-only tree of entries in a {@link SessionStore}.
 *
 * <p>Every entry names its parent. The leaf is the entry the next append attaches to; {@link #branch(String)}
 * moves it to an earlier entry, so new entries start a branch and nothing is rewritten. {@link #buildContext()}
 * follows the branch from the root to the leaf and replaces compacted history with its summary.
 *
 * <p>Every append is written to the store before the method returns. If the store throws, the exception is passed
 * on and the session stays as it was. One session is meant to have one writer at a time: when another one has added
 * entries, the store refuses the next append, and the session has to be {@linkplain #open opened} again.
 */
public final class Session {

    private final SessionStore store;
    private final String id;
    private final List<SessionEntry> entries = new ArrayList<>();
    private final Map<String, SessionEntry> byId = new LinkedHashMap<>();
    private final Map<String, LabelEntry> labels = new LinkedHashMap<>();
    private @Nullable String leafId;

    private Session(SessionStore store, String id, List<SessionEntry> entries) {
        this.store = store;
        this.id = id;
        entries.forEach(this::add);
    }

    /**
     * Opens a session, with the leaf at its last entry. A session the store does not have starts empty and is
     * created by its first entry.
     *
     * @param store where the session is kept
     * @param id the session id, chosen by the application
     * @return the session
     */
    public static Session open(SessionStore store, String id) {
        return new Session(store, id, store.load(id));
    }

    /**
     * Returns the session id.
     *
     * @return the id
     */
    public String id() {
        return id;
    }

    // Appending

    /**
     * Appends a transcript message as a child of the leaf and moves the leaf to it. Compaction and branch
     * summaries have their own entries and cannot be appended this way.
     *
     * @param message a model message, a {@link SessionMessage.CustomMessage} or an application's own message
     * @return the new entry's id
     * @throws IllegalArgumentException for a summary message
     * @throws SessionException if another writer added entries to the session
     */
    public synchronized String appendMessage(AgentMessage message) {
        if (message instanceof SessionMessage.CompactionSummary || message instanceof SessionMessage.BranchSummary) {
            throw new IllegalArgumentException("Append summaries with appendCompaction or branchWithSummary");
        }
        return append(id -> new MessageEntry(id, leafId, now(), message));
    }

    /**
     * Records a thinking level change.
     *
     * @param level the new level
     * @return the new entry's id
     */
    public synchronized String appendThinkingLevelChange(ThinkingLevel level) {
        String name = level.name().toLowerCase(Locale.ROOT);
        return append(id -> new ThinkingLevelChangeEntry(id, leafId, now(), name));
    }

    /**
     * Records a model change.
     *
     * @param provider the provider name
     * @param modelId the model id
     * @return the new entry's id
     */
    public synchronized String appendModelChange(String provider, String modelId) {
        return append(id -> new ModelChangeEntry(id, leafId, now(), provider, modelId));
    }

    /**
     * Records a compaction: the context will hold the summary, then the entries from {@code firstKeptEntryId}
     * on.
     *
     * @param summary the summary of the compacted history
     * @param firstKeptEntryId the first entry the context keeps
     * @param tokensBefore the context size before compaction
     * @param systemMessage the complete prompt and tool state at this point, if any
     * @return the new entry's id
     */
    public synchronized String appendCompaction(
            String summary, String firstKeptEntryId, long tokensBefore, @Nullable SystemMessage systemMessage) {
        return appendCompaction(summary, firstKeptEntryId, tokensBefore, systemMessage, null);
    }

    /**
     * Records a compaction with data about it that the model does not see.
     *
     * @param summary the summary of the compacted history
     * @param firstKeptEntryId the first entry the context keeps
     * @param tokensBefore the context size before compaction
     * @param systemMessage the complete prompt and tool state at this point, if any
     * @param details data about the compaction, such as the files read and modified, if any
     * @return the new entry's id
     */
    public synchronized String appendCompaction(String summary, String firstKeptEntryId, long tokensBefore,
            @Nullable SystemMessage systemMessage, @Nullable JsonNode details) {
        return append(id -> new CompactionEntry(
                id, leafId, now(), summary, firstKeptEntryId, tokensBefore, systemMessage, details));
    }

    /**
     * Records application data that never reaches the model.
     *
     * @param customType identifies who wrote the entry
     * @param data the data, if any
     * @return the new entry's id
     */
    public synchronized String appendCustomEntry(String customType, @Nullable JsonNode data) {
        return append(id -> new CustomEntry(id, leafId, now(), customType, data));
    }

    /**
     * Records an application message that reaches the model as a user message.
     *
     * @param customType identifies who wrote the entry
     * @param content the text and images the model sees
     * @param display whether a UI shows the message
     * @param details data for the application only, if any
     * @return the new entry's id
     */
    public synchronized String appendCustomMessageEntry(
            String customType, List<UserContent> content, boolean display, @Nullable JsonNode details) {
        return append(id -> new CustomMessageEntry(id, leafId, now(), customType, content, details, display));
    }

    /**
     * Sets or clears the bookmark label of an entry.
     *
     * @param targetId the entry to label
     * @param label the label; {@code null} or empty clears it
     * @return the new entry's id
     * @throws IllegalArgumentException if there is no such entry
     */
    public synchronized String appendLabelChange(String targetId, @Nullable String label) {
        requireEntry(targetId);
        String value = label == null || label.isEmpty() ? null : label;
        return append(id -> new LabelEntry(id, leafId, now(), targetId, value));
    }

    // Branching

    /**
     * Moves the leaf to an earlier entry; the next append starts a new branch there.
     *
     * @param entryId the entry
     * @throws IllegalArgumentException if there is no such entry
     */
    public synchronized void branch(String entryId) {
        requireEntry(entryId);
        leafId = entryId;
    }

    /** Moves the leaf before the first entry; the next append starts a new root. */
    public synchronized void resetLeaf() {
        leafId = null;
    }

    /**
     * Moves the leaf like {@link #branch(String)} and appends a summary of the branch it left.
     *
     * @param entryId the entry to continue from, or {@code null} to start a new root
     * @param summary the summary of the branch the conversation leaves
     * @return the new entry's id
     * @throws IllegalArgumentException if there is no such entry
     */
    public synchronized String branchWithSummary(@Nullable String entryId, String summary) {
        if (entryId != null) {
            requireEntry(entryId);
        }
        String fromId = leafId == null ? "root" : leafId;
        return append(id -> new BranchSummaryEntry(id, entryId, now(), fromId, summary));
    }

    /**
     * Copies the branch from the root to an entry into a new session of the same store, with the labels of the
     * entries it keeps. This session does not change.
     *
     * @param entryId the last entry to keep
     * @param newId the id of the new session
     * @return the new session
     * @throws IllegalArgumentException if there is no such entry
     */
    public Session fork(String entryId, String newId) {
        return fork(entryId, store, newId);
    }

    /**
     * Copies the branch from the root to an entry into a new session of another store.
     *
     * @param entryId the last entry to keep
     * @param target where the new session is kept
     * @param newId the id of the new session
     * @return the new session
     * @throws IllegalArgumentException if there is no such entry
     */
    public synchronized Session fork(String entryId, SessionStore target, String newId) {
        requireEntry(entryId);
        List<SessionEntry> kept = SessionForks.withoutLabels(SessionContexts.path(byId, entryId));
        Set<String> keptIds = new HashSet<>();
        kept.forEach(entry -> keptIds.add(entry.id()));
        var forked = new ArrayList<>(kept);
        String parent = kept.getLast().id();
        Set<String> used = new HashSet<>(keptIds);
        for (LabelEntry label : labels.values()) {
            if (keptIds.contains(label.targetId())) {
                String labelId = EntryIds.next(used);
                used.add(labelId);
                forked.add(new LabelEntry(labelId, parent, label.timestamp(), label.targetId(), label.label()));
                parent = labelId;
            }
        }
        target.append(newId, 0, List.copyOf(forked));
        return new Session(target, newId, forked);
    }

    // Reading

    /**
     * Returns the id of the leaf, the entry the next append attaches to.
     *
     * @return the leaf id, or {@code null} before the first entry
     */
    public synchronized @Nullable String leafId() {
        return leafId;
    }

    /**
     * Finds an entry.
     *
     * @param id the entry id
     * @return the entry, if there is one with that id
     */
    public synchronized Optional<SessionEntry> entry(String id) {
        return Optional.ofNullable(byId.get(id));
    }

    /**
     * Returns the entries whose parent is the given entry, in the order they were written.
     *
     * @param parentId the parent id
     * @return the children
     */
    public synchronized List<SessionEntry> children(String parentId) {
        return entries.stream().filter(entry -> parentId.equals(entry.parentId())).toList();
    }

    /**
     * Returns the current bookmark label of an entry.
     *
     * @param id the entry id
     * @return the label, if any
     */
    public synchronized Optional<String> label(String id) {
        return Optional.ofNullable(labels.get(id)).map(LabelEntry::label);
    }

    /**
     * Returns every entry in the order they were written.
     *
     * @return the entries
     */
    public synchronized List<SessionEntry> entries() {
        return List.copyOf(entries);
    }

    /**
     * Returns the entries from the root down to the leaf, of every kind.
     *
     * @return the current branch
     */
    public synchronized List<SessionEntry> branchPath() {
        return List.copyOf(SessionContexts.path(byId, leafId));
    }

    /**
     * Returns the entries from the root down to an entry, of every kind.
     *
     * @param entryId the last entry
     * @return the branch, empty if there is no such entry
     */
    public synchronized List<SessionEntry> branchPath(String entryId) {
        return List.copyOf(SessionContexts.path(byId, entryId));
    }

    /**
     * Resolves the current branch into the transcript, thinking level and model to continue with.
     *
     * @return the context
     */
    public synchronized SessionContext buildContext() {
        return SessionContexts.build(byId, leafId);
    }

    /**
     * Returns the entries as a tree. A well-formed session has one root; an entry whose parent is missing is
     * returned as another root. Children are ordered oldest first.
     *
     * @return the roots
     */
    public synchronized List<SessionTreeNode> tree() {
        Map<String, List<SessionEntry>> childrenOf = new HashMap<>();
        var roots = new ArrayList<SessionEntry>();
        for (SessionEntry entry : entries) {
            String parent = entry.parentId();
            if (parent == null || parent.equals(entry.id()) || !byId.containsKey(parent)) {
                roots.add(entry);
            } else {
                childrenOf.computeIfAbsent(parent, key -> new ArrayList<>()).add(entry);
            }
        }
        childrenOf.values().forEach(children -> children.sort(Comparator.comparing(SessionEntry::timestamp)));
        // Built without recursion, as in Pi, so a long session cannot overflow the stack: list the entries
        // parents first, then create the nodes children first.
        var preorder = new ArrayList<SessionEntry>();
        var stack = new ArrayDeque<SessionEntry>(roots);
        while (!stack.isEmpty()) {
            SessionEntry entry = stack.pop();
            preorder.add(entry);
            childrenOf.getOrDefault(entry.id(), List.of()).forEach(stack::push);
        }
        Map<String, SessionTreeNode> nodes = new HashMap<>();
        for (SessionEntry entry : preorder.reversed()) {
            List<SessionTreeNode> children = childrenOf.getOrDefault(entry.id(), List.of()).stream()
                    .map(child -> nodes.get(child.id())).toList();
            nodes.put(entry.id(), new SessionTreeNode(entry, children, label(entry.id()).orElse(null)));
        }
        return roots.stream().map(root -> nodes.get(root.id())).toList();
    }

    // Internals

    private String append(Function<String, SessionEntry> create) {
        SessionEntry entry = create.apply(EntryIds.next(byId.keySet()));
        // Written first: an entry that was not stored must not become the parent of later entries.
        store.append(id, entries.size(), List.of(entry));
        add(entry);
        return entry.id();
    }

    private void add(SessionEntry entry) {
        entries.add(entry);
        byId.put(entry.id(), entry);
        leafId = entry.id();
        if (entry instanceof LabelEntry label) {
            applyLabel(label);
        }
    }

    private void applyLabel(LabelEntry label) {
        // Like Pi's Map: setting keeps an existing label's position, clearing removes it.
        if (label.label() == null) {
            labels.remove(label.targetId());
        } else {
            labels.put(label.targetId(), label);
        }
    }

    private void requireEntry(String id) {
        if (!byId.containsKey(id)) {
            throw new IllegalArgumentException("Entry " + id + " not found");
        }
    }

    /** The current time at the millisecond precision of the JSON format, so reloading gives equal entries. */
    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MILLIS);
    }
}
