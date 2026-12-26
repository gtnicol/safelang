package io.safelang;

import io.safelang.compiler.c.CBuildDriver;
import io.safelang.compiler.wasm.WasmPipeline;
import io.safelang.runtime.Capabilities;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;

/** The five ways to run a program, for tests that must give the same result on each. */
enum Target {
  INTERPRETER,
  VM,
  JVM,
  C,
  WASM;

  /**
   * The output of a program, or "failed: " with its output and error. It can use files in the
   * directory.
   */
  String run(final Path directory, final String source) throws Exception {
    require();
    try {
      final var output =
          switch (this) {
            case INTERPRETER -> TestHelper.run(source);
            case VM -> TestHelper.bytecode(source);
            case JVM -> TestHelper.jvm(source);
            case C -> c(source);
            case WASM -> wasm(directory, source);
          };
      return output.stripTrailing();
    } catch (final RuntimeException exception) {
      final var printed = compareTo(JVM) <= 0 ? TestHelper.printed() : "";
      return "failed: " + printed + exception.getMessage();
    }
  }

  private void require() throws Exception {
    final var tool =
        switch (this) {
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

  private static String c(final String source) throws Exception {
    final var build = Files.createTempDirectory("safe_target_");
    try {
      final var file = build.resolve("program.safe").toString();
      final var binary =
          SafeRuntime.build(source, file, false, TestHelper.MODULES, Capabilities.all());
      final var process =
          new ProcessBuilder(binary.toAbsolutePath().toString()).redirectErrorStream(true).start();
      final var output =
          new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      return process.waitFor() == 0 ? output : "failed: " + output;
    } finally {
      try (var paths = Files.walk(build)) {
        for (final var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
      }
    }
  }

  private static String wasm(final Path directory, final String source) throws Exception {
    final var parsed = SafeRuntime.parse(source, "program.safe", false, TestHelper.MODULES);
    final var pipeline = new WasmPipeline(parsed.registry(), Capabilities.all());
    final var options =
        new WasmPipeline.RunOptions(List.of(), null, Map.of(), List.of(directory.toString(), "."));
    final var status = WasmPipeline.runWithStatus(pipeline.compile(parsed.program()), options);
    return status.exit() == 0 ? status.output() : "failed: " + status.output();
  }

  /** The output of a program in a process of its own, with {@code limits} as SAFE_LIMITS. */
  String run(final Path directory, final String limits, final String source) throws Exception {
    return run(directory, limits(limits), source);
  }

  /**
   * The output of a program in a process of its own that has {@code environment}. The program is
   * compiled without it.
   */
  String run(final Path directory, final Map<String, String> environment, final String source)
      throws Exception {
    return run(directory, directory, environment, source);
  }

  /** As above, with {@code opened} as the directory that a program on Wasm can use. */
  String run(
      final Path opened,
      final Path directory,
      final Map<String, String> environment,
      final String source)
      throws Exception {
    require();
    final var file = directory.resolve("program.safe");
    Files.writeString(file, source);
    if (this == WASM) {
      final var parsed = SafeRuntime.parse(source, "program.safe", false);
      final var artifact =
          new WasmPipeline(parsed.registry(), Capabilities.all()).compile(parsed.program());
      final var variables = new HashMap<>(environment);
      variables.put("OTHER", "y".repeat(20000));
      final var options =
          new WasmPipeline.RunOptions(List.of(), null, variables, List.of(opened.toString()));
      return WasmPipeline.runWithStatus(artifact, options).output().strip();
    }
    return output(environment, command(file, source));
  }

  /** Compiles a program that is in a file, and returns the command that runs it. */
  private List<String> command(final Path file, final String source) throws Exception {
    return switch (this) {
      case C ->
          List.of(
              SafeRuntime.build(source, file.toString(), false, List.of(), Capabilities.all())
                  .toAbsolutePath()
                  .toString());
      case VM -> {
        output("", java("bytecode", file.toString()));
        yield java("vm", file.resolveSibling("program.safeb").toString());
      }
      case JVM -> {
        output("", java("jvm", file.toString()));
        yield List.of(JAVA, SMALL, "-jar", file.resolveSibling("program.jar").toString());
      }
      default -> java("run", file.toString());
    };
  }

  /** The status with which a program ends, after its output. */
  String status(final Path directory, final String source) throws Exception {
    require();
    if (this == WASM) {
      final var parsed = SafeRuntime.parse(source, "program.safe", false);
      final var result =
          WasmPipeline.runWithStatus(
              new WasmPipeline(parsed.registry(), Capabilities.all()).compile(parsed.program()),
              WasmPipeline.RunOptions.permissive());
      return result.output() + " " + result.exit();
    }
    final var file = directory.resolve("program.safe");
    Files.writeString(file, source);
    final var process = new ProcessBuilder(command(file, source)).redirectErrorStream(true).start();
    final var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    return output.strip() + " " + process.waitFor();
  }

  /** The stack of a normal thread on Linux with x64. Programs must not depend on it. */
  private static final String SMALL = "-Xss1m";

  private static final String JAVA =
      Path.of(System.getProperty("java.home"), "bin/java").toString();

  /** The command that starts {@code SafeMain}. */
  private static List<String> java(final String... arguments) {
    return java(SafeMain.class, arguments);
  }

  static List<String> java(final Class<?> main, final String... arguments) {
    final var command =
        new ArrayList<>(
            List.of(JAVA, SMALL, "-cp", System.getProperty("java.class.path"), main.getName()));
    command.addAll(List.of(arguments));
    return command;
  }

  private static Map<String, String> limits(final String limits) {
    return limits.isEmpty() ? Map.of() : Map.of("SAFE_LIMITS", limits);
  }

  static String output(final String limits, final List<String> command) throws Exception {
    return output(limits(limits), command);
  }

  private static String output(final Map<String, String> environment, final List<String> command)
      throws Exception {
    final var builder = new ProcessBuilder(command).redirectErrorStream(true);
    builder.environment().putAll(environment);
    final var process = builder.start();
    final var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    process.waitFor();
    return output.strip();
  }
}
