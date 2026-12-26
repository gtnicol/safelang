package io.safelang;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.safelang.bytecode.Assembler;
import io.safelang.bytecode.BytecodeException;
import io.safelang.bytecode.BytecodeModule;
import io.safelang.bytecode.Decompiler;
import io.safelang.bytecode.StrictChecker;
import io.safelang.compiler.CompilerFrontEnd;
import io.safelang.compiler.bytecode.BytecodeCompiler;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** {@code vm --strict} refuses files that can reach something nondeterministic. */
class StrictBytecodeTests {

  private static BytecodeModule compile(final CompilerFrontEnd.ParseResult parsed) {
    final var compiler = new BytecodeCompiler();
    compiler.setRegistry(parsed.registry());
    return compiler.compile(parsed.program());
  }

  private static BytecodeModule module(final String body) {
    final var source = "program test;\nimport io;\nimport std;\n" + body;
    return compile(SafeRuntime.parse(source, "stdlib/io.safe", false, TestHelper.MODULES));
  }

  private static void refused(final String message, final BytecodeModule module) {
    final var error = assertThrows(BytecodeException.class, () -> StrictChecker.check(module));
    assertTrue(error.getMessage().contains(message), error.getMessage());
  }

  @Test
  void testClockRefused() {
    refused("'std:time' uses 'time'", module("io:println(std:time());"));
  }

  @Test
  void testBranchThatNeverRunsRefused() {
    refused("'time'", module("io:println(if (false) then std:time() else 1);"));
  }

  @Test
  void testStoredFunctionRefused() {
    refused("'time'", module("fn() -> int f = fn() -> std:time();\nio:println(1);"));
    refused("'time'", module("import clock;\nfn() -> int f = clock:get();\nio:println(1);"));
  }

  @Test
  void testDecreasesRefused() {
    refused("'clock:down' uses 'time'", module("import clock;\nio:println(clock:down(2));"));
  }

  @Test
  void testHostValueRefused() {
    refused("'main' uses 'OS'", module("io:println(OS);"));
    refused("'f' uses 'OS'", module("string f() { return OS; }\nio:println(f());"));
  }

  @Test
  void testUnusedLibraryFunctionsAccepted() {
    assertDoesNotThrow(() -> StrictChecker.check(module("io:println(std:len([1]));")));
    assertDoesNotThrow(
        () ->
            StrictChecker.check(
                module("import clock;\nfn() -> int f = clock:calm();\nio:println(f());")));
  }

  @Test
  void testNamesOfProgramAccepted() {
    assertDoesNotThrow(
        () ->
            StrictChecker.check(
                module(
                    "const int OS = 3;\nint time() { return OS; }\nint f() { return time(); }\n"
                        + "io:println(f());")));
  }

  @Test
  void testHiddenHostValue() {
    final var function = "string f() { return OS; }\nstring OS = \"own\";\n";
    refused("'f' uses 'OS'", module(function + "io:println(f());"));
    assertDoesNotThrow(() -> StrictChecker.check(module(function + "io:println(OS);")));
  }

  @Test
  void testAssemblyRefused() {
    // The function of the program hides the builtin, so the module calls it as $time.
    final var module =
        module("import clock;\nint time() { return 1; }\nio:println(clock:right(1));");
    final var text = new Decompiler().decompile(module);
    assertTrue(text.contains("$time"), text);
    refused("'clock:right' uses 'time'", new Assembler().assemble(text));
  }

  private static Stream<Path> programs() throws IOException {
    try (var files = Files.list(Path.of("examples"))) {
      return files.filter(file -> file.toString().endsWith(".safe")).sorted().toList().stream();
    }
  }

  @ParameterizedTest
  @MethodSource("programs")
  void testSameAnswerAsSource(final Path path) throws IOException {
    final var source = Files.readString(path);
    boolean accepted = true;
    try {
      SafeRuntime.parse(source, path.toString(), true);
    } catch (final SAFEException rejected) {
      accepted = false;
    }
    final var module = compile(SafeRuntime.parse(source, path.toString(), false));
    if (accepted) {
      assertDoesNotThrow(() -> StrictChecker.check(module));
    } else {
      assertThrows(BytecodeException.class, () -> StrictChecker.check(module));
    }
  }
}
