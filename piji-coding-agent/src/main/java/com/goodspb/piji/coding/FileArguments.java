package com.goodspb.piji.coding;

import com.goodspb.piji.ai.ImageContent;
import com.goodspb.piji.coding.internal.FileSniffer;
import com.goodspb.piji.coding.internal.ToolPaths;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * Turns {@code @file} arguments into prompt text and image attachments, as Pi's {@code processFileArguments}:
 * a text file becomes {@code <file name="...">} with its content, an image becomes an attachment with an empty
 * {@code <file>} tag naming it, and empty files are skipped.
 */
public final class FileArguments {

    private FileArguments() {}

    /**
     * The processed files.
     *
     * @param text the {@code <file>} tags, each ending with a newline; empty when there are none
     * @param images the image attachments, in order
     */
    public record Processed(String text, List<ImageContent> images) {

        /** Copies the images. */
        public Processed {
            images = List.copyOf(images);
        }
    }

    /**
     * Reads the files. Paths may start with {@code ~} and resolve against the working directory.
     *
     * @param paths the file paths, without the {@code @}
     * @param cwd the working directory
     * @return the text and images
     * @throws IOException if a file is missing or cannot be read; the message names the file
     */
    public static Processed process(List<String> paths, Path cwd) throws IOException {
        var text = new StringBuilder();
        var images = new ArrayList<ImageContent>();
        for (String path : paths) {
            Path file = ToolPaths.resolve(path, cwd);
            if (!Files.exists(file)) {
                throw new IOException("File not found: " + file);
            }
            try {
                if (Files.size(file) == 0) {
                    continue;
                }
                String image = FileSniffer.sniff(file).imageMimeType();
                if (image != null) {
                    images.add(new ImageContent(image, Base64.getEncoder().encodeToString(Files.readAllBytes(file))));
                    text.append("<file name=\"").append(file).append("\"></file>\n");
                } else {
                    String content = Files.readString(file, StandardCharsets.UTF_8);
                    if (content.startsWith("\uFEFF")) {
                        content = content.substring(1);
                    }
                    text.append("<file name=\"").append(file).append("\">\n").append(content).append("\n</file>\n");
                }
            } catch (IOException e) {
                throw new IOException("Could not read file " + file + ": " + e.getMessage(), e);
            }
        }
        return new Processed(text.toString(), images);
    }
}
