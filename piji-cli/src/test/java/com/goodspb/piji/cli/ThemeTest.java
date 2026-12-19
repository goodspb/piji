package com.goodspb.piji.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Map;
import java.util.function.UnaryOperator;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ThemeTest {

    private static Theme themeFor(String type, @Nullable String noColor) throws Exception {
        Map<String, String> env = noColor == null ? Map.of() : Map.of("NO_COLOR", noColor);
        UnaryOperator<@Nullable String> lookup = env::get;
        try (Terminal terminal = TerminalBuilder.builder().system(false).type(type)
                .streams(new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream()).build()) {
            return Theme.of(terminal, lookup);
        }
    }

    @ParameterizedTest
    @CsvSource(nullValues = "null", value = {
        "xterm-256color, null, true",
        "xterm-256color, '', true",
        "xterm-256color, 1, false",
        "dumb, null, false",
        "dumb-color, null, false",
    })
    void colorIsOnUnlessTheTerminalIsDumbOrNoColorIsSet(String type, @Nullable String noColor, boolean color)
            throws Exception {
        assertThat(themeFor(type, noColor).color()).isEqualTo(color);
    }

    @Test
    void plainReturnsTextAsIsAndEmptyTextGetsNoEscapes() {
        assertThat(Theme.PLAIN.heading(Theme.PLAIN.bold("x"))).isEqualTo("x");
        assertThat(Theme.ANSI.error("")).isEmpty();
    }

    @Test
    void anInnerStyleDoesNotEndTheOuterOne() {
        assertThat(Theme.ANSI.bold("a" + Theme.ANSI.bold("b") + "c"))
                .isEqualTo("\u001b[1ma\u001b[1mb\u001b[22m\u001b[1mc\u001b[22m");
        assertThat(Theme.ANSI.thinking("t")).isEqualTo("\u001b[3m\u001b[90mt\u001b[39m\u001b[23m");
    }
}
