package com.goodspb.piji.examples.chat;

import com.goodspb.piji.session.SessionEntry;
import com.goodspb.piji.session.SessionEntryCodec;
import com.goodspb.piji.session.SessionException;
import com.goodspb.piji.session.SessionStore;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Keeps each session in a file of its own, one entry per line. It shows what a {@link SessionStore} has to do; a
 * table with the primary key {@code (session_id, position)} does the same in a database, where the key rejects a
 * second writer.
 *
 * <p>Several processes may use the same directory, but each needs a single store for it.
 */
final class FileSessionStore implements SessionStore {

    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    private final Path directory;
    private final SessionEntryCodec codec = SessionEntryCodec.DEFAULT;

    /**
     * Creates the store.
     *
     * @param directory where the files go; created when first needed
     */
    FileSessionStore(Path directory) {
        this.directory = directory;
    }

    /**
     * Returns whether a session can have this id. Ids become file names, so they must not hold a path.
     *
     * @param sessionId the id
     * @return whether it has 1 to 64 letters, digits, dashes or underscores
     */
    static boolean isValidId(String sessionId) {
        return ID.matcher(sessionId).matches();
    }

    @Override
    public synchronized List<SessionEntry> load(String sessionId) {
        Path file = file(sessionId);
        try {
            return Files.exists(file) ? lines(Files.readAllBytes(file)).stream().map(codec::read).toList() : List.of();
        } catch (IOException e) {
            throw new SessionException("Cannot read " + file, e);
        }
    }

    @Override
    public synchronized void append(String sessionId, int position, List<SessionEntry> entries) {
        Path file = file(sessionId);
        // Encoded first, so an entry that cannot be stored leaves the file alone.
        String text = entries.stream().map(entry -> codec.write(entry) + "\n").collect(Collectors.joining());
        try {
            Files.createDirectories(directory);
            try (var channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.READ,
                    StandardOpenOption.WRITE)) {
                // Released when the channel closes.
                channel.lock();
                byte[] present = Files.readAllBytes(file);
                int count = lines(present).size();
                if (count != position) {
                    throw new SessionException("Chat " + sessionId + " was continued elsewhere: it has " + count
                            + " entries, not " + position);
                }
                write(channel, completeLength(present), text);
            }
        } catch (IOException e) {
            throw new SessionException("Cannot write " + file, e);
        }
    }

    /** Writes all of the text or, if that fails, takes back what was written. */
    private static void write(FileChannel channel, long end, String text) throws IOException {
        channel.truncate(end).position(end);
        ByteBuffer bytes = ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8));
        try {
            while (bytes.hasRemaining()) {
                channel.write(bytes);
            }
            channel.force(false);
        } catch (IOException e) {
            channel.truncate(end);
            throw e;
        }
    }

    private static List<String> lines(byte[] content) {
        return new String(content, 0, completeLength(content), StandardCharsets.UTF_8).lines().toList();
    }

    /** The length up to the last line break: a crash can leave half a line behind it, which was never stored. */
    private static int completeLength(byte[] content) {
        int end = content.length;
        while (end > 0 && content[end - 1] != '\n') {
            end--;
        }
        return end;
    }

    private Path file(String sessionId) {
        if (!isValidId(sessionId)) {
            throw new IllegalArgumentException("Invalid session id: " + sessionId);
        }
        return directory.resolve(sessionId + ".jsonl");
    }
}
