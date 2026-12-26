package io.safelang;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.safelang.bytecode.BytecodeReader;
import io.safelang.bytecode.BytecodeVM;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A program that does not fit into a {@code .safeb} file is an error, and no file is written. */
class BytecodeLimitTests {

  private static final String HEADER = "program test;\nimport io;\nimport std;\n";

  @TempDir Path directory;

  private Path file() {
    return directory.resolve("test.safeb");
  }

  private void compile(final String body) {
    SafeRuntime.bytecode(HEADER + body, directory.resolve("test.safe").toString(), false);
  }

  private void refused(final String message, final String body) {
    final var failure = assertThrows(SAFEException.class, () -> compile(body));
    assertTrue(failure.getMessage().contains(message), failure.getMessage());
    assertFalse(Files.exists(file()));
  }

  private void prints(final String expected, final String body) throws Exception {
    compile(body);
    final var output = new StringWriter();
    final var machine = new BytecodeVM(new BytecodeReader().load(file().toString()));
    machine.setOutput(output);
    machine.execute();
    assertEquals(expected, output.toString().stripTrailing());
  }

  private static String repeat(final int count, final String separator, final String format) {
    return IntStream.range(0, count)
        .mapToObj(index -> format.formatted(index))
        .collect(Collectors.joining(separator));
  }

  private static String list(final int count) {
    return "const list<int> l = [" + repeat(count, ",", "1") + "];\nio:println(std:len(l));\n";
  }

  @Test
  void testListLiteral() throws Exception {
    prints("65535", list(65535));
    Files.delete(file());
    refused("The main code is too large for the bytecode target: 65536 exceeds 65535", list(65536));
  }

  private static String loop(final int count) {
    return "int run() {\n  int x = 0;\n  for i in 1..3 {\n"
        + repeat(count, "\n", "    x = x + 1;")
        + "\n  }\n  return x;\n}\nio:println(run());\n";
  }

  @Test
  void testLoopBody() throws Exception {
    prints("7500", loop(2500));
    Files.delete(file());
    refused("Function 'run' is too large for the bytecode target: a jump spans", loop(5000));
  }

  @Test
  void testConstants() {
    refused("65535", "int x = 0;\n" + repeat(66000, "\n", "x = x + %d;") + "\nio:println(x);\n");
  }

  @Test
  void testText() throws Exception {
    prints("65535", "io:println(std:len(\"" + "a".repeat(65535) + "\"));\n");
    Files.delete(file());
    refused(
        "A text or name is too large for the bytecode target: 65536 exceeds 65535",
        "io:println(std:len(\"" + "a".repeat(65536) + "\"));\n");
    refused(
        "A text or name is too large for the bytecode target: 80000 exceeds 65535",
        "io:println(std:len(\"" + "\u00e9".repeat(40000) + "\"));\n");
  }

  private static String variables(final int count) {
    return "int f() {\n"
        + repeat(count, "\n", "  int v%d = 1;")
        + "\n  return v0;\n}\nio:println(f());\n";
  }

  @Test
  void testVariables() throws Exception {
    prints("1", variables(4095));
    Files.delete(file());
    refused(
        "Function 'f' is too large for the bytecode target: 4097 local slots exceed 4096",
        variables(4096));
  }

  @Test
  void testArguments() throws Exception {
    final var parameters = repeat(256, ", ", "int p%d");
    final var arguments = repeat(256, ", ", "1");
    refused(
        "too large for the bytecode target: 256 exceeds 255",
        "int f(" + parameters + ") { return p0; }\nio:println(f(" + arguments + "));\n");
  }

  /** An earlier file is not replaced by a part of a new one. */
  @Test
  void testEarlierFileStays() throws Exception {
    prints("1", "io:println(1);\n");
    final var before = Files.readAllBytes(file());
    assertThrows(SAFEException.class, () -> compile(list(65536)));
    assertThrows(
        SAFEException.class, () -> compile("io:println(\"" + "a".repeat(70000) + "\");\n"));
    assertEquals(before.length, Files.size(file()));
  }
}
