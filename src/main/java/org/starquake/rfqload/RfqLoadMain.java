package org.starquake.rfqload;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Simulates all our clients asking for quotes: thousands of them over a few connections, as gateways would bring them.
 * It prints a line each second and a summary of each phase, and writes the figures to a file for a script. It is a
 * program on its own with its own Media Driver.
 *
 * <p>It shares the machine with what it measures, so it says how busy it was itself and how late it sent, and which of
 * the two gave way first.
 */
public final class RfqLoadMain {
    private RfqLoadMain() {
    }

    public static void main(String[] args) throws IOException, InterruptedException {
        System.exit(run(args));
    }

    /** @return the exit code */
    static int run(String... args) throws IOException, InterruptedException {
        LoadOptions options;
        try {
            options = LoadOptions.parse(args);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage() + "\n" + LoadOptions.USAGE);
            return 1;
        }
        // Opened first: better no run than a run whose figures cannot be kept.
        try (PrintStream file = options.out() == null ? null
                : new PrintStream(Files.newOutputStream(Path.of(options.out())), true, StandardCharsets.UTF_8);
             RfqLoad load = new RfqLoad(options)) {
            // On Ctrl-C or SIGTERM the JVM ends without leaving this block. What is open takes a lot of shared memory.
            Runtime.getRuntime().addShutdownHook(new Thread(load::close, "rfq-load-stop"));
            boolean right = load.run(result -> {
                System.out.println(result.summary());
                if (file != null) {
                    file.println(result.toJson());
                }
            }, System.out::println);
            return right ? 0 : 2;
        } catch (IllegalStateException | IllegalArgumentException e) {
            System.err.println(e.getMessage());
            return 1;
        }
    }
}
