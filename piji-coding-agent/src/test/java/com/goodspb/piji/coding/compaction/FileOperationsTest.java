package com.goodspb.piji.coding.compaction;

import static com.goodspb.piji.coding.compaction.Messages.call;
import static com.goodspb.piji.coding.compaction.Messages.toolCalls;
import static com.goodspb.piji.coding.compaction.Messages.user;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.JsonNodeFactory;

class FileOperationsTest {

    @Test
    void collectsReadAndModifiedFilesSorted() {
        var files = FileOperations.of(List.of(
                user("hi"),
                toolCalls(call("1", "read", "b.txt"), call("2", "read", "a.txt")),
                toolCalls(call("3", "edit", "c.txt"), call("4", "write", "a.txt"), call("5", "bash", "x"))), null);
        assertThat(files.readFiles()).containsExactly("b.txt");
        assertThat(files.modifiedFiles()).containsExactly("a.txt", "c.txt");
    }

    @Test
    void carriesOnThePreviousCompactionsFiles() {
        var previous = FileOperations.of(List.of(toolCalls(call("1", "read", "old.txt"),
                call("2", "edit", "changed.txt"))), null).details();
        var files = FileOperations.of(List.of(toolCalls(call("3", "read", "new.txt"),
                call("4", "write", "old.txt"))), previous);
        assertThat(files.readFiles()).containsExactly("new.txt");
        assertThat(files.modifiedFiles()).containsExactly("changed.txt", "old.txt");
    }

    @Test
    void ignoresMalformedDetails() {
        var details = JsonNodeFactory.instance.objectNode().put("readFiles", "not a list");
        assertThat(FileOperations.of(List.of(), details)).isEqualTo(FileOperations.NONE);
    }

    @Test
    void formatsAsTaggedLists() {
        assertThat(FileOperations.NONE.format()).isEmpty();
        var files = new FileOperations(List.of("a"), List.of("b", "c"));
        assertThat(files.format()).isEqualTo(
                "\n\n<read-files>\na\n</read-files>\n\n<modified-files>\nb\nc\n</modified-files>");
        assertThat(new FileOperations(List.of(), List.of("b")).format())
                .isEqualTo("\n\n<modified-files>\nb\n</modified-files>");
    }
}
