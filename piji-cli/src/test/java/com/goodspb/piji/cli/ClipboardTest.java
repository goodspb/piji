package com.goodspb.piji.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ClipboardTest {

    private final List<String> ran = new ArrayList<>();
    private final List<String> sent = new ArrayList<>();

    private Clipboard clipboard(String os, Map<String, String> env, Set<String> working) {
        return new Clipboard(os, env::get, (command, input) -> {
            ran.add(String.join(" ", command));
            return working.contains(command.getFirst());
        }, sent::add);
    }

    private static String osc52(String text) {
        return "\u001b]52;c;" + Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8))
                + "\u0007";
    }

    @Test
    void macOsUsesPbcopyAndWindowsClip() throws Exception {
        clipboard("Mac OS X", Map.of(), Set.of("pbcopy")).copy("hi");
        clipboard("Windows 11", Map.of(), Set.of("clip")).copy("hi");

        assertThat(ran).containsExactly("pbcopy", "clip");
        assertThat(sent).isEmpty();
    }

    @Test
    void linuxTriesTheDisplaysToolsInPisOrder() throws Exception {
        clipboard("Linux", Map.of("WAYLAND_DISPLAY", "w", "DISPLAY", ":0"), Set.of("xsel")).copy("hi");

        assertThat(ran).containsExactly("wl-copy -t text/plain", "xclip -selection clipboard",
                "xsel --clipboard --input");
        assertThat(sent).isEmpty();
    }

    @Test
    void aHeadlessLinuxSessionFallsBackToOsc52AndARemoteOneAlwaysSendsIt() throws Exception {
        clipboard("Linux", Map.of(), Set.of()).copy("héllo");
        clipboard("Mac OS X", Map.of("SSH_CONNECTION", "1 2 3 4"), Set.of("pbcopy")).copy("x");

        assertThat(sent).containsExactly(osc52("héllo"), osc52("x"));
        assertThat(ran).containsExactly("pbcopy");
    }

    @Test
    void failuresSayWhatToInstall() {
        assertThatThrownBy(() -> clipboard("Linux", Map.of("DISPLAY", ":0"), Set.of()).copy("x"))
                .hasMessage("Clipboard unavailable: install `xclip` or `xsel`, or check X11 access");
        assertThatThrownBy(() -> clipboard("Linux", Map.of("WAYLAND_DISPLAY", "w"), Set.of()).copy("x"))
                .hasMessageContaining("wl-clipboard");
        assertThatThrownBy(() -> clipboard("Mac OS X", Map.of(), Set.of()).copy("x"))
                .hasMessage("Clipboard unavailable");
        assertThatThrownBy(() -> clipboard("Linux", Map.of(), Set.of()).copy("x".repeat(80_000)))
                .hasMessage("Clipboard unavailable: text exceeds the OSC 52 size limit");
        assertThat(sent).isEmpty();
    }
}
