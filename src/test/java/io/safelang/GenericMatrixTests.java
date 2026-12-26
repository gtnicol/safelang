package io.safelang;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.safelang.compiler.c.CBuildDriver;
import io.safelang.interpreter.BinaryDispatcher;
import io.safelang.runtime.Capabilities;
import io.safelang.runtime.SAFEValue;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Compares the generic library functions on C with the interpreter, for several types of values.
 */
class GenericMatrixTests {

  /** A type, three values from large to small to middle, and an expression that orders two. */
  private record Kind(
      String name, String type, String large, String small, String middle, String less) {

    String fill(final String text) {
      return text.replace("$N", name)
          .replace("$T", type)
          .replace("$A", large)
          .replace("$B", small)
          .replace("$C", middle)
          .replace("$L", "fn(" + type + " a, " + type + " b) -> " + less);
    }
  }

  private static final List<Kind> NUMBERS =
      List.of(
          new Kind("int", "int", "3", "1", "2", "a < b"),
          new Kind("float", "float", "2.5", "0.5", "1.5", "a < b"));

  private static final List<Kind> OTHERS =
      List.of(
          new Kind("string", "string", "\"ccc\"", "\"a\"", "\"bb\"", "std:len(a) < std:len(b)"),
          new Kind("list", "list<int>", "[3, 3]", "[1]", "[2]", "a[0] < b[0]"),
          new Kind(
              "point",
              "Point",
              "Point { x: 3, name: \"c\" }",
              "Point { x: 1, name: \"a\" }",
              "Point { x: 2, name: \"b\" }",
              "a.x < b.x"));

  private static final String HEADER =
      """
      program matrix;
      import io;
      import std;
      import collections;
      import functional;
      import option;
      import queue;
      import result;
      import sorting;
      import stack;
      import tree;
      type Point { int x; string name; }
      list<?T> ordered(list<?T> items) { return collections:sort(items); }
      """;

  private static final String COLLECTIONS =
      """
      const list<$T> items_$N = [$A, $B, $C, $B];
      io:println(collections:append(items_$N, $A));
      io:println(collections:remove(items_$N, 1));
      io:println(collections:slice(items_$N, 1, 3));
      io:println(collections:reverse(items_$N));
      io:println(collections:size(items_$N));
      io:println(collections:any(items_$N, $B));
      io:println(collections:all(items_$N, $B));
      io:println(collections:count(items_$N, $B));
      io:println(collections:unique(items_$N));
      const map<string, $T> named_$N = {"a": $A, "b": $B};
      io:println(collections:contains(named_$N, "a"));
      io:println(collections:keys(named_$N));
      io:println(collections:values(named_$N));
      io:println(items_$N);
      """;

  private static final String FUNCTIONAL =
      """
      const list<$T> items_$N = [$A, $B, $C];
      io:println(functional:map(items_$N, fn($T v) -> [v, v]));
      io:println(functional:map([1, 2], fn(int v) -> $A));
      io:println(functional:map(items_$N, fn(v) -> v));
      io:println(functional:filter(items_$N, fn($T v) -> v == $B));
      io:println(functional:fold(items_$N, 0, fn(int sum, $T v) -> sum + 1));
      io:println(functional:fold(items_$N, $C, fn($T last, $T v) -> v));
      io:println(functional:flatmap(items_$N, fn($T v) -> [v, $A]));
      io:println(functional:converge($A, fn($T v) -> $B, 5));
      functional:each(items_$N, fn($T v) -> io:println(v));
      """;

  private static final String SORTING =
      """
      const list<$T> items_$N = [$A, $B, $C, $B];
      io:println(sorting:selection(items_$N, $L));
      io:println(sorting:insertion(items_$N, $L));
      io:println(sorting:quicksort(items_$N, $L));
      io:println(sorting:mergesort(items_$N, $L));
      io:println(sorting:timsort(items_$N, $L));
      io:println(sorting:sorted(items_$N, $L));
      io:println(sorting:sorted(sorting:mergesort(items_$N, $L), $L));
      """;

  private static final String CONTAINERS =
      """
      const $T some_$N = option:unwrap(option:Some($A), $B);
      const $T none_$N = option:unwrap(None, $B);
      io:println(some_$N);
      io:println(none_$N);
      io:println(option:Some($A));
      io:println(option:present(option:Some($A)));
      const $T good_$N = result:unwrap(result:Ok($A), $B);
      const $T bad_$N = result:unwrap(result:Err("no"), $B);
      io:println(good_$N);
      io:println(bad_$N);
      io:println(result:failed(result:Ok($A)));
      const stack:Stack pushed_$N = stack:push(stack:push(stack:create(), $A), $B);
      const $T top_$N = stack:peek(pushed_$N);
      const $T below_$N = stack:peek(stack:pop(pushed_$N));
      io:println(top_$N);
      io:println(below_$N);
      io:println(stack:depth(pushed_$N));
      io:println(stack:blank(pushed_$N));
      const queue:Queue queued_$N = queue:enqueue(queue:enqueue(queue:create(), $A), $B);
      const $T front_$N = queue:front(queued_$N);
      const $T next_$N = queue:front(queue:dequeue(queued_$N));
      io:println(front_$N);
      io:println(next_$N);
      io:println(queue:blank(queued_$N));
      """;

  /** Functions that order their values, which only numbers allow. */
  private static final String ORDER =
      """
      const list<$T> order_$N = [$A, $B, $C];
      io:println(collections:sort(order_$N));
      io:println(collections:minimum(order_$N));
      io:println(collections:maximum(order_$N));
      io:println(sorting:mergesort(order_$N, sorting:ascending));
      io:println(sorting:mergesort(order_$N, sorting:descending));
      const tree:Tree full_$N = tree:insert(tree:insert(tree:insert(Empty, $C), $A), $B);
      io:println(full_$N);
      io:println(tree:find(full_$N, $A));
      io:println(tree:smallest(full_$N));
      io:println(tree:largest(full_$N));
      io:println(tree:count(full_$N));
      io:println(tree:blank(full_$N));
      io:println(tree:drop(full_$N, $C));
      io:println(tree:merge(full_$N, tree:insert(Empty, $B)));
      """;

  @TempDir Path directory;

  private record Outcome(int status, String output) {}

  @BeforeAll
  static void setup() throws Exception {
    try {
      final var process = new ProcessBuilder(CBuildDriver.resolveCompiler(), "--version").start();
      Assumptions.assumeTrue(process.waitFor() == 0, "C compiler not available");
    } catch (final IOException exception) {
      Assumptions.abort("C compiler not available");
    }
  }

  private static Outcome execute(final Path binary) throws Exception {
    final var process = new ProcessBuilder(binary.toString()).redirectErrorStream(true).start();
    final var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    return new Outcome(process.waitFor(), output.stripTrailing());
  }

  private Outcome run(final String source) throws Exception {
    final var file = directory.resolve("matrix.safe").toString();
    return execute(
        SafeRuntime.build(source, file, false, List.of(), Capabilities.all()).toAbsolutePath());
  }

  private void parity(final String text, final List<Kind> kinds) throws Exception {
    final var source = new StringBuilder(HEADER);
    for (final var kind : kinds) source.append(kind.fill(text));
    final var expected = TestHelper.run(source.toString());
    assertEquals(new Outcome(0, expected), run(source.toString()));
  }

  private static List<Kind> all() {
    final var kinds = new ArrayList<>(NUMBERS);
    kinds.addAll(OTHERS);
    return kinds;
  }

  @Test
  void testCollections() throws Exception {
    parity(COLLECTIONS, all());
  }

  @Test
  void testFunctional() throws Exception {
    parity(FUNCTIONAL, all());
  }

  @Test
  void testSorting() throws Exception {
    parity(SORTING, all());
  }

  @Test
  void testContainers() throws Exception {
    parity(CONTAINERS, all());
  }

  @Test
  void testOrder() throws Exception {
    parity(ORDER, NUMBERS);
  }

  /** Values that a function cannot order stop the program with the interpreter's message. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "collections:minimum([\"b\", \"a\"])",
        "collections:maximum([[1], [2]])",
        "ordered([[1], [2]])",
        "sorting:mergesort([\"b\", \"a\"], sorting:ascending)",
        "tree:insert(tree:insert(Empty, \"b\"), \"a\")"
      })
  void testRefused(final String call) throws Exception {
    final var source = HEADER + "io:println(" + call + ");\n";
    final var failure = assertThrows(SAFEException.class, () -> TestHelper.run(source));
    assertEquals(new Outcome(1, failure.getMessage()), run(source));
  }

  /** C and Wasm calculate with the declared type, so a value of another type stops the program. */
  @ParameterizedTest
  @CsvSource({
    "string, 'option:unwrap(option:Some(1), \"a\")', Expected string but got int",
    "int, 'option:unwrap(option:Some(\"a\"), 1)', Expected int but got string",
    "list<int>, 'option:unwrap(option:Some(1.5), [1])', Expected list<int> but got float"
  })
  void testWrongType(final String type, final String call, final String message) throws Exception {
    final var source = HEADER + "const " + type + " value = " + call + ";\nio:println(value);\n";
    assertEquals(new Outcome(1, message), run(source));
    assertEquals("failed: " + message, Target.WASM.run(directory, source));
  }

  /** The value decides which number the result is. */
  @Test
  void testNumber() throws Exception {
    final var source =
        """
        program number;
        import io;
        import math;
        ?T size(?T value) { return math:abs(value); }
        io:println(size(0 - 1));
        io:println(size(0.0 - 1.5));
        """;
    assertEquals(new Outcome(0, TestHelper.run(source)), run(source));
  }

  /** Wasm has no int of this size. */
  @ParameterizedTest
  @ValueSource(strings = {"int", "int|float"})
  void testSmallest(final String type) throws Exception {
    final var outcome =
        run(
            """
            program smallest;
            import io;
            import math;
            %s value = 0 - 9223372036854775807 - 1;
            io:println(math:abs(value));
            """
                .formatted(type));
    assertEquals(1, outcome.status());
    assertTrue(outcome.output().contains("Integer overflow: abs("), outcome.output());
  }

  /** Wasm rejects this one, so it is not in the conformance programs. */
  @Test
  void testField() throws Exception {
    parity(
        "io:println(functional:map([Point { x: 1, name: \"a\" }], fn(p) -> p.name));\n",
        NUMBERS.subList(0, 1));
  }

  private static String calculate(
      final String operator, final SAFEValue left, final SAFEValue right) {
    try {
      return BinaryDispatcher.dispatch(operator, left, right).toString();
    } catch (final RuntimeException exception) {
      return exception.getMessage();
    }
  }

  /** The values and operators are in the same order as in {@code generic.c}. */
  @Test
  void testOperators() throws Exception {
    final var values =
        List.of(
            SAFEValue.ofInt(7),
            SAFEValue.ofInt(0),
            SAFEValue.ofInt(-3),
            SAFEValue.ofInt(Long.MAX_VALUE),
            SAFEValue.ofUint(5),
            SAFEValue.ofUint(0),
            SAFEValue.ofFloat(2.5),
            SAFEValue.ofFloat(0.0),
            SAFEValue.ofFloat(Double.NaN),
            SAFEValue.ofString("ab"),
            SAFEValue.ofString("b"),
            SAFEValue.ofString("12"),
            SAFEValue.ofString("-4"),
            SAFEValue.ofFloat(-1e30),
            SAFEValue.ofBoolean(true),
            SAFEValue.ofList(List.of(SAFEValue.ofInt(7))));
    final var operators =
        List.of(
            "+", "-", "*", "/", "%", "&", "|", "^", "<<", ">>", "==", "!=", "<", "<=", ">", ">=",
            "in");
    final var expected = new StringBuilder();
    for (final var operator : operators) {
      for (int i = 0; i < values.size(); i++) {
        for (int j = 0; j < values.size(); j++) {
          final var result = calculate(operator, values.get(i), values.get(j));
          expected.append("%s %d %d: %s\n".formatted(operator, i, j, result));
        }
      }
    }
    SafeMain.extractRuntime(directory);
    final var source = directory.resolve("generic.c");
    Files.copy(Path.of("src/test/c/generic.c"), source);
    final var binary = directory.resolve("generic");
    CBuildDriver.build(source, binary);
    assertEquals(new Outcome(0, expected.toString().stripTrailing()), execute(binary));
  }
}
