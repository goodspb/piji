package com.goodspb.piji.ai.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.ai.internal.SseReader.SseEvent;
import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class SseReaderTest {

    private static List<SseEvent> readAll(InputStream input) throws IOException {
        var events = new ArrayList<SseEvent>();
        try (var reader = new SseReader(input)) {
            SseEvent event;
            while ((event = reader.next()) != null) {
                events.add(event);
            }
        }
        return events;
    }

    private static List<SseEvent> readAll(String text) throws IOException {
        return readAll(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void readsEventAndData() throws IOException {
        assertThat(readAll("event: message_start\ndata: {\"a\":1}\n\nevent: ping\ndata: {}\n\n"))
                .containsExactly(new SseEvent("message_start", "{\"a\":1}"), new SseEvent("ping", "{}"));
    }

    @Test
    void joinsMultipleDataLines() throws IOException {
        assertThat(readAll("data: one\ndata: two\ndata:three\n\n")).containsExactly(new SseEvent(null, "one\ntwo\nthree"));
    }

    @Test
    void handlesCrLfAndBareCr() throws IOException {
        assertThat(readAll("data: a\r\n\r\ndata: b\r\rdata: c\n\n"))
                .containsExactly(new SseEvent(null, "a"), new SseEvent(null, "b"), new SseEvent(null, "c"));
    }

    @Test
    void skipsCommentsAndUnknownFields() throws IOException {
        assertThat(readAll(": keep-alive\nid: 7\nretry: 100\ndata: x\n\n: another\n\n"))
                .containsExactly(new SseEvent(null, "x"));
    }

    @Test
    void removesOnlyOneLeadingSpace() throws IOException {
        assertThat(readAll("data:  two spaces\n\n")).containsExactly(new SseEvent(null, " two spaces"));
    }

    @Test
    void fieldWithoutColonHasEmptyValue() throws IOException {
        assertThat(readAll("event: done\ndata\n\n")).containsExactly(new SseEvent("done", ""));
    }

    @Test
    void eventWithoutDataIsKept() throws IOException {
        assertThat(readAll("event: close\n\n")).containsExactly(new SseEvent("close", ""));
    }

    @Test
    void lastEventWithoutBlankLineIsReturned() throws IOException {
        assertThat(readAll("data: first\n\ndata: [DONE]"))
                .containsExactly(new SseEvent(null, "first"), new SseEvent(null, "[DONE]"));
    }

    @Test
    void stripsByteOrderMark() throws IOException {
        assertThat(readAll("﻿data: x\n\n")).containsExactly(new SseEvent(null, "x"));
    }

    @Test
    void emptyStreamHasNoEvents() throws IOException {
        assertThat(readAll("")).isEmpty();
        assertThat(readAll("\n\n: only a comment\n\n")).isEmpty();
    }

    @Test
    void survivesOneByteReadsAcrossMultiByteCharactersAndCrLf() throws IOException {
        byte[] bytes = "data: 你好 👋\r\n\r\ndata: ok\r\n\r\n".getBytes(StandardCharsets.UTF_8);

        assertThat(readAll(new OneByteAtATime(new ByteArrayInputStream(bytes))))
                .containsExactly(new SseEvent(null, "你好 👋"), new SseEvent(null, "ok"));
    }

    /** Hands out at most one byte per read, like a slow network. */
    private static final class OneByteAtATime extends FilterInputStream {
        OneByteAtATime(InputStream in) {
            super(in);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            return super.read(b, off, Math.min(1, len));
        }
    }
}
