package com.goodspb.piji.coding.session;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.ai.UserContent;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.coding.CodingMessage;
import com.goodspb.piji.coding.session.SessionEntry.BranchSummaryEntry;
import com.goodspb.piji.coding.session.SessionEntry.CompactionEntry;
import com.goodspb.piji.coding.session.SessionEntry.CustomEntry;
import com.goodspb.piji.coding.session.SessionEntry.CustomMessageEntry;
import com.goodspb.piji.coding.session.SessionEntry.LabelEntry;
import com.goodspb.piji.coding.session.SessionEntry.MessageEntry;
import com.goodspb.piji.coding.session.SessionEntry.ModelChangeEntry;
import com.goodspb.piji.coding.session.SessionEntry.ThinkingLevelChangeEntry;
import com.goodspb.piji.session.SessionMessage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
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
 * A conversation kept as an append-only tree of entries in a JSONL file, in Pi's session format.
 *
 * <p>Every entry names its parent. The leaf is the entry the next append attaches to; {@link #branch(String)}
 * moves it to an earlier entry, so new entries start a branch and nothing is rewritten. {@link #buildContext()}
 * follows the branch from the root to the leaf and replaces compacted history with its summary.
 *
 * <p>The file is created only once the session holds a user or assistant message, so starting and quitting
 * without chatting leaves nothing behind; after that every entry is appended as one line. There is no file
 * lock: one session file is used by one process at a time.
 */
public final class SessionManager {

    /** The session format version piji writes; it is Pi's current version. */
    public static final int CURRENT_VERSION = 3;

    private final String cwd;
    private final @Nullable Path sessionDir;

    private SessionHeader header;
    private @Nullable Path sessionFile;
    private boolean flushed;
    private final List<SessionEntry> entries = new ArrayList<>();
    private final Map<String, SessionEntry> byId = new LinkedHashMap<>();
    private final Map<String, LabelEntry> labels = new LinkedHashMap<>();
    private @Nullable String leafId;

    private SessionManager(Path cwd, @Nullable Path sessionDir) {
        this.cwd = cwd.toAbsolutePath().normalize().toString();
        this.sessionDir = sessionDir == null ? null : sessionDir.toAbsolutePath().normalize();
        this.header = newHeader(now(), null);
    }

    // Factories

    /**
     * Starts a new session stored in a directory. The file appears with the first user or assistant message.
     *
     * @param cwd the working directory recorded in the header
     * @param sessionDir the directory for this and later session files, usually {@link #defaultSessionDir}
     * @return the session
     */
    public static SessionManager create(Path cwd, Path sessionDir) {
        var manager = new SessionManager(cwd, sessionDir);
        manager.newSession();
        return manager;
    }

    /**
     * Opens a session file. A missing file becomes a new session written to that path; an empty file gets a
     * header right away.
     *
     * @param file the session file
     * @param cwd the working directory for a new session; an existing file keeps the one in its header
     * @param sessionDir the directory for later session files, such as forks
     * @return the session, with the leaf at the file's last entry
     * @throws SessionException if the file cannot be read, is not a session, or uses an older format
     */
    public static SessionManager open(Path file, Path cwd, Path sessionDir) {
        Path path = file.toAbsolutePath().normalize();
        if (!Files.exists(path)) {
            var manager = new SessionManager(cwd, sessionDir);
            manager.newSession();
            manager.sessionFile = path;
            return manager;
        }
        Loaded loaded = load(path);
        if (loaded == null) {
            if (size(path) > 0) {
                throw new SessionException("Session file is not a valid piji session: " + path);
            }
            var manager = new SessionManager(cwd, sessionDir);
            manager.newSession();
            manager.sessionFile = path;
            manager.rewriteFile();
            manager.flushed = true;
            return manager;
        }
        SessionHeader header = loaded.header();
        if (header.version() < CURRENT_VERSION) {
            throw new SessionException("Session file " + path + " uses session format version " + header.version()
                    + "; piji reads version " + CURRENT_VERSION + ". Open it once with a current Pi to upgrade it.");
        }
        var manager = new SessionManager(header.cwd().isEmpty() ? cwd : Path.of(header.cwd()), sessionDir);
        manager.header = header;
        manager.sessionFile = path;
        manager.flushed = true;
        manager.entries.addAll(loaded.entries());
        manager.rebuildIndex();
        return manager;
    }

    /**
     * Opens the most recently modified session in a directory, or starts a new one if there is none.
     *
     * @param cwd the working directory
     * @param sessionDir the session directory
     * @return the session
     */
    public static SessionManager continueRecent(Path cwd, Path sessionDir) {
        Path recent = SessionFiles.mostRecent(sessionDir);
        return recent == null ? create(cwd, sessionDir) : open(recent, cwd, sessionDir);
    }

    /**
     * Starts a session that is never written to disk.
     *
     * @param cwd the working directory recorded in the header
     * @return the session
     */
    public static SessionManager inMemory(Path cwd) {
        var manager = new SessionManager(cwd, null);
        manager.newSession();
        return manager;
    }

    /**
     * Lists the sessions in a directory, most recently active first. Files that are not sessions are skipped.
     *
     * @param sessionDir the session directory
     * @return the sessions
     */
    public static List<SessionInfo> list(Path sessionDir) {
        return SessionFiles.list(sessionDir);
    }

    /**
     * Returns Pi's default session directory for a working directory:
     * {@code <agentDir>/sessions/--<cwd with separators as dashes>--}.
     *
     * @param agentDir the agent directory, such as {@code ~/.piji}
     * @param cwd the working directory
     * @return the directory; it is created when the first session file is written
     */
    public static Path defaultSessionDir(Path agentDir, Path cwd) {
        String resolved = cwd.toAbsolutePath().normalize().toString();
        String safe = "--" + resolved.replaceFirst("^[/\\\\]", "").replaceAll("[/\\\\:]", "-") + "--";
        return agentDir.toAbsolutePath().normalize().resolve("sessions").resolve(safe);
    }

    // State

    /**
     * Starts over with a new, empty session in the same directory.
     *
     * @return the new session file, or {@code null} for an in-memory session
     */
    public synchronized @Nullable Path newSession() {
        return newSession(null);
    }

    /**
     * Starts over with a new, empty session in the same directory whose header names a parent session, as
     * Pi's {@code newSession({parentSession})} does when forking before the first message.
     *
     * @param parentSession the parent session file, or {@code null} for none
     * @return the new session file, or {@code null} for an in-memory session
     */
    public synchronized @Nullable Path newSession(@Nullable String parentSession) {
        Instant now = now();
        header = newHeader(now, parentSession);
        entries.clear();
        rebuildIndex();
        flushed = false;
        sessionFile = sessionDir == null ? null : sessionDir.resolve(SessionFiles.fileName(now, header.id()));
        return sessionFile;
    }

    /**
     * Returns the session header.
     *
     * @return the header
     */
    public synchronized SessionHeader header() {
        return header;
    }

    /**
     * Returns the session id.
     *
     * @return the id
     */
    public synchronized String sessionId() {
        return header.id();
    }

    /**
     * Returns the session file. It may not exist yet if the session has no user or assistant message.
     *
     * @return the file, or {@code null} for an in-memory session
     */
    public synchronized @Nullable Path sessionFile() {
        return sessionFile;
    }

    /**
     * Returns the working directory of the session.
     *
     * @return the absolute working directory
     */
    public String cwd() {
        return cwd;
    }

    /**
     * Returns whether the session is written to disk.
     *
     * @return {@code false} for an in-memory session
     */
    public boolean isPersisted() {
        return sessionDir != null;
    }

    // Appending

    /**
     * Appends a transcript message as a child of the leaf and moves the leaf to it. Compaction and branch
     * summaries have their own entries and cannot be appended this way.
     *
     * @param message a model message, a {@link SessionMessage.CustomMessage} or a
     *     {@link CodingMessage.BashExecution}
     * @return the new entry's id
     * @throws IllegalArgumentException for a summary message
     * @throws SessionException if the entry cannot be written; the session is then unchanged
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
        leafId = entryId;
        return append(id -> new BranchSummaryEntry(id, entryId, now(), fromId, summary));
    }

    /**
     * Turns the session into a new one holding only the branch from the root to an entry, with the labels of
     * the entries it keeps. The new header names the old file as its parent. As with a new session, the file
     * is written once the branch holds a user or assistant message.
     *
     * @param entryId the last entry to keep
     * @return the new session file, or {@code null} for an in-memory session
     * @throws IllegalArgumentException if there is no such entry
     */
    public synchronized @Nullable Path fork(String entryId) {
        requireEntry(entryId);
        Path previousFile = sessionFile;
        List<SessionEntry> kept = SessionForks.withoutLabels(SessionContexts.path(byId, entryId));
        var keptIds = new ArrayList<String>();
        kept.forEach(entry -> keptIds.add(entry.id()));
        var labelEntries = new ArrayList<SessionEntry>();
        String parent = kept.getLast().id();
        Set<String> used = new HashSet<>(keptIds);
        for (LabelEntry label : labels.values()) {
            if (keptIds.contains(label.targetId())) {
                String id = SessionIds.entryId(used);
                used.add(id);
                labelEntries.add(new LabelEntry(id, parent, label.timestamp(), label.targetId(), label.label()));
                parent = id;
            }
        }
        Instant now = now();
        header = newHeader(now, sessionDir != null && previousFile != null ? previousFile.toString() : null);
        entries.clear();
        entries.addAll(kept);
        entries.addAll(labelEntries);
        rebuildIndex();
        sessionFile = sessionDir == null ? null : sessionDir.resolve(SessionFiles.fileName(now, header.id()));
        flushed = false;
        if (sessionFile != null && hasConversation()) {
            rewriteFile();
            flushed = true;
        }
        return sessionFile;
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
     * Returns the entries whose parent is the given entry, in file order.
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
     * Returns every entry in file order, without the header.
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
        SessionEntry entry = create.apply(SessionIds.entryId(byId.keySet()));
        String previousLeaf = leafId;
        entries.add(entry);
        byId.put(entry.id(), entry);
        leafId = entry.id();
        try {
            persist(entry);
        } catch (SessionException e) {
            // An entry that was not written must not become the parent of later entries.
            entries.removeLast();
            byId.remove(entry.id());
            leafId = previousLeaf;
            throw e;
        }
        if (entry instanceof LabelEntry label) {
            applyLabel(label);
        }
        return entry.id();
    }

    private void persist(SessionEntry entry) {
        if (sessionFile == null) {
            return;
        }
        if (flushed) {
            SessionFiles.appendLine(sessionFile, SessionJson.line(SessionJson.encode(entry)));
        } else if (hasConversation()) {
            SessionFiles.writeNew(sessionFile, lines());
            flushed = true;
        }
    }

    private void rewriteFile() {
        if (sessionFile != null) {
            SessionFiles.overwrite(sessionFile, lines());
        }
    }

    private List<String> lines() {
        var lines = new ArrayList<String>(entries.size() + 1);
        lines.add(SessionJson.line(SessionJson.encode(header)));
        entries.forEach(entry -> lines.add(SessionJson.line(SessionJson.encode(entry))));
        return lines;
    }

    private boolean hasConversation() {
        for (SessionEntry entry : entries) {
            if (entry instanceof MessageEntry(var id, var parent, var time, LlmMessage(var message))
                    && (message instanceof UserMessage || message instanceof AssistantMessage)) {
                return true;
            }
        }
        return false;
    }

    private void rebuildIndex() {
        byId.clear();
        labels.clear();
        leafId = null;
        for (SessionEntry entry : entries) {
            byId.put(entry.id(), entry);
            leafId = entry.id();
            if (entry instanceof LabelEntry label) {
                applyLabel(label);
            }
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

    /** The current time at the millisecond precision of the file, so reloading gives equal entries. */
    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MILLIS);
    }

    private SessionHeader newHeader(Instant now, @Nullable String parentSession) {
        return new SessionHeader(CURRENT_VERSION, SessionIds.sessionId(now), now, cwd, parentSession);
    }

    private static @Nullable Loaded load(Path path) {
        return SessionFiles.load(path);
    }

    private static long size(Path path) {
        try {
            return Files.size(path);
        } catch (IOException e) {
            throw new SessionException("Failed to read " + path + ": " + e.getMessage(), e);
        }
    }

    /** A parsed session file. */
    record Loaded(SessionHeader header, List<SessionEntry> entries) {}
}
