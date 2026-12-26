package io.safelang;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Runs each line of the files in {@code src/test/resources/parity} as a program on every target.
 * The output and the message of an error must be the same everywhere. A line that the compiler
 * rejects fails the test, because it would compare nothing.
 *
 * <p>A line is {@code STATEMENTS} or {@code DECLARATIONS ## STATEMENTS}. The modules that it names
 * are imported, and {@code {dir}} is a new directory.
 */
class ParityTests {

  private static final Path PROGRAMS = Path.of("src/test/resources/parity");

  private static final Pattern MODULE = Pattern.compile("\\b([a-z0-9]+)[:.][a-zA-Z]");

  /** What a target adds to an error: the place in Java, and the trace of wasmtime. */
  private static final Pattern TRACE =
      Pattern.compile("at io\\.safelang.*|wasm (trap|backtrace)[\\s\\S]*");

  @TempDir Path directory;

  private static List<String> files() throws IOException {
    try (var files = Files.list(PROGRAMS)) {
      return files.map(file -> file.getFileName().toString()).sorted().toList();
    }
  }

  @ParameterizedTest
  @MethodSource("files")
  void testFile(final String file) throws Exception {
    final var lines = Files.readAllLines(PROGRAMS.resolve(file));
    final var threads = Math.max(2, Runtime.getRuntime().availableProcessors() / 2);
    try (var executor = Executors.newFixedThreadPool(threads, ParityTests::thread)) {
      final var tasks = new ArrayList<Callable<String>>();
      for (final var line : lines) tasks.add(() -> difference(line));
      final var differences = new ArrayList<String>();
      for (final var result : executor.invokeAll(tasks)) differences.add(result.get());
      assertEquals("", String.join("", differences));
    }
  }

  /** A thread whose stack is large enough for {@code Limits.depth} calls on the Java targets. */
  private static Thread thread(final Runnable task) {
    return new Thread(null, task, "parity", 64L << 20);
  }

  /** The results of the targets, or nothing if they are the same. */
  private String difference(final String line) throws Exception {
    try {
      SafeRuntime.parse(source(line), "parity.safe", false);
    } catch (final RuntimeException exception) {
      return line + "\n  rejected: " + exception.getMessage() + "\n";
    }
    final var results = new ArrayList<String>();
    final var directory = Files.createTempDirectory(this.directory, "line");
    for (final var target : Target.values()) {
      final var place = Files.createDirectory(directory.resolve("" + target.ordinal()));
      final var text = target.run(place, source(line).replace("{dir}", place.toString()));
      results.add(
          TRACE
              .matcher(
                  text.replace(place.toString(), "{dir}").replace("failed: failed: ", "failed: "))
              .replaceAll("")
              .strip());
    }
    if (results.stream().distinct().count() == 1) return "";
    return Stream.of(Target.values())
        .map(target -> "  " + target + ": " + results.get(target.ordinal()) + "\n")
        .collect(Collectors.joining("", line + "\n", ""));
  }

  private static String source(final String line) {
    final var parts = line.split("##", 2);
    final var modules = TestHelper.stdlibModules();
    final var imports =
        Stream.concat(
                Stream.of("io"),
                MODULE
                    .matcher(line)
                    .results()
                    .map(match -> match.group(1))
                    .filter(modules::contains))
            .distinct()
            .filter(module -> !line.contains("import " + module))
            .map(module -> "import " + module + ";\n")
            .collect(Collectors.joining());
    return "program parity;\n"
        + imports
        + (parts.length > 1 ? parts[0] : "")
        + "\n"
        + parts[parts.length - 1]
        + "\n";
  }
}
