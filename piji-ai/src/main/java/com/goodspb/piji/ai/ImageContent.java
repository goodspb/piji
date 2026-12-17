package com.goodspb.piji.ai;

/**
 * An image, embedded as base64 data.
 *
 * @param mimeType the media type, such as {@code image/png}
 * @param data the base64-encoded image bytes
 */
public record ImageContent(String mimeType, String data) implements UserContent {}
