package io.safelang.compiler.jvm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.safelang.TestHelper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Class-file limits: wide local slots, branch offsets and method size. */
class JvmLimitTests {

  private static String locals(final int count) {
    final var builder = new StringBuilder("program test;\nimport io;\nint f(int p) {\n");
    for (var index = 1; index <= count; index++) {
      builder.append("int v").append(index).append(" = ").append(index).append(";\n");
    }
    builder.append("int total = 0;\nfor i in 1..3 { total = total + i; }\n");
    builder.append("return v1 + v").append(count).append(" + total + p;\n}\n");
    return builder.append("io:println(f(1000));\n").toString();
  }

  /** A loop whose body holds {@code count} statements, so its back edge spans all of them. */
  private static String loop(final int count) {
    return "program test;\nimport io;\nint t = 0;\nfor i in 0..1 {\n"
        + "t = t + 1;\n".repeat(count)
        + "}\nio:println(t);\n";
  }

  @ParameterizedTest
  @ValueSource(ints = {240, 250, 251, 252, 253, 254, 255, 256, 257, 300})
  void testLocalsAcrossWideBoundary(final int count) {
    assertEquals(String.valueOf(1 + count + 6 + 1000), TestHelper.jvm(locals(count)));
  }

  @Test
  void testBranchWithinLimit() {
    assertEquals("2000", TestHelper.jvm(loop(1000)));
  }

  @Test
  void testBranchBeyondLimitIsRejected() {
    final var error = assertThrows(JvmCompileException.class, () -> TestHelper.jvm(loop(3600)));
    assertTrue(error.getMessage().contains("too large"), error.getMessage());
  }

  @Test
  void testMethodBeyondLimitIsRejected() {
    final var source =
        "program test;\nimport io;\nint t = 0;\n"
            + "t = t + 1;\n".repeat(9000)
            + "io:println(t);\n";
    final var error = assertThrows(JvmCompileException.class, () -> TestHelper.jvm(source));
    assertTrue(error.getMessage().contains("too large"), error.getMessage());
  }
}
