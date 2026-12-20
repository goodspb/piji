package com.goodspb.piji.coding.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.goodspb.piji.coding.internal.Frontmatter.FrontmatterException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class FrontmatterTest {

    @Test
    void readsScalarsAndTheBody() {
        var parsed = Frontmatter.parse("\uFEFF---\r\nname: my-skill\r\ndescription: 'It''s here' # note\r\n"
                + "title: \"Tab\\tand \\\"quotes\\\"\"\r\ndisable-model-invocation: true\r\nurl: http://x.y/z\r\n"
                + "---\r\n\r\n# Body\r\ntext\r\n");

        assertThat(parsed.fields()).containsExactly(
                Map.entry("name", "my-skill"),
                Map.entry("description", "It's here"),
                Map.entry("title", "Tab\tand \"quotes\""),
                Map.entry("disable-model-invocation", true),
                Map.entry("url", "http://x.y/z"));
        assertThat(parsed.body()).isEqualTo("# Body\ntext");
        assertThat(parsed.isTrue("disable-model-invocation")).isTrue();
        assertThat(parsed.string("disable-model-invocation")).isNull();
    }

    @Test
    void usesTheYaml12CoreSchemaLikePi() {
        var parsed = Frontmatter.parse("---\nversion: 1.0\ncount: 3\nanswer: yes\nflag: False\nnothing: ~\n---\n");

        assertThat(parsed.fields()).containsEntry("version", 1.0).containsEntry("count", 3)
                .containsEntry("answer", "yes").containsEntry("flag", false).containsEntry("nothing", null);
        assertThat(parsed.string("version")).isNull();
    }

    @Test
    void blockScalarsAndNestedValues() {
        var parsed = Frontmatter.parse("""
                ---
                literal: |
                  first line
                    indented
                folded: >-
                  one
                  two
                metadata:
                  author: someone
                allowed-tools: [read, bash]
                ---
                body""");

        assertThat(parsed.string("literal")).isEqualTo("first line\n  indented\n");
        assertThat(parsed.string("folded")).isEqualTo("one two");
        assertThat(parsed.fields()).containsEntry("metadata", Map.of("author", "someone"))
                .containsEntry("allowed-tools", List.of("read", "bash"));
    }

    @Test
    void withoutFrontmatterTheWholeTextIsTheBody() {
        assertThat(Frontmatter.parse("# Title\n").fields()).isEmpty();
        assertThat(Frontmatter.parse("---\nname: x\nno end").body()).isEqualTo("---\nname: x\nno end");
        assertThat(Frontmatter.strip("---\n---\n  body  ")).isEqualTo("body");
        assertThat(Frontmatter.parse("---\njust text\n---\n").fields()).isEmpty();
    }

    @Test
    void invalidYamlNamesTheLine() {
        assertThatThrownBy(() -> Frontmatter.parse("---\nname: x\ndescription: [unclosed bracket\n---\n"))
                .isInstanceOf(FrontmatterException.class)
                .hasMessage("expected ',' or ']', but got <stream end> at line 2");
        assertThatThrownBy(() -> Frontmatter.parse("---\nname: x\nname: y\n---\n"))
                .isInstanceOf(FrontmatterException.class)
                .hasMessageContaining("name");
    }
}
