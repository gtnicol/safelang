package io.safelang;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.safelang.runtime.Capabilities;
import io.safelang.runtime.Capability;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

/** A build for C, Wasm or the JVM needs permission only for what the program can reach. */
class ReachTests {

  @TempDir Path directory;

  private List<Executable> builds(final String source, final Capabilities capabilities) {
    final var file = directory.resolve("program.safe").toString();
    return List.of(
        () -> SafeRuntime.compile(source, file, false, List.of(), capabilities),
        () -> SafeRuntime.wasm(source, file, false, List.of(), capabilities),
        () -> SafeRuntime.jvm(source, file, false, List.of(), capabilities));
  }

  private void builds(final String source) {
    builds(source, Capabilities.none()).forEach(build -> assertDoesNotThrow(build));
  }

  /** Refused on every target. C and Wasm also name the function that uses the builtin. */
  private void refused(final String source, final String builtin, final String user) {
    final var builds = builds(source, Capabilities.none());
    for (final var build : builds) {
      final var message = assertThrows(RuntimeException.class, build).getMessage();
      assertTrue(message.contains("builtin '" + builtin + "' requires capability"), message);
    }
    if (user == null) return;
    for (final var build : builds.subList(0, 2)) {
      final var message = assertThrows(RuntimeException.class, build).getMessage();
      assertTrue(message.contains("used by '" + user + "'"), message);
    }
  }

  @Test
  void testPrint() {
    builds("program test;\nimport io;\nio:println(\"hello\");\n");
  }

  @Test
  void testParse() {
    builds("program test;\nimport io;\nimport csv;\nio:println(csv:parse(\"a,b\"));\n");
  }

  @Test
  void testDirect() {
    refused("program test;\nimport io;\nio:println(io:input(\"\"));\n", "input", "io:input");
  }

  @Test
  void testThroughModule() {
    final var source = "program test;\nimport io;\nimport csv;\nio:println(csv:load(\"a\"));\n";
    refused(source, "exists", null);
    final var permitted = Capabilities.of(Capability.FILESYSTEM);
    builds(source, permitted).forEach(build -> assertDoesNotThrow(build));
  }

  /** A function that is only named can be called later. */
  @Test
  void testValue() {
    refused(
        """
        program test;
        import io;
        import file;
        fn(string) -> boolean check = file:exists;
        io:println(check("a"));
        """,
        "exists",
        "file:exists");
  }

  @Test
  void testUnusedFunctionOfProgram() {
    refused(
        """
        program test;
        import io;
        import file;
        boolean unused() { return file:exists("a"); }
        io:println("hello");
        """,
        "exists",
        "file:exists");
  }
}
