package io.safelang;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.safelang.bytecode.Assembler;
import io.safelang.bytecode.BytecodeReader;
import io.safelang.bytecode.BytecodeVM;
import io.safelang.bytecode.BytecodeWriter;
import io.safelang.bytecode.Decompiler;
import io.safelang.compiler.bytecode.BytecodeCompiler;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.StringWriter;
import org.junit.jupiter.api.Test;

/** Loops in bytecode: {@code while} and {@code for} use the same two instructions. */
class BytecodeLoopTests {

  private static final String HEADER = "program test;\nimport io;\n";

  private static String assembly(final String body) {
    final var parsed = SafeRuntime.parse(HEADER + body, "test.safe", false);
    final var compiler = new BytecodeCompiler();
    compiler.setRegistry(parsed.registry());
    return new Decompiler().decompile(compiler.compile(parsed.program()));
  }

  private static String run(final String assembly) {
    final var output = new StringWriter();
    final var machine = new BytecodeVM(new Assembler().assemble(assembly));
    machine.setOutput(output);
    machine.execute();
    return output.toString().stripTrailing();
  }

  private static void parity(final String expected, final String body) {
    assertEquals(expected, TestHelper.run(HEADER + body).stripTrailing());
    assertEquals(expected, TestHelper.bytecode(HEADER + body).stripTrailing());
    assertEquals(expected, run(assembly(body)));
  }

  private static void trapped(final String message, final String body) {
    for (final var target : new String[] {"interpreter", "vm"}) {
      final var failure =
          assertThrows(
              SAFEException.class,
              () -> {
                if (target.equals("vm")) TestHelper.bytecode(HEADER + body);
                else TestHelper.run(HEADER + body);
              });
      assertTrue(failure.getMessage().contains(message), failure.getMessage());
    }
  }

  @Test
  void testWhileUsesIterator() {
    final var text =
        assembly("int i = 0;\nwhile (i < 3) bound (10) { i = i + 1; }\nio:println(i);\n");
    assertTrue(text.contains("iter_init"), text);
    assertTrue(text.contains("iter_next"), text);
  }

  @Test
  void testEndByCondition() {
    parity("3", "int i = 0;\nwhile (i < 3) bound (10) { i = i + 1; }\nio:println(i);\n");
  }

  @Test
  void testEndByBound() {
    parity("4", "int i = 0;\nwhile (true) bound (4) { i = i + 1; }\nio:println(i);\n");
    parity("0", "int i = 0;\nwhile (true) bound (0) { i = i + 1; }\nio:println(i);\n");
    parity(
        "2", "uint n = 2u;\nint i = 0;\nwhile (true) bound (n) { i = i + 1; }\nio:println(i);\n");
  }

  /**
   * The bound limits the condition too, so the condition is not calculated after the last round.
   */
  @Test
  void testConditionIsCheckedAfterBound() {
    parity(
        "check\ncheck\n2",
        """
        boolean check() { io:println("check"); return true; }
        int i = 0;
        while (check()) bound (2) { i = i + 1; }
        io:println(i);
        """);
  }

  @Test
  void testNested() {
    parity(
        "24",
        """
        int count = 0;
        for i in 1..2 {
            int j = 0;
            while (j < 3) bound (5) {
                j = j + 1;
                int k = 0;
                while (true) bound (2) { k = k + 1; for l in 1..2 { count = count + 1; } }
            }
        }
        io:println(count);
        """);
  }

  /** A loop that ends by its condition leaves nothing behind for the next loop. */
  @Test
  void testRepeatedEarlyEnd() {
    parity(
        "3000",
        """
        int three() { int i = 0; while (i < 3) bound (1000000000) { i = i + 1; } return i; }
        int sum = 0;
        for i in 1..1000 { sum = sum + three(); }
        io:println(sum);
        """);
  }

  @Test
  void testWrongBounds() {
    final var body = "int f(int n) { while (true) bound (n) { } return n; }\nio:println(f(%s));\n";
    trapped("While loop bound must be non-negative", body.formatted("-1"));
    trapped("exceeds the maximum of 1000000000", body.formatted("1000000001"));
  }

  @Test
  void testEarlierFormat() throws Exception {
    final var output = new ByteArrayOutputStream();
    new BytecodeWriter().write(new Assembler().assemble(".main locals=0\n  halt\n.end\n"), output);
    final var bytes = output.toByteArray();
    assertEquals(6, bytes[5]);
    bytes[5] = 5;
    final var failure =
        assertThrows(
            SAFEException.class, () -> new BytecodeReader().read(new ByteArrayInputStream(bytes)));
    assertEquals(
        "Unsupported bytecode version: 5 (expected 6). Compile the program again.",
        failure.getMessage());
    assertFalse(assembly("io:println(1);\n").contains(".version 5"));
  }
}
