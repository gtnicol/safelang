package io.safelang;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.safelang.compiler.c.CBuildDriver;
import io.safelang.compiler.wasm.WasmPipeline;
import io.safelang.runtime.Capabilities;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Runs every program in {@code src/test/resources/conformance} on every target and compares its
 * output with the {@code .out} file beside it. A program the compiler rejects gives {@code
 * rejected:} and the message.
 *
 * <p>A target whose tool is missing is skipped, unless {@code SAFE_REQUIRE_TARGETS} is {@code
 * true}.
 */
class ConformanceTests {

  private static final Path PROGRAMS = Path.of("src/test/resources/conformance");

  @TempDir Path directory;

  private enum Target {
    INTERPRETER,
    VM,
    JVM,
    C,
    WASM
  }

  private static Stream<Arguments> cases() throws IOException {
    try (var files = Files.list(PROGRAMS)) {
      return files
          .map(file -> file.getFileName().toString())
          .filter(name -> name.endsWith(".safe"))
          .map(name -> name.substring(0, name.length() - ".safe".length()))
          .sorted()
          .toList()
          .stream()
          .flatMap(
              name -> Arrays.stream(Target.values()).map(target -> Arguments.of(target, name)));
    }
  }

  @ParameterizedTest(name = "{0} {1}")
  @MethodSource("cases")
  void testProgram(final Target target, final String name) throws Exception {
    require(target);
    final var source = Files.readString(PROGRAMS.resolve(name + ".safe"));
    final var expected = Files.readString(PROGRAMS.resolve(name + ".out")).stripTrailing();
    assertEquals(expected, outcome(target, source));
  }

  private static void require(final Target target) throws Exception {
    final var tool =
        switch (target) {
          case C -> CBuildDriver.resolveCompiler();
          case WASM -> "wasmtime";
          default -> null;
        };
    if (tool == null || "true".equals(System.getenv("SAFE_REQUIRE_TARGETS"))) return;
    try {
      final var process = new ProcessBuilder(tool, "--version").start();
      Assumptions.assumeTrue(process.waitFor() == 0, tool + " not available");
    } catch (final IOException exception) {
      Assumptions.abort(tool + " not available");
    }
  }

  private String outcome(final Target target, final String source) throws Exception {
    try {
      return switch (target) {
        case INTERPRETER -> TestHelper.run(source);
        case VM -> TestHelper.bytecode(source);
        case JVM -> TestHelper.jvm(source);
        case C -> c(source);
        case WASM -> wasm(source);
      };
    } catch (final SAFEException exception) {
      return "rejected: " + exception.getMessage();
    }
  }

  private String c(final String source) throws Exception {
    final var file = directory.resolve("program.safe").toString();
    final var binary =
        SafeRuntime.build(source, file, false, TestHelper.MODULES, Capabilities.all());
    final var process =
        new ProcessBuilder(binary.toAbsolutePath().toString()).redirectErrorStream(true).start();
    final var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    final var status = process.waitFor();
    return status == 0 ? output.stripTrailing() : "exit " + status + ": " + output;
  }

  private static String wasm(final String source) throws Exception {
    final var parsed = SafeRuntime.parse(source, "program.safe", false, TestHelper.MODULES);
    final var pipeline = new WasmPipeline(parsed.registry(), Capabilities.all());
    final var status =
        WasmPipeline.runWithStatus(
            pipeline.compile(parsed.program()), WasmPipeline.RunOptions.permissive());
    return status.exit() == 0
        ? status.output().stripTrailing()
        : "exit " + status.exit() + ": " + status.output();
  }
}
