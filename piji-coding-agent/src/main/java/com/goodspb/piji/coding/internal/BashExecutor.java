package com.goodspb.piji.coding.internal;

import com.goodspb.piji.ai.CancellationToken;
import com.goodspb.piji.coding.BashResult;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.function.Consumer;

/**
 * Runs a command the user typed, without the model, a port of Pi's {@code executeBashWithOperations}: no
 * timeout, output streamed as text while it arrives, and the result truncated to its tail as the bash tool's
 * is, with all output saved to a temporary file when cut.
 */
public final class BashExecutor {

    private BashExecutor() {}

    /**
     * Runs a command and waits for it.
     *
     * @param shell the shell, run as {@code shell -c command}
     * @param command the command
     * @param cwd the working directory
     * @param cancel kills the command when cancelled
     * @param onOutput receives the output as text, in chunks, while the command runs
     * @return how it ended
     * @throws IOException if the shell cannot be started
     * @throws InterruptedException if the calling thread is interrupted while waiting
     */
    public static BashResult run(Path shell, String command, Path cwd, CancellationToken cancel,
            Consumer<String> onOutput) throws IOException, InterruptedException {
        var output = new OutputAccumulator("piji-bash");
        var chunks = new ChunkDecoder(onOutput);
        ShellRun.Outcome outcome = ShellRun.run(shell, command, cwd, null, cancel, (data, length) -> {
            output.append(data, length);
            chunks.accept(data, length);
        });
        output.finish();
        chunks.finish();
        OutputAccumulator.Snapshot snapshot = output.snapshot();
        Integer exitCode = outcome instanceof ShellRun.Outcome.Exited(int code) ? code : null;
        boolean truncated = snapshot.truncation().truncated();
        return new BashResult(snapshot.content(), exitCode, outcome instanceof ShellRun.Outcome.Aborted,
                truncated,
                truncated && snapshot.fullOutputPath() != null ? snapshot.fullOutputPath().toString() : null,
                truncated ? snapshot.fullOutputError() : null);
    }

    /** Decodes output chunks as UTF-8, holding back a character split between two chunks. */
    private static final class ChunkDecoder {
        private final Consumer<String> sink;
        private final CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);
        private ByteBuffer leftover = ByteBuffer.allocate(0);
        private boolean finished;

        ChunkDecoder(Consumer<String> sink) {
            this.sink = sink;
        }

        /** Output that arrives after the command ended, from processes it left running, is dropped. */
        synchronized void accept(byte[] data, int length) {
            if (finished) {
                return;
            }
            ByteBuffer input = ByteBuffer.allocate(leftover.remaining() + length);
            input.put(leftover).put(data, 0, length).flip();
            emit(input, false);
            leftover = ByteBuffer.allocate(input.remaining()).put(input).flip();
        }

        synchronized void finish() {
            finished = true;
            emit(leftover, true);
            leftover = ByteBuffer.allocate(0);
        }

        private void emit(ByteBuffer input, boolean endOfInput) {
            CharBuffer out = CharBuffer.allocate(Math.max(16, input.remaining() * 2));
            decoder.decode(input, out, endOfInput);
            if (endOfInput) {
                decoder.flush(out);
            }
            out.flip();
            if (out.hasRemaining()) {
                sink.accept(out.toString());
            }
        }
    }
}
