package com.goodspb.piji.cli;

import com.goodspb.piji.coding.session.SessionException;
import com.goodspb.piji.coding.session.SessionInfo;
import com.goodspb.piji.coding.session.SessionManager;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/** Picks the session manager from the command line, a port of Pi's {@code createSessionManager}. */
final class SessionSelection {

    private SessionSelection() {}

    /**
     * Opens the session the flags ask for, in Pi's order: {@code --no-session}, then {@code --session}, then
     * {@code --continue}, else a new session. {@code --list-models} needs no session. With {@code --resume}
     * this is a new session too, which interactive mode replaces with the one picked.
     *
     * @param args the command line
     * @param cwd the working directory
     * @param sessionDir the working directory's session directory
     * @return the session manager
     * @throws SessionException if the session cannot be found or opened
     */
    static SessionManager open(CliArgs args, Path cwd, Path sessionDir) {
        if (args.noSession() || args.listModels() != null) {
            return SessionManager.inMemory(cwd);
        }
        if (args.session() != null) {
            return SessionManager.open(resolve(args.session(), cwd, sessionDir), cwd, sessionDir);
        }
        if (args.continueSession() && !args.resume()) {
            return SessionManager.continueRecent(cwd, sessionDir);
        }
        return SessionManager.create(cwd, sessionDir);
    }

    /**
     * Pi's {@code resolveSessionPath}: an argument with a path separator or a {@code .jsonl} ending is a file;
     * otherwise an exact session id, then an id prefix, among the working directory's sessions.
     */
    static Path resolve(String argument, Path cwd, Path sessionDir) {
        if (argument.contains("/") || argument.contains("\\") || argument.endsWith(".jsonl")) {
            return cwd.resolve(argument).toAbsolutePath().normalize();
        }
        List<SessionInfo> sessions = SessionManager.list(sessionDir);
        Optional<SessionInfo> match = sessions.stream().filter(s -> s.id().equals(argument)).findFirst()
                .or(() -> sessions.stream().filter(s -> s.id().startsWith(argument)).findFirst());
        return match.map(SessionInfo::path)
                .orElseThrow(() -> new SessionException("No session found matching '" + argument + "'"));
    }
}
