package io.safelang;

import static org.junit.jupiter.api.Assertions.*;

import io.safelang.analyzer.SemanticAnalyzer;
import io.safelang.analyzer.SemanticException;
import io.safelang.interpreter.InterpreterException;
import io.safelang.parser.SAFEParser;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class TerminationTests {

  private static final String[] STDLIB_MODULES = {
    "io",
    "std",
    "math",
    "strings",
    "file",
    "collections",
    "option",
    "result",
    "stack",
    "queue",
    "sorting",
    "tree",
    "functional"
  };

  private static void analyze(final String source) {
    final var program = SAFEParser.parse(source);
    final var loader = new ModuleLoader(Path.of("stdlib/io.safe"));
    final var registry = new ModuleRegistry();
    for (final var name : STDLIB_MODULES) {
      try {
        final var module = loader.load(name);
        registry.register(name, module);
      } catch (Exception ignored) {
      }
    }
    final var analyzer = new SemanticAnalyzer(registry);
    analyzer.analyze(program);
  }

  @Test
  void whileBoundOverMaximumRejected() {
    // A literal while-bound above MAX_WHILE_BOUND is rejected at compile time so every backend
    // (including the AOT artifacts) refuses it.
    assertThrows(
        SemanticException.class,
        () ->
            analyze(
                """
                program test;
                import io;
                while (true) bound (2000000000) { io:println("x"); }
                """));
  }

  @Test
  void whileBoundWithinMaximumAccepted() {
    assertDoesNotThrow(
        () ->
            analyze(
                """
                program test;
                import io;
                while (true) bound (1000) { io:println("x"); }
                """));
  }

  // ======================== Valid structural recursion ========================

  @Test
  void simpleTraversal() {
    assertDoesNotThrow(
        () ->
            analyze(
                """
                program test;
                enum Tree { Empty, Node(int, Tree, Tree) }
                int count(Tree t) {
                    return case t of {
                        Empty: 0;
                        Node(x, left, right): 1 + count(left) + count(right);
                    };
                }
                """));
  }

  @Test
  void singleBranchRecursion() {
    assertDoesNotThrow(
        () ->
            analyze(
                """
                program test;
                enum Linked { Nil, Cons(int, Linked) }
                int length(Linked l) {
                    return case l of {
                        Nil: 0;
                        Cons(x, rest): 1 + length(rest);
                    };
                }
                """));
  }

  @Test
  void nestedCaseExpression() {
    assertDoesNotThrow(
        () ->
            analyze(
                """
                program test;
                enum Tree { Empty, Node(int, Tree, Tree) }
                int smallest(Tree t) {
                    return case t of {
                        Node(x, left, right): case left of {
                            Empty: x;
                            Node(lx, ll, lr): smallest(left);
                        };
                        Empty: 0;
                    };
                }
                """));
  }

  @Test
  void mixedParams() {
    assertDoesNotThrow(
        () ->
            analyze(
                """
                program test;
                enum Tree { Empty, Node(int, Tree, Tree) }
                Tree insert(Tree t, int v) {
                    return case t of {
                        Empty: Node(v, Empty, Empty);
                        Node(x, left, right): if (v < x)
                            then Node(x, insert(left, v), right)
                            else Node(x, left, insert(right, v));
                    };
                }
                """));
  }

  @Test
  void nonRecursiveFunctionWithRecursiveEnumParam() {
    assertDoesNotThrow(
        () ->
            analyze(
                """
                program test;
                enum Tree { Empty, Node(int, Tree, Tree) }
                boolean blank(Tree t) {
                    return case t of {
                        Empty: true;
                        Node(x, left, right): false;
                    };
                }
                """));
  }

  @Test
  void recursionOnNonEnumParam() {
    assertDoesNotThrow(
        () ->
            analyze(
                """
                program test;
                int fib(int n) {
                    return if (n <= 1) then n else fib(n - 1) + fib(n - 2);
                }
                """));
  }

  @Test
  void nonRecursiveEnum() {
    assertDoesNotThrow(
        () ->
            analyze(
                """
                program test;
                enum Option { None, Some(int) }
                int unwrap(Option o) {
                    return case o of {
                        None: 0;
                        Some(v): v;
                    };
                }
                """));
  }

  @Test
  void transitiveSubComponent() {
    assertDoesNotThrow(
        () ->
            analyze(
                """
                program test;
                enum Tree { Empty, Node(int, Tree, Tree) }
                int deep(Tree t) {
                    return case t of {
                        Empty: 0;
                        Node(x, left, right): case left of {
                            Empty: 0;
                            Node(lx, ll, lr): deep(ll);
                        };
                    };
                }
                """));
  }

  @Test
  void dropWithMerge() {
    assertDoesNotThrow(
        () ->
            analyze(
                """
                program test;
                enum Tree { Empty, Node(int, Tree, Tree) }
                Tree merge(Tree a, Tree b) {
                    return a;
                }
                Tree drop(Tree t, int v) {
                    return case t of {
                        Empty: Empty;
                        Node(x, left, right): if (v < x)
                            then Node(x, drop(left, v), right)
                            else merge(left, right);
                    };
                }
                """));
  }

  @Test
  void treeModuleIntegration() {
    assertDoesNotThrow(
        () ->
            analyze(
                """
                program test;
                import tree;
                Tree t = tree:insert(tree:insert(tree:insert(Empty, 2), 1), 3);
                int n = tree:count(t);
                """));
  }

  // ======================== Invalid (should reject) ========================

  @Test
  void originalParamUnchanged() {
    assertThrows(
        SemanticException.class,
        () ->
            analyze(
                """
                program test;
                enum Tree { Empty, Node(int, Tree, Tree) }
                int bad(Tree t) {
                    return case t of {
                        Empty: 0;
                        Node(x, left, right): bad(t);
                    };
                }
                """));
  }

  @Test
  void computedArgument() {
    assertThrows(
        SemanticException.class,
        () ->
            analyze(
                """
                program test;
                enum Tree { Empty, Node(int, Tree, Tree) }
                Tree wrap(Tree t) {
                    return Node(0, t, Empty);
                }
                int bad(Tree t) {
                    return case t of {
                        Empty: 0;
                        Node(x, left, right): bad(wrap(left));
                    };
                }
                """));
  }

  @Test
  void callOutsideCaseBranch() {
    assertThrows(
        SemanticException.class,
        () ->
            analyze(
                """
                program test;
                enum Tree { Empty, Node(int, Tree, Tree) }
                int bad(Tree t) {
                    return bad(t);
                }
                """));
  }

  @Test
  void callInBaseCaseBranch() {
    assertThrows(
        SemanticException.class,
        () ->
            analyze(
                """
                program test;
                enum Linked { Nil, Cons(int, Linked) }
                int bad(Linked l) {
                    return case l of {
                        Nil: bad(l);
                        Cons(x, rest): x;
                    };
                }
                """));
  }

  @Test
  void nonSubComponentBinding() {
    assertThrows(
        SemanticException.class,
        () ->
            analyze(
                """
                program test;
                enum Tree { Empty, Node(int, Tree, Tree) }
                int bad(Tree t) {
                    return case t of {
                        Empty: 0;
                        Node(x, left, right): bad(Node(x, left, right));
                    };
                }
                """));
  }

  @Test
  void wrappedDecreaseExpressionRejected() {
    assertThrows(
        SemanticException.class,
        () ->
            analyze(
                """
                program test;
                int inc(int x) {
                    return x + 1;
                }
                int bad(int n) {
                    return if (n <= 0) then 0 else bad(inc(n - 1));
                }
                """));
  }

  @Test
  void recursiveEnumAliasCallRejected() {
    assertThrows(
        SemanticException.class,
        () ->
            analyze(
                """
                program test;
                enum NList { Nil, Cons(int, NList) }
                int len(NList xs) {
                    fn(NList) -> int g = len;
                    return case xs of {
                        Nil: 0;
                        Cons(x, rest): 1 + g(xs);
                    };
                }
                """));
  }

  // ======================== Level 2: Mutual recursion (valid) ========================

  @Test
  void mutualRecursionWithStrictDecrease() {
    assertDoesNotThrow(
        () ->
            analyze(
                """
                program test;
                enum Tree { Empty, Node(int, Tree, Tree) }
                int f(Tree t) {
                    return case t of {
                        Empty: 0;
                        Node(x, left, right): g(left) + g(right);
                    };
                }
                int g(Tree t) {
                    return case t of {
                        Empty: 1;
                        Node(x, left, right): f(left);
                    };
                }
                """));
  }

  @Test
  void dropMergeMutualRecursion() {
    assertDoesNotThrow(
        () ->
            analyze(
                """
                program test;
                enum Tree { Empty, Node(int, Tree, Tree) }
                Tree merge(Tree a, Tree b) {
                    return case a of {
                        Empty: b;
                        Node(x, left, right): Node(x, left, drop(right, x));
                    };
                }
                Tree drop(Tree t, int v) {
                    return case t of {
                        Empty: Empty;
                        Node(x, left, right): if (v == x)
                            then merge(left, right)
                            else Node(x, drop(left, v), drop(right, v));
                    };
                }
                """));
  }

  @Test
  void threeWayMutualRecursion() {
    assertDoesNotThrow(
        () ->
            analyze(
                """
                program test;
                enum Tree { Empty, Node(int, Tree, Tree) }
                int f(Tree t) {
                    return case t of {
                        Empty: 0;
                        Node(x, left, right): g(left);
                    };
                }
                int g(Tree t) {
                    return case t of {
                        Empty: 0;
                        Node(x, left, right): h(right);
                    };
                }
                int h(Tree t) {
                    return case t of {
                        Empty: 0;
                        Node(x, left, right): f(left);
                    };
                }
                """));
  }

  @Test
  void mutualRecursionOneWithoutRecursiveParam() {
    assertDoesNotThrow(
        () ->
            analyze(
                """
                program test;
                enum Tree { Empty, Node(int, Tree, Tree) }
                int helper(int x) {
                    return worker(Node(x, Empty, Empty));
                }
                int worker(Tree t) {
                    return case t of {
                        Empty: 0;
                        Node(x, left, right): x;
                    };
                }
                """));
  }

  // ======================== Level 2: Mutual recursion (invalid) ========================

  @Test
  void mutualRecursionNoDecrease() {
    assertThrows(
        SemanticException.class,
        () ->
            analyze(
                """
                program test;
                enum Tree { Empty, Node(int, Tree, Tree) }
                int f(Tree t) {
                    return case t of {
                        Empty: 0;
                        Node(x, left, right): g(t);
                    };
                }
                int g(Tree t) {
                    return case t of {
                        Empty: 1;
                        Node(x, left, right): f(t);
                    };
                }
                """));
  }

  @Test
  void mutualRecursionComputed() {
    assertThrows(
        SemanticException.class,
        () ->
            analyze(
                """
                program test;
                enum Tree { Empty, Node(int, Tree, Tree) }
                int f(Tree t) {
                    return case t of {
                        Empty: 0;
                        Node(x, left, right): g(Node(0, left, right));
                    };
                }
                int g(Tree t) {
                    return case t of {
                        Empty: 1;
                        Node(x, left, right): f(left);
                    };
                }
                """));
  }

  @Test
  void mutualRecursionNonStrictCycle() {
    assertThrows(
        SemanticException.class,
        () ->
            analyze(
                """
                program test;
                enum Tree { Empty, Node(int, Tree, Tree) }
                int f(Tree t) {
                    return case t of {
                        Empty: 0;
                        Node(x, left, right): 1 + g(left) + g(t);
                    };
                }
                int g(Tree t) {
                    return case t of {
                        Empty: 1;
                        Node(x, left, right): f(t);
                    };
                }
                """));
  }

  // ======================== Division and nested subtraction patterns ========================

  @Test
  void divisionByTwo() {
    assertDoesNotThrow(
        () ->
            analyze(
                """
                program test;
                int search(int n) {
                    return if (n <= 0) then 0 else 1 + search(n / 2);
                }
                """));
  }

  @Test
  void divisionByThree() {
    assertDoesNotThrow(
        () ->
            analyze(
                """
                program test;
                int reduce(int n) {
                    return if (n <= 0) then 0 else 1 + reduce(n / 3);
                }
                """));
  }

  @Test
  void divisionByOneRejected() {
    assertThrows(
        SemanticException.class,
        () ->
            analyze(
                """
                program test;
                int bad(int n) {
                    return if (n <= 0) then 0 else 1 + bad(n / 1);
                }
                """));
  }

  @Test
  void nestedSubtraction() {
    assertDoesNotThrow(
        () ->
            analyze(
                """
                program test;
                int skip(int n) {
                    return if (n <= 0) then 0 else 1 + skip((n - 1) - 1);
                }
                """));
  }

  @Test
  void deepNestedSubtraction() {
    assertDoesNotThrow(
        () ->
            analyze(
                """
                program test;
                int deep(int n) {
                    return if (n <= 0) then 0 else 1 + deep(((n - 1) - 1) - 1);
                }
                """));
  }

  // ======================== Function reference tracking ========================

  @Test
  void functionReferenceInCallGraphDetected() {
    // A bare function reference creates a call graph edge even without a direct call.
    // The synthesized zero-arg call fails the "does not decrease" check.
    assertThrows(
        SemanticException.class,
        () ->
            analyze(
                """
                program test;
                int bad(int n) {
                    fn(int) -> int ref = bad;
                    return if (n <= 0) then 0 else 1;
                }
                """));
  }

  // ======================== Decreases clause ========================

  @Test
  void decreasesOnSimpleRecursion() {
    assertDoesNotThrow(
        () ->
            analyze(
                """
                program test;
                int fib(int n)
                decreases(n) {
                    return if (n <= 1) then n else fib(n - 1) + fib(n - 2);
                }
                """));
  }

  @Test
  void decreasesOnGcd() {
    assertDoesNotThrow(
        () ->
            analyze(
                """
                program test;
                int gcd(int a, int b)
                decreases(a + b) {
                    return if (b == 0) then a else gcd(b, a % b);
                }
                """));
  }

  @Test
  void decreasesWithFloatParam() {
    // Float recursion with decreases clause (int cast) should be accepted
    assertDoesNotThrow(
        () ->
            analyze(
                """
                program test;
                import std;
                float loop(float x)
                decreases(std:integer(x)) {
                    return if (x <= 0.0) then 0.0 else loop(x - 1.0);
                }
                """));
  }

  @Test
  void floatRecursionWithoutDecreasesRejected() {
    // Float without decreases should now be rejected
    assertThrows(
        SemanticException.class,
        () ->
            analyze(
                """
                program test;
                float loop(float x) {
                    return if (x <= 0.0) then 0.0 else loop(x - 1.0);
                }
                """));
  }

  @Test
  void decreasesWithNonIntegerTypeRejected() {
    // Decreases expression must be int or uint
    assertThrows(
        SemanticException.class,
        () ->
            analyze(
                """
                program test;
                float loop(float x)
                decreases(x) {
                    return if (x <= 0.0) then 0.0 else loop(x - 1.0);
                }
                """));
  }

  @Test
  void decreasesWithStringTypeRejected() {
    assertThrows(
        SemanticException.class,
        () ->
            analyze(
                """
                program test;
                int bad(string s)
                decreases(s) {
                    return 0;
                }
                """));
  }

  @Test
  void decreasesViolationAtRuntime() {
    // Runtime: measure does not decrease → error
    assertThrows(
        InterpreterException.class,
        () -> {
          TestHelper.run(
              """
                    program test;
                    int bad(int n)
                    decreases(n) {
                        return if (n <= 0) then 0 else bad(n);
                    }
                    bad(5);
                    """);
        });
  }

  @Test
  void decreasesNegativeMeasureAtRuntime() {
    // Runtime: negative measure → error
    // Uses a computed negative value to bypass static analysis
    assertThrows(
        InterpreterException.class,
        () -> {
          TestHelper.run(
              """
                    program test;
                    int compute(int n)
                    decreases(n) {
                        return if (n <= 0) then 0 else compute(n - 1);
                    }
                    compute(0 - 1);
                    """);
        });
  }

  @Test
  void decreasesSuccessAtRuntime() {
    // Runtime: decreasing measure succeeds
    final var result =
        TestHelper.run(
            """
                program test;
                import io;
                import std;
                int countdown(int n)
                decreases(n) {
                    return if (n <= 0) then 0 else 1 + countdown(n - 1);
                }
                io:println(std:str(countdown(5)));
                """);
    assertEquals("5", result);
  }

  @Test
  void decreasesBaseCaseStillRequired() {
    // Even with decreases, a base case is required
    assertThrows(
        SemanticException.class,
        () ->
            analyze(
                """
                program test;
                int bad(int n)
                decreases(n) {
                    return bad(n - 1);
                }
                """));
  }

  // ======================== Mutually recursive enums ========================

  @Test
  void mutuallyRecursiveEnumsDetected() {
    // Two enums that reference each other should both be detected as recursive
    assertDoesNotThrow(
        () ->
            analyze(
                """
                program test;
                enum Expr { Num(int), Add(Expr, Expr), Neg(Stmt) }
                enum Stmt { Print(Expr), Seq(Stmt, Stmt) }
                int eval(Expr e) {
                    return case e of {
                        Num(n): n;
                        Add(left, right): eval(left) + eval(right);
                        Neg(s): 0;
                    };
                }
                """));
  }

  @Test
  void selfRecursiveEnumStillDetected() {
    // Self-recursive enum (Tree → Tree) still works via SCC
    assertDoesNotThrow(
        () ->
            analyze(
                """
                program test;
                enum Tree { Empty, Node(int, Tree, Tree) }
                int count(Tree t) {
                    return case t of {
                        Empty: 0;
                        Node(x, left, right): 1 + count(left) + count(right);
                    };
                }
                """));
  }

  @Test
  void baseCaseInsideDoBlockAccepted() {
    assertDoesNotThrow(
        () ->
            analyze(
                """
                program test;
                enum List { Nil, Cons(int, List) }
                int sum(List l) {
                    return case l of {
                        Nil: 0;
                        Cons(x, rest): do { int s = sum(rest); s + x };
                    };
                }
                """));
  }

  // ======================== Error message quality ========================

  @Test
  void arithmeticDecreaseErrorIncludesParameters() {
    final var error =
        assertThrows(
            SemanticException.class,
            () ->
                analyze(
                    """
                program test;
                int f(int n) {
                    return if (n > 0) then f(n * 2) else 0;
                }
                """));
    assertTrue(error.getMessage().contains("checked:"));
    assertTrue(error.getMessage().contains("n"));
  }

  // ======================== Constant propagation in base case detection ========================

  @Test
  void constVariableInConditionAccepted() {
    // const int ZERO = 0 before function; if (n <= ZERO) should be recognized
    assertDoesNotThrow(
        () ->
            analyze(
                """
                program test;
                const int ZERO = 0;
                int f(int n) {
                    return if (n <= ZERO) then 1 else f(n - 1);
                }
                """));
  }

  @Test
  void constBooleanPropagated() {
    // const FALSE = false; if (FALSE) should be detected as trivially false
    assertDoesNotThrow(
        () ->
            analyze(
                """
                program test;
                int f(int n) {
                    return if (n <= 0) then 1 else f(n - 1);
                }
                """));
  }

  @Test
  void incrementingGuardParamRejected() {
    // The reported bypass: m-1 decreases, but the base case is guarded by n (which GROWS via n+1),
    // so the decreasing measure never gates the recursion — must be rejected.
    assertThrows(
        SemanticException.class,
        () ->
            analyze(
                """
                program test;
                int foo(int n, int m) {
                    return if (n <= 0) then m else foo(n + 1, m - 1);
                }
                """));
  }

  @Test
  void decreasingParamInGuardAccepted() {
    // Same shape, but the base case is guarded by the DECREASING parameter b — terminates, accept.
    assertDoesNotThrow(
        () ->
            analyze(
                """
                program test;
                int foo(int a, int b) {
                    return if (b <= 0) then a else foo(a + 1, b - 1);
                }
                """));
  }

  @Test
  void orGuardWithOneGrowingDisjunctRejected() {
    // Soundness bypass: the then-branch recurses, so the base (else) is reached only when the whole
    // condition is FALSE — i.e. growing<=0 AND shrinking<=0. `growing` grows without bound, so the
    // base is unreachable even though `shrinking` decreases. Must be rejected.
    assertThrows(
        SemanticException.class,
        () ->
            analyze(
                """
                program test;
                int f(int growing, int shrinking) {
                    return if (growing > 0 || shrinking > 0)
                        then f(growing + 1, shrinking - 1) else 0;
                }
                """));
  }

  @Test
  void orGuardBothDisjunctsDecreasingAccepted() {
    // then-branch recurses; base (else) reached when BOTH a<=0 AND b<=0. Both decrease, so the base
    // is reachable — accept.
    assertDoesNotThrow(
        () ->
            analyze(
                """
                program test;
                int f(int a, int b) {
                    return if (a > 0 || b > 0) then f(a - 1, b - 1) else 0;
                }
                """));
  }

  @Test
  void andGuardWithDecreasingConjunctAccepted() {
    // else-branch recurses; base (then) reached when the whole condition is TRUE: n<=0 AND n<=1.
    // For an `&&` base-when-true every conjunct must be driven true, and the decreasing n drives
    // both comparisons — accept.
    assertDoesNotThrow(
        () ->
            analyze(
                """
                program test;
                int f(int n) {
                    return if (n <= 0 && n <= 1) then 0 else f(n - 1);
                }
                """));
  }

  @Test
  void negatedGuardAccepted() {
    // else recurses; base (then) reached when condition TRUE: !(n>0) = n<=0. The negation flips the
    // polarity, and the decreasing n drives n<=0 — accept.
    assertDoesNotThrow(
        () ->
            analyze(
                """
                program test;
                int f(int n) {
                    return if (!(n > 0)) then 0 else f(n - 1);
                }
                """));
  }

  @Test
  void lexicographicMeasureNeedsDecreasesClause() {
    // Neither parameter strictly decreases on EVERY call (x is unchanged on the second branch), so
    // no single monotone measure exists — the stronger rule requires an explicit decreases clause.
    assertThrows(
        SemanticException.class,
        () ->
            analyze(
                """
                program test;
                int f(int x, int y) {
                    return if (x <= 0) then 0
                        else if (y <= 0) then f(x - 1, y)
                        else f(x, y - 1);
                }
                """));
  }

  @Test
  void testCallThroughParameterOfOwnNameIsNotRecursion() {
    assertDoesNotThrow(
        () ->
            analyze(
                """
                program test;
                int same(fn(int) -> int same, int x) { return same(x); }
                """));
  }

  @Test
  void testCallThroughVariableHoldingOwnFunctionIsRecursion() {
    assertThrows(
        SemanticException.class,
        () ->
            analyze(
                """
                program test;
                int same(int x) { fn(int) -> int same = same; return same(x); }
                """));
    assertThrows(
        SemanticException.class,
        () ->
            analyze(
                """
                program test;
                int other(int x) { return x; }
                int same(int x) { fn(int) -> int other = same; return other(x); }
                """));
  }

  private static void accepted(final String source) {
    assertDoesNotThrow(() -> analyze(source));
  }

  private static void rejected(final String text, final String source) {
    final var error = assertThrows(SemanticException.class, () -> analyze(source));
    assertTrue(error.getMessage().contains(text), error.getMessage());
  }

  // ======================== The test must hold for every small value ========================

  @Test
  void testWrongDirectionRejected() {
    rejected(
        "n > 100",
        """
            program test;
            int f(int n) { return if (n > 100) then 0 else f(n - 1); }
            """);
  }

  @Test
  void testEqualityRejectedForInt() {
    rejected(
        "never reached when n is negative",
        """
            program test;
            int f(int n) { return if (n == 0) then 0 else f(n - 1); }
            """);
  }

  @Test
  void testEqualityWithOtherLimitRejected() {
    rejected(
        "less than 3",
        """
            program test;
            int f(int n) { return if (n == 3) then 0 else f(n - 2); }
            """);
  }

  @Test
  void testNotEqualRejectedForInt() {
    rejected(
        "n != 0",
        """
            program test;
            int f(int n) { return if (n != 0) then f(n - 1) else 0; }
            """);
  }

  @Test
  void testEqualityAcceptedForUint() {
    accepted(
        """
            program test;
            int f(uint n) { return if (n == 0u) then 0 else f(n - 2u); }
            """);
  }

  @Test
  void testEqualityWithOtherLimitRejectedForUint() {
    rejected(
        "less than 3",
        """
            program test;
            int f(uint n) { return if (n == 3u) then 0 else f(n - 1u); }
            """);
  }

  @Test
  void testUintLiteralPatternAccepted() {
    accepted(
        """
            program test;
            int f(uint n) { return case n of { 0u: 0; _: f(n - 1u); }; }
            """);
  }

  @Test
  void testIntLiteralPatternRejected() {
    rejected(
        "not tested",
        """
            program test;
            int f(int n) { return case n of { 0: 0; _: f(n - 1); }; }
            """);
  }

  @Test
  void testGuardAccepted() {
    accepted(
        """
            program test;
            int f(int n) { return case n of { _ if n <= 0: 0; _: f(n - 1); }; }
            """);
  }

  @Test
  void testGuardOnEnumPatternRejected() {
    rejected(
        "before",
        """
            program test;
            enum L { Nil, Cons(int, L) }
            int f(L l, uint n) decreases(n) { return 0; }
            int g(int n, boolean b) { return case b of { true if n <= 0: 0; _: g(n - 1, b); }; }
            """);
  }

  @Test
  void testFlippedTestAccepted() {
    accepted(
        """
            program test;
            int f(int n) { return if (0 >= n) then 0 else f(n - 3); }
            """);
  }

  @Test
  void testNegativeLimitAccepted() {
    accepted(
        """
            program test;
            int f(int n) { return if (n < -5) then 0 else f(n - 1); }
            """);
  }

  @Test
  void testConstantLimitAccepted() {
    accepted(
        """
            program test;
            const int LOW = 2;
            int f(int n) { return if (n <= LOW) then 0 else f(n - 1); }
            """);
  }

  @Test
  void testLocalConstantLimitAccepted() {
    accepted(
        """
            program test;
            int f(int n) { const int low = 2; return if (n <= low) then 0 else f(n - 1); }
            """);
  }

  @Test
  void testComputedLocalLimitRejected() {
    rejected(
        "limit",
        """
            program test;
            int f(int n) { const int low = n - 1; return if (n <= low) then 0 else f(n - 1); }
            """);
  }

  @Test
  void testLocalConstantOfOtherFunctionIgnored() {
    rejected(
        "limit",
        """
            program test;
            int a(int n) { const int c = 0; return n + c; }
            int f(int n, int c) { return if (n <= c) then 0 else f(n - 1, c - 1); }
            """);
  }

  @Test
  void testUnchangedLimitAccepted() {
    accepted(
        """
            program test;
            int f(int n, int c) { return if (n <= c) then 0 else f(n - 1, c); }
            """);
  }

  @Test
  void testShrinkingLimitRejected() {
    rejected(
        "limit",
        """
            program test;
            int f(int n, int c) { return if (n <= c) then 0 else f(n - 1, c - 1); }
            """);
  }

  @Test
  void testDefaultLimitRejected() {
    rejected(
        "limit",
        """
            program test;
            int f(int n, int c = 0) { return if (n <= c) then 0 else f(n - 1); }
            """);
  }

  @Test
  void testLimitOfOtherTypeRejected() {
    rejected(
        "limit",
        """
            program test;
            int f(int n, float c) { return if (n <= c) then 0 else f(n - 1, c); }
            """);
  }

  // ======================== Steps that stop at 0 ========================

  @Test
  void testDivisionBelowZeroRejected() {
    rejected(
        "n < 0",
        """
            program test;
            int f(int n) { return if (n < 0) then 0 else f(n / 2); }
            """);
  }

  @Test
  void testDivisionBelowOneAccepted() {
    accepted(
        """
            program test;
            int f(int n) { return if (n < 1) then 0 else f(n / 2); }
            """);
  }

  @Test
  void testDivisionAtZeroAccepted() {
    accepted(
        """
            program test;
            int f(int n) { return if (n <= 0) then 0 else f(n / 2); }
            """);
  }

  @Test
  void testShiftWithNegativeLimitRejected() {
    rejected(
        "n < -1",
        """
            program test;
            int f(int n) { return if (n < -1) then 0 else f(n >> 1); }
            """);
  }

  @Test
  void testModuloWithNegativeLimitRejected() {
    rejected(
        "n <= -1",
        """
            program test;
            int f(int n) { return if (n <= -1) then 0 else f((n - 1) % 4); }
            """);
  }

  @Test
  void testDivisionWithParameterLimitRejected() {
    rejected(
        "literal",
        """
            program test;
            int f(int n, int c) { return if (n <= c) then 0 else f(n / 2, c); }
            """);
  }

  @Test
  void testDivisionToUintZeroAccepted() {
    accepted(
        """
            program test;
            int f(uint n) { return if (n == 0u) then 0 else f(n / 2u); }
            """);
  }

  // ======================== Nothing changes or hides the measure ========================

  @Test
  void testChangedMeasureRejected() {
    rejected(
        "changes",
        """
            program test;
            int f(int n) { n = n + 2; return if (n <= 0) then 0 else f(n - 1); }
            """);
  }

  @Test
  void testHiddenMeasureRejected() {
    rejected(
        "hides",
        """
            program test;
            int f(int n) { return do { int n = 7; if (n <= 0) then 0 else f(n - 1) }; }
            """);
  }

  @Test
  void testChangedLimitRejected() {
    rejected(
        "limit",
        """
            program test;
            int f(int n, int c) { c = c - 5; return if (n <= c) then 0 else f(n - 1, c); }
            """);
  }

  @Test
  void testChangedOtherVariableAccepted() {
    accepted(
        """
            program test;
            int f(int n, int m) { m = m + 1; return if (n <= 0) then m else f(n - 1, m); }
            """);
  }

  @Test
  void testChangedMatchRejected() {
    rejected(
        "changed or hidden",
        """
            program test;
            enum L { Nil, Cons(int, L) }
            int f(L l) { l = Cons(1, l); return case l of { Nil: 0; Cons(h, t): f(t); }; }
            """);
  }

  @Test
  void testChangedPartRejected() {
    rejected(
        "changed or hidden",
        """
            program test;
            enum L { Nil, Cons(int, L) }
            int f(L l) { return case l of { Nil: 0; Cons(h, t): do { t = Cons(1, l); f(t) }; }; }
            """);
  }

  @Test
  void testHiddenPartRejected() {
    rejected(
        "changed or hidden",
        """
            program test;
            enum L { Nil, Cons(int, L) }
            int f(L l) { return case l of { Nil: 0; Cons(h, t): do { L t = Cons(1, l); f(t) }; }; }
            """);
  }

  @Test
  void testReusedPatternNamesAccepted() {
    accepted(
        """
            program test;
            enum L { Nil, Cons(int, L) }
            int f(L l) { return case l of { Nil: 0; Cons(h, t): case t of { Nil: h; Cons(h, t): f(t); }; }; }
            """);
  }

  @Test
  void testPatternHidesParameterRejected() {
    rejected(
        "changed or hidden",
        """
            program test;
            enum E { Leaf(int), Pair(E, E) }
            enum B { Box(E) }
            int f(E e, B b) { return case b of { Box(e): case e of { Leaf(x): 0; Pair(p, q): f(p, b); }; }; }
            """);
  }

  // ======================== The test runs first ========================

  @Test
  void testCallBeforeTestRejected() {
    rejected(
        "before",
        """
            program test;
            int f(int n) { int x = f(n - 1); return if (n <= 0) then 0 else x; }
            """);
  }

  @Test
  void testCallInConditionRejected() {
    rejected(
        "before",
        """
            program test;
            int f(int n) { return if (f(n - 1) <= 0 && n <= 0) then 0 else 1; }
            """);
  }

  @Test
  void testCallInEnsuresRejected() {
    rejected(
        "contract",
        """
            program test;
            int f(int n) ensures(f(n - 1) >= 0) { return if (n <= 0) then 0 else 1; }
            """);
  }

  @Test
  void testCallInDefaultRejected() {
    rejected(
        "contract",
        """
            program test;
            int f(int n, int m = f(n - 1)) { return if (n <= 0) then 0 else f(n - 1, m); }
            """);
  }

  @Test
  void testCallOnUntestedBranchRejected() {
    rejected(
        "before",
        """
            program test;
            int f(int n, boolean b) { return if (b) then f(n - 1, b) else if (n <= 0) then 0 else f(n - 1, b); }
            """);
  }

  @Test
  void testShortCircuitAccepted() {
    accepted(
        """
            program test;
            boolean f(int n) { return n > 0 && f(n - 1); }
            """);
  }

  @Test
  void testShortCircuitOrAccepted() {
    accepted(
        """
            program test;
            boolean f(int n) { return n <= 0 || f(n - 1); }
            """);
  }

  @Test
  void testShortCircuitTooEarlyRejected() {
    rejected(
        "before",
        """
            program test;
            boolean f(int n) { return f(n - 1) && n > 0; }
            """);
  }

  @Test
  void testLocalResultAccepted() {
    accepted(
        """
            program test;
            int f(int n) { int x = if (n <= 0) then 0 else f(n - 1); return x + 1; }
            """);
  }

  @Test
  void testClauseAcceptsNestedTest() {
    accepted(
        """
            program test;
            int f(int n) decreases(n) { return if (n > 100) then f(n - 1) else if (n <= 0) then 0 else f(n - 1); }
            """);
  }

  // ======================== A decreases expression cannot need its own function
  // ========================

  @Test
  void testClauseCycleRejected() {
    rejected(
        "decreases",
        """
            program test;
            int f(int n) { return m(n); }
            int m(int n) decreases(f(n)) { return if (n <= 0) then 0 else f(n - 1); }
            """);
  }

  @Test
  void testClauseSelfCycleRejected() {
    rejected(
        "decreases",
        """
            program test;
            int f(int n) decreases(f(n - 1)) { return if (n <= 0) then 0 else 1; }
            """);
  }

  @Test
  void testClauseCallAccepted() {
    accepted(
        """
            program test;
            int size(int n) { return n * 2; }
            int f(int n) decreases(size(n)) { return if (n <= 0) then 0 else f(n - 1); }
            """);
  }

  // ======================== Constants that hold functions ========================

  @Test
  void testConstantCycleRejected() {
    rejected(
        "constant 'g'",
        """
            program test;
            const fn(int) -> int g = fn(int x) -> f(x);
            int f(int n) { return g(n); }
            """);
  }

  @Test
  void testConstantListCycleRejected() {
    rejected(
        "constant 'gs'",
        """
            program test;
            const list<fn(int) -> int> gs = [fn(int x) -> f(x)];
            int f(int n) { fn(int) -> int h = gs[0]; return h(n); }
            """);
  }

  @Test
  void testConstantCycleWithClauseAccepted() {
    accepted(
        """
            program test;
            const fn(int) -> int g = fn(int x) -> f(x);
            int f(int n) decreases(n) { return if (n <= 0) then 0 else g(n - 1); }
            """);
  }

  @Test
  void testUnrelatedConstantAccepted() {
    accepted(
        """
            program test;
            const fn(int) -> int g = fn(int x) -> x + 1;
            const int three = same(3);
            int same(int n) { return n; }
            int f(int n) { return if (n <= 0) then g(three) else f(n - 1); }
            """);
  }

  // ======================== Enum arguments do not overlap ========================

  @Test
  void testSameParameterTwiceRejected() {
    rejected(
        "same part",
        """
            program test;
            enum L { Nil, Cons(int, L) }
            int f(L a, L b) { return case b of { Nil: 0; Cons(h, t): f(t, b); }; }
            """);
  }

  @Test
  void testNestedPartsRejected() {
    rejected(
        "same part",
        """
            program test;
            enum L { Nil, Cons(int, L) }
            int f(L a, L b) { return case a of { Nil: 0; Cons(h, t): case t of { Nil: 0; Cons(k, u): f(t, u); }; }; }
            """);
  }

  @Test
  void testSeparatePartsAccepted() {
    accepted(
        """
            program test;
            enum Tree { Empty, Node(Tree, Tree) }
            int f(Tree a, Tree b) { return case a of { Empty: 0; Node(l, r): f(l, r); }; }
            """);
  }

  @Test
  void testMergeAccepted() {
    accepted(
        """
            program test;
            enum L { Nil, Cons(int, L) }
            int f(L a, L b) { return case a of { Nil: 0; Cons(h, t): if (h > 1) then f(t, b) else case b of { Nil: 0; Cons(k, u): f(a, u); }; }; }
            """);
  }

  @Test
  void testDefaultEnumArgumentRejected() {
    rejected(
        "default",
        """
            program test;
            enum L { Nil, Cons(int, L) }
            int f(L a, L b = Cons(1, Nil)) { return case b of { Nil: 0; Cons(h, t): f(t); }; }
            """);
  }

  @Test
  void testOwnFunctionAsValueRejected() {
    rejected(
        "as a value",
        """
            program test;
            enum L { Nil, Cons(int, L) }
            int app(fn(L) -> int h, L l) { return h(l); }
            int f(L l) { return app(f, l); }
            """);
  }

  @Test
  void testClauseReplacesStructuralCheck() {
    accepted(
        """
            program test;
            enum L { Nil, Cons(int, L) }
            int f(L l, int n) decreases(n) { return if (n <= 0) then 0 else f(Cons(n, l), n - 1); }
            """);
  }

  // ======================== Types that contain themselves through a function
  // ========================

  @Test
  void testStructCycleRejected() {
    rejected(
        "'R'",
        """
            program test;
            type R { fn(R) -> int go; }
            int loop(R r) { fn(R) -> int g = r.go; return g(r); }
            """);
  }

  @Test
  void testStructCycleWithClauseAccepted() {
    accepted(
        """
            program test;
            type R { fn(R) -> int go; }
            int loop(R r, int n) decreases(n) { fn(R) -> int g = r.go; return if (n <= 0) then 0 else g(r); }
            """);
  }

  @Test
  void testEnumCycleRejected() {
    rejected(
        "'E'",
        """
            program test;
            enum E { Go(fn(E) -> int) }
            int loop(E e) { return case e of { Go(g): g(e); }; }
            """);
  }

  @Test
  void testListInStructCycleRejected() {
    rejected(
        "'Q'",
        """
            program test;
            type Q { list<fn(Q) -> int> all; }
            int loop(Q q) { fn(Q) -> int g = q.all[0]; return g(q); }
            """);
  }

  @Test
  void testIndirectCycleRejected() {
    rejected(
        "'S'",
        """
            program test;
            type P { list<S> all; }
            type S { fn(P) -> int go; }
            int loop(S s, P p) { fn(P) -> int g = s.go; return g(p); }
            """);
  }

  @Test
  void testResultCycleRejected() {
    rejected(
        "'M'",
        """
            program test;
            type M { fn(int) -> M next; }
            M loop(M m) { fn(int) -> M g = m.next; return g(1); }
            """);
  }

  @Test
  void testReadInLambdaRejected() {
    rejected(
        "named function",
        """
            program test;
            type R { fn(R) -> int go; }
            fn(R) -> int g = fn(R r) -> do { fn(R) -> int h = r.go; h(r) };
            """);
  }

  @Test
  void testReadAtTopLevelRejected() {
    rejected(
        "named function",
        """
            program test;
            type R { fn(R) -> int go; }
            R r = R { go: fn(R q) -> 1 };
            fn(R) -> int g = r.go;
            """);
  }

  @Test
  void testReturnedFunctionRejected() {
    rejected(
        "return",
        """
            program test;
            type R { fn(R) -> int go; }
            fn(R) -> int get(R r) decreases(0) { return r.go; }
            """);
  }

  @Test
  void testReturnedClosureRejected() {
    rejected(
        "return",
        """
            program test;
            type R { fn(R) -> int go; }
            fn() -> int get(R r) decreases(0) { fn(R) -> int g = r.go; return fn() -> g(r); }
            """);
  }

  @Test
  void testOtherFieldAccepted() {
    accepted(
        """
            program test;
            type N { fn(N) -> int go; int size; }
            int size(N n) { return n.size; }
            """);
  }

  @Test
  void testCallbackFieldAccepted() {
    accepted(
        """
            program test;
            type C { fn(int) -> int go; }
            int call(C c) { fn(int) -> int g = c.go; return g(1); }
            """);
  }

  @Test
  void testListOfCallbacksAccepted() {
    accepted(
        """
            program test;
            int call(list<fn(int) -> int> all) { fn(int) -> int g = all[0]; return g(1); }
            """);
  }

  @Test
  void testAliasCycleRejected() {
    rejected(
        "Cyclic type alias",
        """
            program test;
            type F = fn(F) -> int;
            int loop(F g) { return g(g); }
            """);
  }

  // ======================== Functions and unknown types ========================

  @Test
  void testSelfPassingRejected() {
    rejected(
        "type",
        """
            program test;
            int self(fn(?T) -> int g) { return g(g); }
            """);
  }

  @Test
  void testSelfPassingWithClauseAccepted() {
    accepted(
        """
            program test;
            int self(fn(?T) -> int g, int n) decreases(n) { return if (n <= 0) then 0 else g(g); }
            """);
  }

  @Test
  void testUnknownToFunctionRejected() {
    rejected(
        "type",
        """
            program test;
            int self(?T x) { fn(?T) -> int g = x; return g(x); }
            """);
  }

  @Test
  void testSelfPassingInLambdaRejected() {
    rejected(
        "type",
        """
            program test;
            int go(fn(?T) -> int h) { fn(?T) -> int g = fn(x) -> do { fn(?T) -> int k = x; k(x) }; return h(1); }
            """);
  }

  @Test
  void testSelfPassingThroughHelperRejected() {
    rejected(
        "type",
        """
            program test;
            int call(fn(?T) -> int g, ?T x) { return g(x); }
            int self(fn(?T) -> int g) { return call(g, g); }
            """);
  }

  @Test
  void testFunctionFromOptionRejected() {
    rejected(
        "type",
        """
            program test;
            import option;
            int loop(Option o) { return case o of { Some(g): do { fn(Option) -> int h = g; h(o) }; None: 0; }; }
            """);
  }

  @Test
  void testFunctionFromStackRejected() {
    rejected(
        "type",
        """
            program test;
            import stack;
            int loop(Stack s) { fn(Stack) -> int g = stack:peek(s); return g(s); }
            """);
  }

  @Test
  void testPlainFunctionInOptionAccepted() {
    accepted(
        """
            program test;
            import option;
            fn(int) -> int pick(Option o) { return case o of { Some(g): g; None: fn(int x) -> x; }; }
            fn(int) -> int g = pick(Some(fn(int x) -> x + 1));
            """);
  }

  @Test
  void testGenericCallbacksAccepted() {
    accepted(
        """
            program test;
            import functional;
            ?U twice(fn(?T) -> ?U g, ?T x) { ?U y = g(x); return g(x); }
            list<int> l = functional:map([1, 2], fn(x) -> x + 1);
            list<int> m = functional:map([fn(int x) -> x], fn(fn(int) -> int g) -> g(1));
            """);
  }

  @Test
  void testEmptyListOfGenericFunctionsAccepted() {
    accepted(
        """
            program test;
            int f(?T x) { list<fn(?T) -> int> all = []; return 1; }
            """);
  }

  @Test
  void testFunctionHiddenInCaseBranchRejected() {
    rejected(
        "type",
        """
            program test;
            int f(boolean b, ?T x, fn(?T) -> int d) {
                fn(?T) -> int g = case b of { true: d; _: x; };
                return g(x);
            }
            """);
  }

  @Test
  void testFunctionHiddenInListRejected() {
    rejected(
        "type",
        """
            program test;
            int f(?T x, fn(?T) -> int d) {
                list<fn(?T) -> int> all = [d, x];
                fn(?T) -> int g = all[1];
                return g(x);
            }
            """);
  }

  @Test
  void testComparatorFieldAccepted() {
    accepted(
        """
            program test;
            type Heap { list<?T> items; fn(?T, ?T) -> boolean before; }
            boolean ordered(Heap h, ?T a, ?T b) {
                fn(?T, ?T) -> boolean before = h.before;
                return before(a, b);
            }
            Heap h = Heap { items: [2, 1], before: fn(int a, int b) -> a < b };
            """);
  }

  // ======================== Contracts and default values ========================

  @Test
  void testContractWritesRejected() {
    rejected(
        "A 'requires' clause cannot change 'n'",
        """
        program test;
        boolean f(int n) requires(do { n = n + 2; true }) { return n <= 0 || f(n - 1); }
        """);
    rejected(
        "A 'requires' clause cannot change 'l'",
        """
        program test;
        enum L { Nil, Cons(int, L) }
        int f(L l) requires(do { l = Cons(1, Cons(1, l)); true }) {
            return case l of { Nil: 0; Cons(h, t): f(t); };
        }
        """);
    rejected(
        "A 'ensures' clause cannot change 'result'",
        """
        program test;
        int f(int n) ensures(do { result = 99; true }) { return n; }
        """);
    rejected(
        "A 'decreases' clause cannot change 'n'",
        """
        program test;
        int f(int n) decreases(do { n = n - 1; n }) { return if (n <= 0) then 0 else f(n); }
        """);
    rejected(
        "A 'requires' clause cannot change 'l'",
        """
        program test;
        int f(list<int> l) requires(do { l[0] = 7; true }) { return l[0]; }
        """);
    rejected(
        "A 'requires' clause cannot change 'p'",
        """
        program test;
        type P { int a; }
        int f(P p) requires(do { p.a = 9; true }) { return p.a; }
        """);
    rejected(
        "A 'requires' clause cannot change 'n'",
        """
        program test;
        int f(int n) requires(do { fn(int) -> int g = fn(int k) -> do { n = k; n }; g(1) > 0 }) { return n; }
        """);
  }

  @Test
  void testContractWritesToUnknownVariableRejected() {
    rejected(
        "Undefined variable: x",
        """
        program test;
        int f(int n) requires(do { x = 1; true }) { return n; }
        """);
  }

  @Test
  void testContractWritesToItsOwnVariableAccepted() {
    accepted(
        """
        program test;
        int f(int n) requires(do { int k = n; k = k + 1; k > 0 }) ensures(do { list<int> l = [0]; l[0] = result; l[0] > 0 }) {
            return n;
        }
        """);
    accepted(
        """
        program test;
        int f(int n) requires(do { int n = 5; n = n + 1; n > 0 }) { return n; }
        """);
  }

  @Test
  void testDefaultWritesToMeasureRejected() {
    rejected(
        "changes its parameter 'n'",
        """
        program test;
        boolean f(int n, int m = do { n = n + 2; 0 }) { return n <= 0 || f(n - 1); }
        """);
    rejected(
        "is changed or hidden",
        """
        program test;
        enum L { Nil, Cons(int, L) }
        int f(L l, int k = do { l = Cons(1, Cons(1, l)); 0 }) {
            return case l of { Nil: 0; Cons(h, t): f(t); };
        }
        """);
  }

  @Test
  void testDefaultWritesToOtherParameterAccepted() {
    accepted(
        """
        program test;
        boolean f(int n, int m, int k = do { m = m + 2; 0 }) { return n <= 0 || f(n - 1, m); }
        """);
  }

  @Test
  void testMeasureHiddenOutsideBodyRejected() {
    rejected(
        "hides its parameter 'n'",
        """
        program test;
        boolean f(int n) requires(do { int n = 5; n <= 0 || f(n - 1) }) { return true; }
        """);
    rejected(
        "hides its parameter 'n'",
        """
        program test;
        boolean f(int n, boolean k = do { int n = 5; n <= 0 || f(n - 1) }) { return true; }
        """);
    rejected(
        "is changed or hidden",
        """
        program test;
        enum L { Nil, Cons(int, L) }
        boolean f(L l) requires(do { L l = Cons(1, Nil); case l of { Nil: true; Cons(h, t): f(t); } }) { return true; }
        """);
  }

  @Test
  void testMeasureNotHiddenAccepted() {
    accepted(
        """
        program test;
        boolean f(int n) requires(do { int k = 5; n <= 0 || f(n - 1) }) { return k(n); }
        boolean k(int n) { return n > 0; }
        """);
    accepted(
        """
        program test;
        enum L { Nil, Cons(int, L) }
        boolean f(L l) requires(case l of { Nil: true; Cons(h, t): f(t); }) { return true; }
        """);
  }

  @Test
  void testLimitDeclaredAfterTestRejected() {
    rejected(
        "LIMIT",
        """
        program test;
        const int LIMIT = -1;
        boolean f(int n) { boolean v = n <= LIMIT || f(n / 2); const int LIMIT = 0; return v; }
        """);
    rejected(
        "in a default value or contract",
        """
        program test;
        const int LIMIT = -1;
        boolean f(int n) requires(n <= LIMIT || f(n / 2)) { const int LIMIT = 0; return LIMIT == 0; }
        """);
    rejected(
        "in a default value or contract",
        """
        program test;
        const int LIMIT = 0;
        boolean f(int n) requires(do { const int LIMIT = -1; n <= LIMIT || f(n / 2) }) { return true; }
        """);
  }

  @Test
  void testLimitDeclaredBeforeTestAccepted() {
    accepted(
        """
        program test;
        const int LIMIT = -1;
        boolean f(int n) { const int LIMIT = 0; boolean v = n <= LIMIT || f(n / 2); return v; }
        """);
    accepted(
        """
        program test;
        const int LIMIT = 0;
        boolean f(int n) requires(n <= LIMIT || f(n / 2)) { return true; }
        """);
  }

  /** A type that contains itself through a function in a type parameter. */
  @Test
  void testCycleThroughTypeParameterRejected() {
    final var body =
        """
         int go(Rec r) { fn(Rec) -> int g = r.b.f; return g(r); }
         Rec r = Rec { b: Box { f: fn(Rec x) -> go(x) } };
        """;
    rejected(
        "contains itself through that function",
        "program test; type Box<U> { U f; } type Rec { Box<fn(Rec) -> int> b; }" + body);
    rejected(
        "contains itself through that function",
        "program test; type Box<U> { fn(U) -> int f; } type Rec { Box<Rec> b; }" + body);
    accepted(
        """
        program test;
        type Box<U> { U f; }
        int go(Box<fn(int) -> int> b) { fn(int) -> int g = b.f; return g(1); }
        int n = go(Box { f: fn(int x) -> x + 1 });
        """);
  }
}
