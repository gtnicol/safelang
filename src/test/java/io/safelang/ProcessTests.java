package io.safelang;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.safelang.compiler.c.CBuildDriver;
import io.safelang.runtime.Capabilities;
import io.safelang.runtime.Limits;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** The builtin {@code system:exec} of a native program, compared with the interpreter. */
class ProcessTests {

  @TempDir Path directory;

  private record Outcome(String output, double seconds) {}

  @BeforeAll
  static void setup() throws Exception {
    try {
      final var process = new ProcessBuilder(CBuildDriver.resolveCompiler(), "--version").start();
      Assumptions.assumeTrue(process.waitFor() == 0, "C compiler not available");
    } catch (final IOException exception) {
      Assumptions.abort("C compiler not available");
    }
  }

  private static String program(final String... command) {
    final var words = new StringBuilder();
    for (final var word : command) {
      if (!words.isEmpty()) words.append(", ");
      final var text = word.replace("\\", "\\\\").replace("\"", "\\\"");
      words.append('"').append(text.replace("\0", "\\u0000")).append('"');
    }
    return "program test;\nimport io;\nimport system;\nio:println(system:exec([" + words + "]));\n";
  }

  private Path build(final String source) {
    final var file = directory.resolve("program.safe").toString();
    return SafeRuntime.build(source, file, false, List.of(), Capabilities.all());
  }

  private static Outcome execute(final Path binary) throws Exception {
    return execute(binary, "");
  }

  private static Outcome execute(final Path binary, final String limits) throws Exception {
    final var start = System.nanoTime();
    final var builder =
        new ProcessBuilder(binary.toAbsolutePath().toString()).redirectErrorStream(true);
    builder.environment().put("SAFE_LIMITS", limits);
    final var process = builder.start();
    // The input of the program. A command that it starts must not see it.
    try (var input = process.getOutputStream()) {
      input.write("secret\n".getBytes(StandardCharsets.UTF_8));
      input.flush();
      final var output =
          new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      process.waitFor(20, TimeUnit.SECONDS);
      return new Outcome(output.stripTrailing(), (System.nanoTime() - start) / 1e9);
    }
  }

  private void parity(final String... command) throws Exception {
    final var source = program(command);
    assertEquals(TestHelper.run(source), execute(build(source)).output());
  }

  @Test
  void testResults() throws Exception {
    parity("echo", "hello");
    parity("sh", "-c", "echo out; echo err 1>&2; exit 3");
    parity("sh", "-c", "kill -9 $$");
    parity("sh", "-c", "kill -15 $$");
  }

  /** The reason after this text depends on the Java version. */
  @Test
  void testMissingCommand() throws Exception {
    final var source = program("nonexistent-command");
    final var text =
        "RunResult.Err(Cannot run command: Cannot run program \"nonexistent-command\": ";
    assertTrue(TestHelper.run(source).startsWith(text));
    assertTrue(execute(build(source)).output().startsWith(text));
  }

  @Test
  void testZeroBytes() throws Exception {
    parity("echo", "a\0b");
    parity("echo\0x", "a");
  }

  @Test
  void testInput() throws Exception {
    parity("cat");
    parity("sh", "-c", "read line; echo \"got:$line\"");
  }

  @Test
  void testBackground() throws Exception {
    final var outcome = execute(build(program("sh", "-c", "sleep 9 & echo done")));
    assertEquals("RunResult.Ok(Output { exit: 0, stdout: done\n, stderr:  })", outcome.output());
    assertTrue(outcome.seconds() < 6, outcome.toString());
  }

  /** A background child that keeps writing does not hold the call. It ends when nobody reads. */
  @Test
  void testBusyBackground() throws Exception {
    final var outcome = execute(build(program("sh", "-c", "yes & echo done")));
    assertTrue(outcome.output().startsWith("RunResult.Ok("), outcome.toString());
    assertTrue(outcome.seconds() < 6, outcome.toString());
  }

  /** All output that was written before the command ended is returned. */
  @Test
  void testLargeOutput() throws Exception {
    final var source =
        """
        program test;
        import io;
        import std;
        import system;
        io:println(case system:exec(["sh", "-c", "head -c 3000000 /dev/zero | tr '\\\\0' x"]) of {
            Ok(output): std:len(output.stdout);
            Err(message): 0;
        });
        """;
    assertEquals("3000000", execute(build(source)).output());
  }

  private void expires(final String... command) throws Exception {
    final var outcome = execute(build(program(command)), "execTimeout=1");
    assertEquals("RunResult.Err(command timed out after 1s)", outcome.output());
    assertTrue(outcome.seconds() < 6, outcome.toString());
  }

  @Test
  void testTimeout() throws Exception {
    expires("sleep", "9");
  }

  /** The limit also holds for a command that no longer has an output. */
  @Test
  void testTimeoutClosedOutput() throws Exception {
    expires("sh", "-c", "exec 1>&- 2>&-; sleep 9");
  }

  @Test
  void testTimeoutStopsChildren() throws Exception {
    final var mark = directory.resolve("mark");
    final var outside = new ProcessBuilder("sleep", "30").start();
    try {
      expires("sh", "-c", "(sleep 3; touch " + mark + ") & sleep 9");
      Thread.sleep(3000);
      assertFalse(Files.exists(mark), "a child of the command still runs");
      assertTrue(outside.isAlive(), "a process outside the command was stopped");
    } finally {
      outside.destroyForcibly();
    }
  }

  @Test
  void testOutputLimit() throws Exception {
    final var source = program("sh", "-c", "yes | head -c 1025");
    final var text = "RunResult.Err(command output exceeds 1024 bytes)";
    assertEquals(text, execute(build(source), "execOutput=1024").output());
    assertEquals(text, Limits.parse("execOutput=1024").run(() -> TestHelper.run(source)));
    assertTrue(execute(build(source), "execOutput=1025").output().startsWith("RunResult.Ok("));
  }

  @Test
  void testManyCalls() throws Exception {
    final var source =
        """
        program test;
        import io;
        import system;
        int run(int times) {
            int good = 0;
            for i in 1..times {
                good = good + (case system:exec(["true"]) of { Ok(output): 1; Err(message): 0; });
                good = good + (case system:exec(["nonexistent"]) of { Ok(output): 0; Err(message): 1; });
            }
            return good;
        }
        io:println(run(500));
        io:println(system:exec(["sh", "-c", "ps -o stat= -o ppid= | awk -v p=$PPID '$1 ~ /Z/ && $2 == p' | wc -l | tr -d ' '"]));
        """;
    assertEquals(
        "1000\nRunResult.Ok(Output { exit: 0, stdout: 0\n, stderr:  })",
        execute(build(source)).output());
  }

  /** A program that calls {@code exit} ends at once, with the status that it gives. */
  @ParameterizedTest
  @EnumSource
  void testExit(final Target target) throws Exception {
    // wasmtime permits only a status up to 125.
    final var codes = target == Target.WASM ? List.of(0, 3, 300) : List.of(0, 3, 300, -1);
    for (final var code : codes) {
      final var source =
          """
          program test;
          import io;
          import std;
          int stop(int code) { std:exit(code); return code; }
          fn(int) -> int call = fn(x) -> stop(x);
          io:println("x");
          io:println(call(%d));
          """;
      assertEquals("x " + (code & 0xFF), target.status(directory, source.formatted(code)));
    }
  }
}
