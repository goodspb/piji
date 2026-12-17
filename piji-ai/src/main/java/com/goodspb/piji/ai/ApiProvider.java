package com.goodspb.piji.ai;

/**
 * Talks to models over one {@link Api}.
 *
 * <p>Contract: {@link #stream(Model, Context, StreamOptions)} returns at once and never throws for request,
 * network or model failures. Those end the returned stream with an {@link AssistantEvent.Error} whose
 * message has {@link StopReason#ERROR} or {@link StopReason#ABORTED} and an error message. Implementations
 * usually create an {@link AssistantStream}, start the request on a virtual thread, and return the stream.
 */
public interface ApiProvider {

    /**
     * Returns the API this provider speaks.
     *
     * @return the API
     */
    Api api();

    /**
     * Starts a streamed request.
     *
     * @param model the model to call; its {@link Model#api()} is this provider's API
     * @param context the transcript to send
     * @param options per-request options
     * @return the event stream of the response
     */
    AssistantEventStream stream(Model model, Context context, StreamOptions options);
}
