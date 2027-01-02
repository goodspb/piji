package com.goodspb.piji.coding.session;

import com.goodspb.piji.session.SessionEntry;
import com.goodspb.piji.session.SessionException;
import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/** Reading, writing and finding session files. */
final class SessionFiles {

    private static final String EXTENSION = ".jsonl";

    private SessionFiles() {}

    /** Pi's file name: the ISO creation time with {@code :} and {@code .} as dashes, then the session id. */
    static String fileName(Instant created, String sessionId) {
        return SessionJson.iso(created).replaceAll("[:.]", "-") + "_" + sessionId + EXTENSION;
    }

    /**
     * Parses a whole file, skipping blank and malformed lines. Returns {@code null} if the first parsed line is
     * not a header. A last line without a newline gets one, so the next append starts on its own line.
     */
    static SessionManager.@Nullable Loaded load(Path file) {
        String text;
        try {
            text = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new SessionException("Failed to read " + file + ": " + e.getMessage(), e);
        }
        SessionHeader header = null;
        var entries = new ArrayList<SessionEntry>();
        for (String line : text.split("\n")) {
            JsonNode node = SessionJson.parse(line);
            if (node == null) {
                continue;
            }
            if (header == null) {
                header = SessionJson.header(node);
                if (header == null) {
                    return null;
                }
                continue;
            }
            CodingMessageJson.ENTRIES.decode(node).ifPresent(entries::add);
        }
        if (header == null) {
            return null;
        }
        if (!text.isEmpty() && !text.endsWith("\n")) {
            append(file, List.of(""));
        }
        return new SessionManager.Loaded(header, entries);
    }

    /** The most recently modified file in the directory whose first parsed line is a header. */
    static @Nullable Path mostRecent(Path dir) {
        List<Path> files = sessionFiles(dir);
        files.sort(Comparator.comparing(SessionFiles::modifiedTime).reversed());
        for (Path file : files) {
            if (readHeader(file) != null) {
                return file;
            }
        }
        return null;
    }

    static List<SessionInfo> list(Path dir) {
        var infos = new ArrayList<SessionInfo>();
        for (Path file : sessionFiles(dir)) {
            SessionInfo info = SessionInfos.read(file);
            if (info != null) {
                infos.add(info);
            }
        }
        infos.sort(Comparator.comparing(SessionInfo::modified).reversed());
        return infos;
    }

    static void append(Path file, List<String> lines) {
        try {
            Files.writeString(file, String.join("\n", lines) + "\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new SessionException("Failed to write " + file + ": " + e.getMessage(), e);
        }
    }

    /** Writes a file that must not exist yet. */
    static void writeNew(Path file, List<String> lines) {
        write(file, lines, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    }

    static void overwrite(Path file, List<String> lines) {
        write(file, lines, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
    }

    private static void write(Path file, List<String> lines, StandardOpenOption... options) {
        try {
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(file, String.join("\n", lines) + "\n", StandardCharsets.UTF_8, options);
        } catch (IOException e) {
            throw new SessionException("Failed to write " + file + ": " + e.getMessage(), e);
        }
    }

    private static @Nullable SessionHeader readHeader(Path file) {
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                JsonNode node = SessionJson.parse(line);
                if (node != null) {
                    return SessionJson.header(node);
                }
            }
            return null;
        } catch (IOException | RuntimeException e) {
            // Discovery is best effort: one unreadable file must not hide the others.
            return null;
        }
    }

    private static List<Path> sessionFiles(Path dir) {
        var files = new ArrayList<Path>();
        if (!Files.isDirectory(dir)) {
            return files;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*" + EXTENSION)) {
            for (Path file : stream) {
                if (Files.isRegularFile(file)) {
                    files.add(file);
                }
            }
        } catch (IOException e) {
            return new ArrayList<>();
        }
        // Newest file names first, as Pi lists them before sorting by activity.
        files.sort(Comparator.comparing((Path file) -> file.getFileName().toString()).reversed());
        return files;
    }

    private static FileTime modifiedTime(Path file) {
        try {
            return Files.getLastModifiedTime(file);
        } catch (IOException e) {
            return FileTime.fromMillis(0);
        }
    }
}
