package io.safelang;

import static org.junit.jupiter.api.Assertions.*;

import io.safelang.analyzer.SemanticAnalyzer;
import io.safelang.analyzer.SemanticException;
import io.safelang.parser.SAFEParser;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Regression tests for SAFE's three-tier purity model and strict mode propagation across module
 * boundaries.
 *
 * <p>The main case is {@link Propagation#strictRejectsHelperWithTime}: a strict main calls a public
 * module function whose private helper calls {@code time()}. Before the fix, this slipped through
 * because cross-module unqualified calls weren't transitively checked. Now the {@link
 * io.safelang.analyzer.PurityChecker} is module-aware and walks helpers in the called module's
 * namespace.
 */
class StrictModeTests {

  @Nested
  class ObservableAllowed {

    @Test
    void printlnIsObservableNotImpure() {
      // print/println produce stdout but are deterministic functions of
      // their arguments. Strict mode admits them.
      assertEquals(
          "hello",
          TestHelper.run(
              """
          program test;
          import io;
          io:println("hello");
          """));
    }

    @Test
    void helloWorldRunsUnderStrict() {
      // examples/hello.safe pattern: just println.
      assertDoesNotThrow(
          () ->
              TestHelper.run(
                  """
          program test;
          import io;
          io:println("Hello, World!");
          """));
    }
  }

  @Nested
  class NondeterministicRejected {

    @Test
    void timeIsRejectedInStrict() {
      assertThrows(
          SemanticException.class,
          () ->
              TestHelper.analyze(
                  """
          program test;
          import std;
          int t = std:time();
          """));
      // Without strict mode, no error.
    }

    @Test
    void httpGetIsRejectedInStrict() {
      assertThrows(
          SemanticException.class,
          () ->
              TestHelper.analyze(
                  """
          program test;
          import http;
          HttpResult r = http:get("http://example.com");
          """));
    }

    @Test
    void systemExecIsRejectedInStrict() {
      assertThrows(
          SemanticException.class,
          () ->
              TestHelper.analyze(
                  """
          program test;
          import system;
          RunResult r = system:exec(["echo", "hi"]);
          """));
    }

    @Test
    void hostGlobalIsRejectedInStrict() {
      // OS/ARCH/OS_VERSION/PLATFORM are host-dependent — referencing one makes execution
      // machine-specific, so strict mode rejects it like a nondeterministic builtin.
      assertThrows(
          SemanticException.class,
          () ->
              TestHelper.analyze(
                  """
          program test;
          import io;
          io:println(OS);
          """));
    }
  }

  @Nested
  class Propagation {

    @Test
    void strictRejectsHelperWithTime() {
      // Strict main → public module function
      // → private helper → time(). Before the fix this slipped through; the
      // PurityChecker now walks helper() in the called module's namespace.
      assertThrows(
          SemanticException.class,
          () ->
              TestHelper.runStrict(
                  """
              program main;
              import sideeffects;
              int x = sideeffects:noop();
              """,
                  "sideeffects",
                  """
              module sideeffects;
              import std;
              private int helper() {
                  return std:time();
              }
              public int noop() {
                  return helper();
              }
              """));
    }

    @Test
    void strictAcceptsHelperWithPrintln() {
      // println is OBSERVABLE — strict propagates through but doesn't reject.
      assertDoesNotThrow(
          () ->
              TestHelper.runStrict(
                  """
          program main;
          import io;
          import greeter;
          greeter:hello();
          """,
                  "greeter",
                  """
          module greeter;
          import io;
          public void hello() {
              io:println("hi from greeter");
          }
          """));
    }
  }

  @Nested
  class TopLevelInitializers {

    @Test
    void strictRejectsModuleWithTopLevelTime() {
      // A strict main importing a module whose
      // top-level const declaration calls a NONDETERMINISTIC builtin
      // (std:time). The cross-module call walker only
      // checks function-call surfaces; module top-level work runs at
      // import time and needs its own check.
      final var thrown =
          assertThrows(
              SemanticException.class,
              () ->
                  TestHelper.runStrict(
                      """
              program main;
              import sideeffects;
              import io;
              io:println("ok");
              """,
                      "sideeffects",
                      """
              module sideeffects;
              import std;
              const int t = std:time();
              public int noop() { return t; }
              """));
      assertTrue(thrown.getMessage().contains("sideeffects"));
      assertTrue(thrown.getMessage().contains("strict mode"));
    }

    @Test
    void strictRejectsMainWithTopLevelTime() {
      // Top-level reproducer for the main program. This case actually
      // already worked via the existing visitFunctionCall path, but the
      // assertion locks the behaviour in.
      assertThrows(
          SemanticException.class,
          () ->
              TestHelper.analyze(
                  """
              program test;
              import std;
              const int t = std:time();
              """));
    }

    @Test
    void strictAcceptsModuleWithPureTopLevelConst() {
      // A pure top-level const must not be rejected.
      assertDoesNotThrow(
          () ->
              TestHelper.runStrict(
                  """
          program main;
          import constants;
          import io;
          io:println("ok");
          """,
                  "constants",
                  """
          module constants;
          const int N = 42;
          public int answer() { return N; }
          """));
    }

    @Test
    void strictRejectsModuleTopLevelStatementCallingTime() {
      // Same shape, but the impure call is in a top-level statement
      // rather than a const initializer.
      assertThrows(
          SemanticException.class,
          () ->
              TestHelper.runStrict(
                  """
              program main;
              import sideeffects;
              import io;
              io:println("ok");
              """,
                  "sideeffects",
                  """
              module sideeffects;
              import std;
              std:time();
              """));
    }

    @Test
    void strictRejectsModuleTopLevelTransitiveImpurity() {
      // The top-level const calls a private helper that calls time().
      // The walker must follow private helpers in the module's namespace.
      assertThrows(
          SemanticException.class,
          () ->
              TestHelper.runStrict(
                  """
              program main;
              import sideeffects;
              import io;
              io:println("ok");
              """,
                  "sideeffects",
                  """
              module sideeffects;
              import std;
              private int helper() { return std:time(); }
              const int t = helper();
              public int noop() { return t; }
              """));
    }
  }

  @Test
  void testVariableHidesNondeterministicBuiltin() {
    // The caller comes first, so its purity is checked before the callee is analyzed.
    assertDoesNotThrow(
        () ->
            TestHelper.analyze(
                """
                program test;
                import io;
                int first() { return run(fn(int x) -> x + 1, 10); }
                int run(fn(int) -> int time, int x) { return time(x); }
                io:println(first());
                """));
  }

  @Test
  void testVariableDoesNotHideOtherImpureCalls() {
    assertThrows(
        SemanticException.class,
        () ->
            TestHelper.analyze(
                """
                program test;
                import io;
                import std;
                int run(fn(int) -> int next, int x) { return next(x) + std:time(); }
                io:println(run(fn(int x) -> x + 1, 10));
                """));
  }

  // ======================== Functions of modules ========================

  private static String strict(final String body) {
    final var source = "program test;\nimport io;\nimport std;\nimport functional;\n" + body;
    final var output = new ByteArrayOutputStream();
    final var saved = System.out;
    System.setOut(new PrintStream(output, true, StandardCharsets.UTF_8));
    try {
      SafeRuntime.run(source, "stdlib/io.safe", List.of(), true, TestHelper.MODULES);
    } finally {
      System.setOut(saved);
    }
    return output.toString(StandardCharsets.UTF_8).trim();
  }

  private static void rejected(final String message, final String body) {
    final var error = assertThrows(SemanticException.class, () -> strict(body));
    assertTrue(error.getMessage().contains(message), error.getMessage());
  }

  @Test
  void testReturnedFunctionRejected() {
    rejected(
        "Function 'clock:get' is not allowed in strict mode: it uses 'time' through 'clock:tick'",
        "import clock;\nfn() -> int f = clock:get();\nio:println(f() > 0);");
  }

  @Test
  void testFunctionInStructRejected() {
    rejected("'clock:box'", "import clock;\nconst Box b = clock:box();\nio:println(1);");
  }

  @Test
  void testFunctionInConstantRejected() {
    rejected(
        "Constant 'NOW' is not allowed in strict mode: it uses 'time' through 'held:tick'",
        "import held;\nfn() -> int f = held:NOW;\nio:println(f() > 0);");
  }

  @Test
  void testReturnedPureFunctionAccepted() {
    assertEquals("7", strict("import clock;\nfn() -> int f = clock:calm();\nio:println(f());"));
  }

  @Test
  void testDecreasesOfModuleRejected() {
    rejected(
        "Function 'clock:down' is not allowed in strict mode: it uses 'time'",
        "import clock;\nio:println(clock:down(2));");
  }

  @Test
  void testCallbacksAccepted() {
    assertEquals(
        "[2, 3]\n[2, 3]\n[A, B]",
        strict(
            "import strings;\nint next(int n) { return n + 1; }\n"
                + "io:println(functional:map([1, 2], next));\n"
                + "io:println(functional:map([1, 2], fn(int n) -> n + 1));\n"
                + "io:println(functional:map([\"a\", \"b\"], strings:upper));"));
  }

  @Test
  void testRecursiveGroupInBothOrders() {
    for (final var body : List.of("clock:left(1)", "clock:right(1)")) {
      rejected("it uses 'time'", "import clock;\nio:println(" + body + ");");
    }
  }

  // ======================== Names ========================

  @Test
  void testOwnFunctionNamedLikeBuiltinAccepted() {
    assertEquals(
        "5", strict("int time() { return 5; }\nint f() { return time(); }\nio:println(f());"));
  }

  @Test
  void testBuiltinInModuleIgnoresFunctionOfProgram() {
    rejected(
        "'clock:right'",
        "import clock;\nint time() { return 5; }\nio:println(time() + clock:right(1));");
  }

  @Test
  void testNamesOfHostValuesAccepted() {
    assertEquals(
        "2 3 4 5 6",
        strict(
            """
            import clock;
            const int PLATFORM = 6;
            int first(int OS) { return OS; }
            int second() { const int ARCH = 3; return ARCH; }
            int third() { fn(int) -> int f = fn(int OS_VERSION) -> OS_VERSION; return f(4); }
            int fourth() { return PLATFORM; }
            const int guest = clock:guest(5);
            io:println(`${first(2)} ${second()} ${third()} ${guest} ${fourth()}`);
            """));
  }

  @Test
  void testHostValuesRejected() {
    rejected("'OS'", "int f(int OS) { return OS; }\nio:println(f(1));\nio:println(OS);");
    rejected("'OS'", "int f() { return std:len(OS); }\nio:println(f());");
    rejected("'OS'", "int f(string s, string OS = OS) { return 1; }\nio:println(f(\"\"));");
    rejected("'OS'", "const string A = OS;\nconst string OS = \"x\";\nio:println(A);");
    rejected("'OS'", "import clock;\nio:println(clock:host());");
    rejected("'OS'", "import clock;\nio:println(clock:late(\"\"));");
  }

  @Test
  void testConstructorNamedLikeBuiltinAccepted() {
    assertEquals(
        "E.input(1)",
        strict("enum E { input(int), None }\nE make() { return input(1); }\nio:println(make());"));
    assertEquals(
        "E.input(1)",
        strict(
            "enum E { input(int), None }\nE first() { return make(); }\nE make() { return input(1); }\nio:println(first());"));
    rejected(
        "'input'",
        "enum E { input(int), None }\nE make() { return input(std:len(io:input(\"\"))); }\nio:println(make());");
  }

  @Test
  void testTopLevelNamesOfHostValues() {
    assertEquals("fake", strict("string OS = \"fake\";\nio:println(OS);"));
    rejected("'OS'", "io:println(OS);\nstring OS = \"fake\";");
    rejected("'OS'", "for OS in [\"a\"] { io:println(OS); }\nio:println(OS);");
  }

  @Test
  void testTopLevelNamesOfHostValuesInModule() {
    final var hidden = "module m;\nstring OS = \"fake\";\nstring copy = OS;";
    assertDoesNotThrow(() -> purity(hidden));
    assertThrows(
        SemanticException.class,
        () -> purity("module m;\nstring copy = OS;\nstring OS = \"fake\";"));
  }

  private static void purity(final String source) {
    final var program = SAFEParser.parse(source);
    final var registry = new ModuleRegistry();
    registry.register("m", program);
    SemanticAnalyzer.checkTopLevelPurity(program, "m", registry);
  }
}
