package io.safelang.interpreter.builtins;

import static org.junit.jupiter.api.Assertions.*;

import io.safelang.runtime.BuiltinExecutors;
import io.safelang.runtime.Limits;
import io.safelang.runtime.SAFEValue;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Direct tests of the {@code system:exec} executor (the {@code system_exec} builtin), including the
 * timeout and capture-cap guards. Lives in the builtin package so it can shrink the package-private
 * limit fields for fast, deterministic coverage; {@link #teardown} restores the defaults.
 */
class ExecBuiltinsTests {

  private BuiltinExecutors executors;
  private Limits limits = Limits.defaults();

  @BeforeEach
  void setup() {
    executors = new BuiltinExecutors();
    ExecBuiltins.register(executors, io.safelang.runtime.HostPolicy.trusted());
  }

  private SAFEValue exec(final String... argv) {
    final var args = new ArrayList<SAFEValue>();
    for (final var arg : argv) {
      args.add(SAFEValue.ofString(arg));
    }
    return limits.run(() -> executors.get("system_exec").execute(List.of(SAFEValue.ofList(args))));
  }

  @Test
  void testEchoCapturesStdout() {
    final var result = exec("echo", "hello");
    assertEquals("RunResult", result.enumType());
    assertEquals("Ok", result.variant());
    final var output = result.data().get(0);
    assertEquals(0L, output.fields().get("exit").asInt());
    assertEquals("hello\n", output.fields().get("stdout").asString());
  }

  @Test
  void testExitCodePropagates() {
    final var result = exec("sh", "-c", "exit 7");
    assertEquals("Ok", result.variant());
    assertEquals(7L, result.data().get(0).fields().get("exit").asInt());
  }

  @Test
  void testStderrCaptured() {
    final var result = exec("sh", "-c", "echo boom 1>&2");
    assertEquals("Ok", result.variant());
    assertEquals("boom\n", result.data().get(0).fields().get("stderr").asString());
  }

  @Test
  void testMissingCommandReturnsErr() {
    assertEquals("Err", exec("__no_such_command_xyz__").variant());
  }

  @Test
  void testEmptyCommandReturnsErr() {
    final var result = executors.get("system_exec").execute(List.of(SAFEValue.ofList(List.of())));
    assertEquals("Err", result.variant());
  }

  @Test
  void testTimeoutKillsAndReturnsErr() {
    limits = Limits.parse("execTimeout=1");
    final var start = System.nanoTime();
    final var result = exec("sleep", "30");
    final var elapsedSeconds = (System.nanoTime() - start) / 1_000_000_000.0;
    assertEquals("Err", result.variant());
    assertTrue(result.data().get(0).asString().contains("timed out"), "should report a timeout");
    assertTrue(elapsedSeconds < 10, "should give up near the 1s limit, not wait for the child");
  }

  @Test
  void testCaptureCapReturnsErrPromptly() {
    limits = Limits.parse("execOutput=1024");
    // yes streams forever — the cap must trip, kill the child, and return at once. Before the kill
    // hook, the flooded pipe blocked the child and waitFor wedged for the full timeout.
    final var start = System.nanoTime();
    final var result = exec("yes");
    final var elapsedSeconds = (System.nanoTime() - start) / 1_000_000_000.0;
    assertEquals("Err", result.variant());
    assertTrue(result.data().get(0).asString().contains("exceeds"), "should report a capture cap");
    assertTrue(
        elapsedSeconds < 10, "cap must kill the child immediately, not wait for the timeout");
  }

  private static double seconds(final long start) {
    return (System.nanoTime() - start) / 1e9;
  }

  @Test
  void testBackgroundChildDoesNotHoldResult() {
    final var start = System.nanoTime();
    final var result = exec("sh", "-c", "sleep 9 & echo done");
    assertTrue(seconds(start) < 6, "should not wait for the background child");
    assertEquals("Ok", result.variant());
    assertEquals("done\n", result.data().get(0).fields().get("stdout").asString());
  }

  /** A background child that keeps writing does not hold the call. It ends when nobody reads. */
  @Test
  void testBusyBackgroundChild() {
    final var start = System.nanoTime();
    final var result = exec("sh", "-c", "while echo y; do sleep 0.01; done & echo done");
    assertTrue(seconds(start) < 6, "should not wait for the background child");
    assertEquals("Ok", result.variant());
  }

  @Test
  void testInputIsEmpty() {
    final var start = System.nanoTime();
    final var result = exec("cat");
    assertTrue(seconds(start) < 6, "should not wait for input");
    assertEquals("Ok", result.variant());
    assertEquals("", result.data().get(0).fields().get("stdout").asString());
  }

  @Test
  void testTimeoutStopsChildren(@TempDir final Path directory) throws Exception {
    limits = Limits.parse("execTimeout=1");
    final var mark = directory.resolve("mark");
    final var result = exec("sh", "-c", "(sleep 3; touch " + mark + ") & sleep 9");
    assertEquals("Err", result.variant());
    Thread.sleep(3000);
    assertFalse(Files.exists(mark), "a child of the command still runs");
  }

  /** Output that was written before the end of the command is not lost. */
  @Test
  void testLargeOutput() {
    final var result = exec("sh", "-c", "head -c 3000000 /dev/zero | tr '\\0' x");
    assertEquals(3000000, result.data().get(0).fields().get("stdout").asString().length());
  }
}
