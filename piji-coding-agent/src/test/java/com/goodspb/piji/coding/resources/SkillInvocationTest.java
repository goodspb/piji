package com.goodspb.piji.coding.resources;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SkillInvocationTest {

    @TempDir
    Path root;

    private Skill skill(String content) throws Exception {
        Path file = root.resolve("haiku/SKILL.md");
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
        return new Skill("haiku", "Write a haiku.", file, file.getParent(), ResourceSource.PROJECT, false);
    }

    @Test
    void expandsTheSkillBodyAndAppendsTheRequestAsPiDoes() throws Exception {
        Skill haiku = skill("---\nname: haiku\ndescription: Write a haiku.\n---\n\nThree lines.\n");

        String expanded = SkillInvocation.expand("/skill:haiku   about Java  ", List.of(haiku));

        assertThat(expanded).isEqualTo("<skill name=\"haiku\" location=\"" + haiku.filePath() + "\">\n"
                + "References are relative to " + haiku.baseDir() + ".\n\nThree lines.\n</skill>\n\nabout Java");
        assertThat(SkillInvocation.expand("/skill:haiku", List.of(haiku)))
                .endsWith("Three lines.\n</skill>");
    }

    @Test
    void otherTextAndUnknownSkillsPassThrough() throws Exception {
        Skill haiku = skill("---\ndescription: x\n---\nBody");

        assertThat(SkillInvocation.expand("write a haiku", List.of(haiku))).isEqualTo("write a haiku");
        assertThat(SkillInvocation.expand("/skill:nope do it", List.of(haiku))).isEqualTo("/skill:nope do it");
        assertThat(SkillInvocation.expand(" /skill:haiku", List.of(haiku))).isEqualTo(" /skill:haiku");
    }

    @Test
    void anUnreadableSkillFileIsAnError() throws Exception {
        Skill haiku = skill("---\ndescription: [oops\n---\n");

        assertThatThrownBy(() -> SkillInvocation.expand("/skill:haiku", List.of(haiku)))
                .isInstanceOf(UncheckedIOException.class)
                .hasMessageStartingWith("Could not read skill " + haiku.filePath() + ": ");
        Files.delete(haiku.filePath());
        assertThatThrownBy(() -> SkillInvocation.expand("/skill:haiku", List.of(haiku)))
                .isInstanceOf(UncheckedIOException.class);
    }

    @Test
    void parsesAnExpandedMessageBack() throws Exception {
        Skill haiku = skill("---\ndescription: x\n---\nLine one.\n\nLine two.");

        assertThat(SkillInvocation.parse(SkillInvocation.expand("/skill:haiku about\nJava", List.of(haiku))))
                .contains(new SkillInvocation("haiku", haiku.filePath().toString(),
                        "References are relative to " + haiku.baseDir() + ".\n\nLine one.\n\nLine two.",
                        "about\nJava"));
        assertThat(SkillInvocation.parse(SkillInvocation.expand("/skill:haiku", List.of(haiku))))
                .get().extracting(SkillInvocation::userMessage).isNull();
        assertThat(SkillInvocation.parse("plain text")).isEmpty();
    }
}
