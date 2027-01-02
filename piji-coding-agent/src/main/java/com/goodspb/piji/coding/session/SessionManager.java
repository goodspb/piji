package com.goodspb.piji.coding.session;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.ai.UserContent;
import com.goodspb.piji.coding.CodingMessage;
import com.goodspb.piji.session.InMemorySessionStore;
import com.goodspb.piji.session.Session;
import com.goodspb.piji.session.SessionContext;
import com.goodspb.piji.session.SessionEntry;
import com.goodspb.piji.session.SessionException;
import com.goodspb.piji.session.SessionMessage;
import com.goodspb.piji.session.SessionStore;
import com.goodspb.piji.session.SessionTreeNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/**
 * A {@link Session} kept in a JSONL file, in Pi's session format.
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
    private Session session;

    private SessionManager(Path cwd, @Nullable Path sessionDir) {
        this.cwd = absolute(cwd);
        this.sessionDir = sessionDir == null ? null : sessionDir.toAbsolutePath().normalize();
        this.header = newHeader(now(), this.cwd, null);
        this.sessionFile = defaultFile(header);
        this.session = Session.open(store(header, sessionFile), header.id());
    }

    private SessionManager(SessionHeader header, Path cwd, Path sessionDir, Path file, SessionStore store) {
        this.cwd = absolute(cwd);
        this.sessionDir = sessionDir.toAbsolutePath().normalize();
        this.header = header;
        this.sessionFile = file;
        this.session = Session.open(store, header.id());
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
        return new SessionManager(cwd, sessionDir);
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
            SessionHeader header = newHeader(now(), absolute(cwd), null);
            return new SessionManager(header, cwd, sessionDir, path, SessionFileStore.create(path, header));
        }
        Loaded loaded = SessionFiles.load(path);
        if (loaded == null) {
            if (size(path) > 0) {
                throw new SessionException("Session file is not a valid piji session: " + path);
            }
            SessionHeader header = newHeader(now(), absolute(cwd), null);
            return new SessionManager(header, cwd, sessionDir, path, SessionFileStore.initialize(path, header));
        }
        SessionHeader header = loaded.header();
        if (header.version() < CURRENT_VERSION) {
            throw new SessionException("Session file " + path + " uses session format version " + header.version()
                    + "; piji reads version " + CURRENT_VERSION + ". Open it once with a current Pi to upgrade it.");
        }
        return new SessionManager(header, header.cwd().isEmpty() ? cwd : Path.of(header.cwd()), sessionDir, path,
                SessionFileStore.opened(path, loaded));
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
        return new SessionManager(cwd, null);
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
        SessionHeader next = newHeader(now(), cwd, parentSession);
        Path file = defaultFile(next);
        return replace(next, file, Session.open(store(next, file), next.id()));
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
     * Returns the conversation itself, such as for a {@link com.goodspb.piji.session.SessionAgent}. A
     * {@linkplain #newSession() new session} or {@linkplain #fork fork} replaces it with another one.
     *
     * @return the current session
     */
    public synchronized Session session() {
        return session;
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
     * @throws IllegalArgumentException for a summary message, or another message a session file cannot hold
     * @throws SessionException if the entry cannot be written; the session is then unchanged
     */
    public synchronized String appendMessage(AgentMessage message) {
        return session.appendMessage(message);
    }

    /**
     * Records a thinking level change.
     *
     * @param level the new level
     * @return the new entry's id
     */
    public synchronized String appendThinkingLevelChange(ThinkingLevel level) {
        return session.appendThinkingLevelChange(level);
    }

    /**
     * Records a model change.
     *
     * @param provider the provider name
     * @param modelId the model id
     * @return the new entry's id
     */
    public synchronized String appendModelChange(String provider, String modelId) {
        return session.appendModelChange(provider, modelId);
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
        return session.appendCompaction(summary, firstKeptEntryId, tokensBefore, systemMessage, details);
    }

    /**
     * Records application data that never reaches the model.
     *
     * @param customType identifies who wrote the entry
     * @param data the data, if any
     * @return the new entry's id
     */
    public synchronized String appendCustomEntry(String customType, @Nullable JsonNode data) {
        return session.appendCustomEntry(customType, data);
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
        return session.appendCustomMessageEntry(customType, content, display, details);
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
        return session.appendLabelChange(targetId, label);
    }

    // Branching

    /**
     * Moves the leaf to an earlier entry; the next append starts a new branch there.
     *
     * @param entryId the entry
     * @throws IllegalArgumentException if there is no such entry
     */
    public synchronized void branch(String entryId) {
        session.branch(entryId);
    }

    /** Moves the leaf before the first entry; the next append starts a new root. */
    public synchronized void resetLeaf() {
        session.resetLeaf();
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
        return session.branchWithSummary(entryId, summary);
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
        SessionHeader next = newHeader(now(), cwd, sessionFile == null ? null : sessionFile.toString());
        Path file = defaultFile(next);
        return replace(next, file, session.fork(entryId, store(next, file), next.id()));
    }

    // Reading

    /**
     * Returns the id of the leaf, the entry the next append attaches to.
     *
     * @return the leaf id, or {@code null} before the first entry
     */
    public synchronized @Nullable String leafId() {
        return session.leafId();
    }

    /**
     * Finds an entry.
     *
     * @param id the entry id
     * @return the entry, if there is one with that id
     */
    public synchronized Optional<SessionEntry> entry(String id) {
        return session.entry(id);
    }

    /**
     * Returns the entries whose parent is the given entry, in file order.
     *
     * @param parentId the parent id
     * @return the children
     */
    public synchronized List<SessionEntry> children(String parentId) {
        return session.children(parentId);
    }

    /**
     * Returns the current bookmark label of an entry.
     *
     * @param id the entry id
     * @return the label, if any
     */
    public synchronized Optional<String> label(String id) {
        return session.label(id);
    }

    /**
     * Returns every entry in file order, without the header.
     *
     * @return the entries
     */
    public synchronized List<SessionEntry> entries() {
        return session.entries();
    }

    /**
     * Returns the entries from the root down to the leaf, of every kind.
     *
     * @return the current branch
     */
    public synchronized List<SessionEntry> branchPath() {
        return session.branchPath();
    }

    /**
     * Returns the entries from the root down to an entry, of every kind.
     *
     * @param entryId the last entry
     * @return the branch, empty if there is no such entry
     */
    public synchronized List<SessionEntry> branchPath(String entryId) {
        return session.branchPath(entryId);
    }

    /**
     * Resolves the current branch into the transcript, thinking level and model to continue with.
     *
     * @return the context
     */
    public synchronized SessionContext buildContext() {
        return session.buildContext();
    }

    /**
     * Returns the entries as a tree. A well-formed session has one root; an entry whose parent is missing is
     * returned as another root. Children are ordered oldest first.
     *
     * @return the roots
     */
    public synchronized List<SessionTreeNode> tree() {
        return session.tree();
    }

    // Internals

    private @Nullable Path replace(SessionHeader newHeader, @Nullable Path newFile, Session newSession) {
        header = newHeader;
        sessionFile = newFile;
        session = newSession;
        return newFile;
    }

    private @Nullable Path defaultFile(SessionHeader of) {
        return sessionDir == null ? null : sessionDir.resolve(SessionFiles.fileName(of.timestamp(), of.id()));
    }

    private static SessionStore store(SessionHeader header, @Nullable Path file) {
        return file == null ? new InMemorySessionStore() : SessionFileStore.create(file, header);
    }

    private static SessionHeader newHeader(Instant now, String cwd, @Nullable String parentSession) {
        return new SessionHeader(CURRENT_VERSION, SessionIds.sessionId(now), now, cwd, parentSession);
    }

    private static String absolute(Path cwd) {
        return cwd.toAbsolutePath().normalize().toString();
    }

    /** The current time at the millisecond precision of the file, so reloading gives equal entries. */
    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MILLIS);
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
