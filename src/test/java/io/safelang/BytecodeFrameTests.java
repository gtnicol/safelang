package io.safelang;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import org.junit.jupiter.api.Test;

/** Local slot layout, postcondition slots and recursion contracts on the bytecode VM. */
class BytecodeFrameTests {

  private static void parity(final String expected, final String body) {
    final var source = "program test;\nimport io;\n" + body;
    assertEquals(expected, TestHelper.run(source));
    assertEquals(expected, TestHelper.bytecode(source));
  }

  private static void trapped(final String message, final String body) {
    final var source = "program test;\nimport io;\n" + body;
    assertThrows(RuntimeException.class, () -> TestHelper.run(source));
    final var error =
        assertTimeoutPreemptively(
            Duration.ofSeconds(10),
            () -> assertThrows(RuntimeException.class, () -> TestHelper.bytecode(source)));
    assertTrue(error.getMessage().contains(message), error.getMessage());
  }

  @Test
  void testEnsuresWithBlockLocals() {
    parity(
        "100",
        """
        int f(int n) ensures(result == 100) { int x = do { int y = 5; y + 1 }; return x + n; }
        io:println(f(94));
        """);
  }

  @Test
  void testEnsuresWithNestedBlocks() {
    parity(
        "17",
        """
        int f(int n) ensures(result == n + 7) {
            int x = do { int a = 1; int b = do { int c = 2; int d = 4; c + d }; a + b };
            return x + n;
        }
        io:println(f(10));
        """);
  }

  @Test
  void testEnsuresWithCaseBinding() {
    parity(
        "4",
        """
        enum Shape { Circle(int), Square(int) }
        int area(Shape s) ensures(result == 4) {
            return case s of { Circle(r): r + 1; Square(w): w * w; };
        }
        io:println(area(Circle(3)));
        """);
  }

  @Test
  void testFailedEnsuresStillTraps() {
    trapped(
        "Ensures",
        """
        int f(int n) ensures(result == 0) { int x = do { int y = 5; y + 1 }; return x + n; }
        io:println(f(1));
        """);
  }

  @Test
  void testBlockLocalsInsideLiteralAndCondition() {
    parity(
        "12",
        """
        int f() {
            list<int> xs = [do { int a = 1; int b = 2; int c = 3; int d = a + b + c; d * 2 }];
            assert do { int e = 1; int g = 2; int h = 3; int k = 4; e + g + h + k == 10 }, "sum";
            return xs[0];
        }
        io:println(f());
        """);
  }

  @Test
  void testTopLevelBlockLocals() {
    parity(
        "10",
        """
        int x = do { int a = 1; int b = 2; int c = 3; int d = 4; a + b + c + d };
        io:println(x);
        """);
  }

  @Test
  void testLambdaBlockLocalsInsideFunction() {
    parity(
        "9",
        """
        int f(int p, int q, int r) {
            fn(int) -> int g = fn(x) -> do { int a = x + 1; int b = a + 1; a + b };
            return g(3);
        }
        io:println(f(1, 2, 3));
        """);
  }

  @Test
  void testReturnPositionCallChecksMeasure() {
    trapped(
        "Decreases",
        """
        int loop(int n) decreases(n) {
            if (n > 0) then 0 else loop(0);
            return loop(n + 1);
        }
        io:println(loop(1));
        """);
  }

  @Test
  void testReturnPositionCallIsBoundedByDepth() {
    trapped(
        "depth",
        """
        int loop(int n) decreases(n) {
            if (n > -9000000000000000000) then 0 else loop(n - 1);
            return loop(n - 1);
        }
        io:println(loop(5000));
        """);
  }

  @Test
  void testCallbackSeesProgramConstantsAndFunctions() {
    parity(
        "[8, 9]\n[8, 9]\n[101, 102]",
        """
        import functional;
        const int K = 7;
        int plus(int n) { return n + K; }
        int len(int n) { return n + 100; }
        io:println(functional:map([1, 2], fn(int x) -> plus(x)));
        io:println(functional:map([1, 2], plus));
        io:println(functional:map([1, 2], fn(int x) -> len(x)));
        """);
  }
}
