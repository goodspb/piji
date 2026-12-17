package com.goodspb.piji.ai;

/**
 * How much reasoning to request from models that support it. Providers map each level to their own
 * setting; levels a model does not support are mapped to the nearest one it does.
 */
public enum ThinkingLevel {
    /** No reasoning. */
    OFF,
    /** The smallest reasoning budget. */
    MINIMAL,
    /** A low reasoning budget. */
    LOW,
    /** A medium reasoning budget. */
    MEDIUM,
    /** A high reasoning budget. */
    HIGH,
    /** An extra high reasoning budget, for selected models. */
    XHIGH,
    /** The largest reasoning budget, for selected models. */
    MAX
}
