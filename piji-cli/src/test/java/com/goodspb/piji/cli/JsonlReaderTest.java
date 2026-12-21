package com.goodspb.piji.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class JsonlReaderTest {

    private static List<String> read(String input) throws IOException {
        var reader = new JsonlReader(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)));
        var lines = new ArrayList<String>();
        for (String line = reader.next(); line != null; line = reader.next()) {
            lines.add(line);
        }
        return lines;
    }

    @Test
    void recordsEndAtLineFeedsOnly() throws IOException {
        assertThat(read("{\"a\":1}\n{\"b\":\"x\u2028y\"}\r\n{\"c\":\"a\rb\"}\n"))
                .containsExactly("{\"a\":1}", "{\"b\":\"x\u2028y\"}", "{\"c\":\"a\rb\"}");
    }

    @Test
    void aLastRecordWithoutALineEndCounts() throws IOException {
        assertThat(read("{\"a\":1}\n{\"b\":\"中文\"}")).containsExactly("{\"a\":1}", "{\"b\":\"中文\"}");
        assertThat(read("")).isEmpty();
    }
}
