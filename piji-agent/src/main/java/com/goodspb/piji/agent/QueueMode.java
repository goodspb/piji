package com.goodspb.piji.agent;

/**
 * How many queued steering or follow-up messages are taken at a time.
 */
public enum QueueMode {
    /** Take the oldest queued message; the rest wait for the next chance. */
    ONE_AT_A_TIME,
    /** Take every queued message at once. */
    ALL
}
