package com.goodspb.piji.agent;

import com.goodspb.piji.ai.CancellationToken;
import java.nio.file.Path;

/**
 * What a running tool can use besides its arguments.
 */
public interface ToolContext {

    /**
     * Returns the token that is cancelled when the run is aborted. Long-running tools should stop soon after.
     *
     * @return the cancellation token
     */
    CancellationToken cancel();

    /**
     * Streams a partial result, such as the output of a command so far. Calls after {@code execute} returned
     * are ignored.
     *
     * @param partial the result so far
     */
    void update(ToolResult partial);

    /**
     * Returns the directory relative paths are resolved against.
     *
     * @return the working directory
     */
    Path cwd();
}
