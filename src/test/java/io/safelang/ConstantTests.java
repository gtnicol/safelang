package io.safelang;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.safelang.analyzer.SemanticException;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Errors about the order of constants and about functions of modules used as values. */
class ConstantTests {

  private static void rejected(final String message, final String body) {
    final var error =
        assertThrows(
            SemanticException.class,
            () -> TestHelper.run("program test;\nimport io;\nimport settings;\n" + body));
    assertTrue(error.getMessage().contains(message), error.getMessage());
  }

  @Test
  void testFunctionReadsLaterConstant() {
    rejected(
        "Constant 'A' needs the value of constant 'B'",
        "const int A = f(1);\nconst int B = 2;\nint f(int n) { return g(n); }\n"
            + "int g(int n) { return n + B; }\nio:println(A);");
  }

  @Test
  void testContractReadsLaterConstant() {
    rejected(
        "Constant 'A' needs the value of constant 'B'",
        "const int A = f(1);\nconst int B = 2;\nint f(int n) requires(n < B) { return n; }\n"
            + "io:println(A);");
  }

  @Test
  void testDefaultReadsLaterConstant() {
    rejected(
        "Constant 'A' needs the value of constant 'B'",
        "const int A = f();\nconst int B = 2;\nint f(int n = B) { return n; }\nio:println(A);");
  }

  @Test
  void testStoredFunctionReadsLaterConstant() {
    rejected(
        "Constant 'A' needs the value of constant 'B'",
        "const fn(int) -> int G = fn(int x) -> f(x);\nconst int A = G(1);\nconst int B = 2;\n"
            + "int f(int n) { return n + B; }\nio:println(A);");
  }

  @Test
  void testFunctionReadsItsOwnConstant() {
    rejected(
        "Constant 'A' needs its own value",
        "const int A = f(1);\nint f(int n) { return n + A; }\nio:println(A);");
  }

  @Test
  void testPrivateFunctionAsValue() {
    rejected(
        "Cannot access private function 'secret'",
        "fn(int) -> int f = settings:secret;\nio:println(f(1));");
  }

  @Test
  void testFunctionOfModuleWithDot() {
    rejected(
        "is written settings:shout",
        "fn(string) -> string f = settings.shout;\nio:println(f(\"a\"));");
  }

  @Test
  void testImpureFunctionOfModuleInStrictMode() {
    final var source =
        "program test;\nimport math;\nfn() -> float next = math:rand;\nfloat value = next();";
    final var error =
        assertThrows(
            SAFEException.class, () -> SafeRuntime.run(source, "test.safe", List.of(), true));
    assertTrue(error.getMessage().contains("not allowed in strict mode"), error.getMessage());
  }

  @Test
  void testModuleCallsHiddenBuiltin() {
    final var body =
        "import functional;\nlist<int> append(list<int> items, int n) { return items; }\n"
            + "io:println(functional:map([1, 2], fn(int x) -> x + 1));";
    assertEquals("[2, 3]", TestHelper.bytecode("program test;\nimport io;\n" + body));
  }

  @Test
  void testDefaultSeesOnlyEarlierParameters() {
    rejected(
        "Constant 'A' needs the value of constant 'B'",
        "const int A = f();\nconst int B = 2;\nint f(int n = B, int B = 3) { return n; }\nio:println(A);");
    assertEquals(
        "2",
        TestHelper.run(
            "program test;\nimport io;\nconst int B = 2;\nconst int A = f();\nint f(int n = B, int B = 3) { return n; }\nio:println(A);"));
    assertEquals(
        "3",
        TestHelper.run(
            "program test;\nimport io;\nconst int A = f();\nconst int B = 2;\nint f(int B = 3, int n = B) { return n; }\nio:println(A);"));
  }

  @Test
  void testParameterDoesNotHideCalledFunction() {
    rejected(
        "Constant 'A' needs the value of constant 'B'",
        "const int A = g(1);\nconst int B = 2;\nint f() { return B; }\nint g(int f) { return f(); }\nio:println(A);");
    assertEquals(
        "7",
        TestHelper.run(
            "program test;\nimport io;\nconst int A = g(fn() -> 7);\nconst int B = 2;\nint f() { return B; }\nint g(fn() -> int f) { return f(); }\nio:println(A);"));
  }
}
