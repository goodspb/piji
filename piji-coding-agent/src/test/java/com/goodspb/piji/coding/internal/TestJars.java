package com.goodspb.piji.coding.internal;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

/**
 * Builds extension jars for tests. The classes are compiled with the JDK's {@code javac} into a directory of
 * their own, so they are only reachable through the jar, as an installed extension's are.
 */
final class TestJars {

    /** The service file an extension jar declares its extensions in. */
    static final String SERVICES = "META-INF/services/com.goodspb.piji.coding.extension.PijiExtension";

    /**
     * An extension named greeter with the commands {@code /hello} (notifies), {@code /new} (shadowed by the
     * built-in) and {@code /ask} (sends its arguments to the model).
     */
    static final String GREETER = """
            package demo;

            import com.goodspb.piji.coding.extension.ExtensionApi;
            import com.goodspb.piji.coding.extension.PijiExtension;

            public final class Greeter implements PijiExtension {
                @Override
                public void register(ExtensionApi api) {
                    api.registerCommand("hello", "Say hello", (args, ctx) -> ctx.notify("hello " + args));
                    api.registerCommand("new", "Shadowed by the built-in", (args, ctx) -> ctx.notify("never"));
                    api.registerCommand("ask", "Ask the model", (args, ctx) -> ctx.sendUserMessage(args));
                }

                @Override
                public String name() {
                    return "greeter";
                }
            }
            """;

    private TestJars() {}

    /**
     * Compiles the greeter and writes a jar that declares it.
     *
     * @param dir a scratch directory
     * @param jar the jar to write
     * @return the jar
     */
    static Path greeter(Path dir, Path jar) throws IOException, InterruptedException {
        return extension(dir, jar, "demo.Greeter", GREETER);
    }

    /**
     * Compiles one class and writes a jar holding it and a service file that names it.
     *
     * @param dir a scratch directory
     * @param jar the jar to write
     * @param className the class's binary name
     * @param source its source
     * @return the jar
     */
    static Path extension(Path dir, Path jar, String className, String source)
            throws IOException, InterruptedException {
        Path sources = Files.createTempDirectory(dir, "src");
        Path classes = Files.createTempDirectory(dir, "classes");
        Path file = sources.resolve(className.replace('.', '/') + ".java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, source);
        compile(file, classes);
        var entries = new LinkedHashMap<String, byte[]>();
        entries.put(SERVICES, (className + "\n").getBytes(StandardCharsets.UTF_8));
        try (Stream<Path> files = Files.walk(classes)) {
            for (Path path : files.filter(Files::isRegularFile).toList()) {
                entries.put(classes.relativize(path).toString().replace(File.separatorChar, '/'),
                        Files.readAllBytes(path));
            }
        }
        return jar(jar, entries);
    }

    /**
     * Writes a jar.
     *
     * @param jar the jar to write
     * @param entries its entries, by name
     * @return the jar
     */
    static Path jar(Path jar, Map<String, byte[]> entries) throws IOException {
        Files.createDirectories(jar.getParent());
        try (OutputStream file = Files.newOutputStream(jar); var out = new JarOutputStream(file)) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                out.putNextEntry(new JarEntry(entry.getKey()));
                out.write(entry.getValue());
                out.closeEntry();
            }
        }
        return jar;
    }

    /** Runs javac against piji's classes, which the test JVM has on its class or module path. */
    private static void compile(Path source, Path classes) throws IOException, InterruptedException {
        var classPath = new ArrayList<String>();
        for (String property : List.of("java.class.path", "jdk.module.path")) {
            String value = System.getProperty(property);
            if (value != null && !value.isEmpty()) {
                classPath.add(value);
            }
        }
        Path javac = Path.of(System.getProperty("java.home"), "bin", "javac");
        Process process = new ProcessBuilder(javac.toString(), "--release", "21", "-proc:none", "-d",
                classes.toString(), "-cp", String.join(File.pathSeparator, classPath), source.toString())
                .redirectErrorStream(true)
                .start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (process.waitFor() != 0) {
            throw new IOException("javac failed: " + output);
        }
    }
}
