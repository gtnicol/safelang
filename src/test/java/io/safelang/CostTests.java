package io.safelang;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.safelang.compiler.c.CBuildDriver;
import io.safelang.compiler.wasm.WasmPipeline;
import io.safelang.runtime.Capabilities;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** Checks how the cost of using a collection grows with its size. */
class CostTests {

  /** Fails if passing, assigning, capturing or returning a list depends on its size. */
  private static final String SHARE =
      """
      program share;
      import io;
      int at(list<int> v, int i) { return v[i]; }
      list<int> same(list<int> v) { return v; }
      int go(list<int> a) {
        int t = 0;
        for i in 0..20000 {
          list<int> b = a;
          list<int> c = same(b);
          fn() -> int f = fn() -> c[0];
          t = t + at(c, 1) + f();
        }
        return t;
      }
      io:println(go(0..%d));
      """;

  /** Writes to every element of a list that nothing else holds. */
  private static final String WRITE =
      """
      program write;
      import io;
      int go(int n) {
        list<int> a = 0..n;
        for i in 0..n { a[i] = i + 1; }
        return a[n];
      }
      io:println(go(%d));
      """;

  /** Writes to every element of a list inside a list inside a struct. */
  private static final String NEST =
      """
      program nest;
      import io;
      type Box { list<list<int>> rows; }
      int go(int n) {
        Box b = Box { rows: [0..n] };
        for i in 0..n { b.rows[0][i] = i + 1; }
        return b.rows[0][n];
      }
      io:println(go(%d));
      """;

  /** Builds lists one element at a time. */
  private static final String APPEND =
      """
      program build;
      import io;
      import collections;
      int go(int n) {
        list<int> a = [];
        list<int> b = [];
        for i in 1..n {
          a = collections:append(a, i);
          b = if (i %% 2 == 0) then collections:append(b, i) else b;
        }
        return collections:size(a) + collections:size(b);
      }
      io:println(go(%d));
      """;

  /** Fills maps with each kind of key and looks up every entry. */
  private static final String MAP =
      """
      program maps;
      import io;
      import std;
      int go(int n) {
        map<int, int> a = {};
        map<string, int> b = {};
        map<float, int> c = {};
        for i in 1..n {
          a[i] = i;
          b[`${i}`] = i;
          c[std:decimal(i)] = i;
        }
        int t = 0;
        for i in 1..n { t = t + a[i] + b[`${i}`] + c[std:decimal(i)]; }
        return t;
      }
      io:println(go(%d));
      """;

  /** Adds different numbers to a set. */
  private static final String SET =
      """
      program sets;
      import io;
      import collections;
      int go(int n) {
        set<int> a = #{0};
        for i in 1..n { a = collections:add(a, i); }
        return collections:size(a);
      }
      io:println(go(%d));
      """;

  /** Builds texts one character at a time. */
  private static final String TEXT =
      """
      program text;
      import io;
      import std;
      type Page { string text; }
      string x = "";
      Page page = Page { text: "" };
      for i in 1..%d {
        x = if (i %% 2 == 0) then x + "a" + "b" else x + (i %% 10);
        page.text = page.text + "x";
      }
      io:println(std:len(x) - std:len(x) + std:len(page.text) - std:len(page.text));
      """;

  /** Writes small texts to one file. */
  private static final String SAVE =
      """
      program save;
      import file;
      import io;
      const int n = %d;
      io:println(case file:open("PLACE", "w") of {
        Ok(f): do { for i in 1..n { file:save(f, "some text"); } file:close(f); "done" };
        Err(e): e;
      });
      """;

  @TempDir Path directory;

  @FunctionalInterface
  private interface Runner {
    String run(String source) throws Exception;
  }

  @FunctionalInterface
  private interface Builder {
    Runner build(String source);
  }

  /** The shortest of several runs, in milliseconds. */
  private static double time(final Runner runner, final String source) throws Exception {
    var best = Double.MAX_VALUE;
    for (int i = 0; i < 5; i++) {
      final var start = System.nanoTime();
      runner.run(source);
      best = Math.min(best, (System.nanoTime() - start) / 1e6);
    }
    return best;
  }

  private static void growth(
      final Runner runner, final String program, final int small, final int large, final int limit)
      throws Exception {
    final var before = time(runner, program.formatted(small));
    final var after = time(runner, program.formatted(large));
    assertTrue(after < before * limit, "%.1f ms, then %.1f ms".formatted(before, after));
  }

  @Test
  void testSharingInterpreter() throws Exception {
    growth(TestHelper::run, SHARE, 200, 20000, 2);
  }

  @Test
  void testSharingVM() throws Exception {
    growth(TestHelper::bytecode, SHARE, 200, 20000, 2);
  }

  @Test
  void testSharingJVM() throws Exception {
    growth(TestHelper::jvm, SHARE, 200, 20000, 2);
  }

  @Test
  void testWritingInterpreter() throws Exception {
    growth(TestHelper::run, WRITE, 10000, 100000, 15);
  }

  @Test
  void testWritingVM() throws Exception {
    growth(TestHelper::bytecode, WRITE, 10000, 100000, 15);
  }

  @Test
  void testWritingJVM() throws Exception {
    growth(TestHelper::jvm, WRITE, 10000, 100000, 15);
  }

  @Test
  void testNestingInterpreter() throws Exception {
    growth(TestHelper::run, NEST, 10000, 100000, 15);
  }

  @Test
  void testNestingVM() throws Exception {
    growth(TestHelper::bytecode, NEST, 10000, 100000, 15);
  }

  @Test
  void testNestingJVM() throws Exception {
    growth(TestHelper::jvm, NEST, 10000, 100000, 15);
  }

  @Test
  void testAppendingInterpreter() throws Exception {
    growth(TestHelper::run, APPEND, 10000, 100000, 15);
  }

  @Test
  void testAppendingVM() throws Exception {
    growth(TestHelper::bytecode, APPEND, 10000, 100000, 15);
  }

  @Test
  void testAppendingJVM() throws Exception {
    growth(TestHelper::jvm, APPEND, 10000, 100000, 15);
  }

  /** Compiles once per size, so that only the program itself is timed. */
  private void compiled(
      final Builder builder,
      final String program,
      final int small,
      final int large,
      final int limit)
      throws Exception {
    final var before = time(builder.build(program.formatted(small)), "");
    final var after = time(builder.build(program.formatted(large)), "");
    assertTrue(after < before * limit, "%.1f ms, then %.1f ms".formatted(before, after));
  }

  private Runner c(final String source) {
    final var file = directory.resolve("p" + source.hashCode() + ".safe").toString();
    final var binary = SafeRuntime.build(source, file, false, List.of(), Capabilities.all());
    return ignored -> {
      final var process = new ProcessBuilder(binary.toAbsolutePath().toString()).start();
      final var output = new String(process.getInputStream().readAllBytes());
      assertEquals(0, process.waitFor());
      return output;
    };
  }

  private static Runner wasm(final String source) {
    final var parsed = SafeRuntime.parse(source, "program.safe", false);
    final var artifact =
        new WasmPipeline(parsed.registry(), Capabilities.all()).compile(parsed.program());
    return ignored -> WasmPipeline.run(artifact, WasmPipeline.RunOptions.permissive());
  }

  private static void requireWasm() throws Exception {
    try {
      Assumptions.assumeTrue(
          new ProcessBuilder("wasmtime", "--version").start().waitFor() == 0,
          "wasmtime not available");
    } catch (final IOException exception) {
      Assumptions.abort("wasmtime not available");
    }
  }

  /** Shares and then writes many times over, in every way that makes a copy. */
  private static final String REPEAT =
      """
      program repeat;
      import io;
      import collections;

      type Box { list<list<int>> rows; map<int, int> counts; }

      int first(list<int> v) { v[0] = 9; return v[0]; }
      list<int> same(list<int> v) { return v; }

      int repeat(int times) {
        list<int> a = 0..500;
        map<int, list<int>> m = {1: a, 2: a};
        Box box = Box { rows: [a, a], counts: {1: 1} };
        int total = 0;
        for i in 1..times {
          list<int> b = a;
          b[0] = i;
          map<int, list<int>> n = m;
          n[1][0] = i;
          Box c = box;
          c.rows[1][0] = i;
          c.counts[1] = i;
          list<Box> boxes = [c, box];
          boxes = collections:append(boxes, c);
          for x in boxes { x.rows[0][0] = i; total = total + x.rows[0][0]; }
          fn(int) -> int f = fn(int v) -> do { b[1] = v; b[1] + a[1] };
          total = total + first(a) + f(i) + collections:size(collections:append(a, i));
          total = total + same(collections:append(a, i))[0];
          list<int> d = do { list<int> e = a; e[0] = i; e };
          total = total + d[0];
          collections:append(a, i);
        }
        return total - total;
      }
      io:println(repeat(%d));
      """;

  /** Creates and drops values inside library types and callbacks. */
  private static final String GENERIC =
      """
      program generic;
      import io;
      import collections;
      import functional;
      import option;
      import queue;
      import stack;
      import tree;

      type Point { int x; list<int> data; }

      int repeat(int times) {
        int total = 0;
        for i in 1..times {
          const Point p = option:unwrap(option:Some(Point { x: i, data: [i] }), Point { x: 0, data: [] });
          const list<int> top = stack:peek(stack:push(stack:push(stack:create(), [1]), [i, 2]));
          const list<int> front = queue:front(queue:enqueue(queue:create(), [i]));
          const int least = tree:smallest(tree:insert(tree:insert(Empty, i), 1));
          const list<list<int>> pairs = functional:map([1, 2], fn(int x) -> [x, i]);
          const list<list<int>> few = functional:filter(pairs, fn(list<int> x) -> x[0] > 1);
          const list<int> flat = functional:fold(pairs, [0], fn(list<int> a, list<int> x) -> collections:append(a, x[1]));
          total = total + p.data[0] + top[0] + front[0] + least + few[0][1] + flat[1];
          total = total + (if (option:Some([i]) == option:Some([i])) then 1 else 0);
        }
        return total - total;
      }
      io:println(repeat(%d));
      """;

  /** Passes a list to generic functions many times. */
  private static final String PASS =
      """
      program pass;
      import io;
      import collections;
      ?T same(?T value) { return value; }
      ?T at(list<?T> items, int index) { return items[index]; }
      int go(list<int> a) {
        int t = 0;
        for i in 0..20000 {
          list<int> b = same(a);
          t = t + at(b, 1) + collections:size(a);
        }
        return t - t;
      }
      io:println(go(0..%d));
      """;

  /** Takes tuples apart that nothing else holds. */
  private static final String PARTS =
      """
      program parts;
      import io;
      import collections;
      type Box { list<int> data; }
      (list<int>, Box) pair(int i) { return ([i, 2, 3], Box { data: [i, 5, 6] }); }
      list<int> second(int i) {
        const (a, b) = pair(i);
        return b.data;
      }
      list<int> first(int i) {
        const (a, b) = pair(i);
        return a;
      }
      int repeat(int times) {
        int total = 0;
        const (kept, box) = pair(7);
        const (list<int>, Box) whole = pair(8);
        for i in 1..times {
          const (a, b) = pair(i);
          const (c, d) = whole;
          (e, f) = pair(i);
          e = collections:append(e, 4);
          f.data[0] = 1;
          total = total + a[0] + b.data[1] + c[0] + d.data[1] + e[3] + f.data[0] + first(i)[0] + second(i)[1];
          int inner = do { const (g, h) = pair(i); g[1] + h.data[2] };
          total = total + inner;
        }
        int left = 2;
        while (left > 0) bound (times) {
          const (a, b) = pair(left);
          left = left - a[1] + 1;
        }
        return total - total + kept[0] + box.data[0] + whole[0][0];
      }
      io:println(repeat(%d));
      """;

  /** The declarations that the uses in {@link #uses} need. */
  private static final String USES =
      """
      program uses;
      import io;
      import std;
      import strings;
      import collections;
      import file;
      import sorting;
      type Page { string name; int n; }
      enum Reply { Good(string), Bad }
      enum Rows { Many(list<int>), Few }
      type Slot<T> { T v; }
      enum Tree { Leaf(string), Node(Tree, Tree) }
      string twice(string s) { return s + s; }
      ?T same(?T x) { return x; }
      string label(Reply r) { return case r of { Good(t): t; Bad: "bad"; }; }
      const string LONG = "0123456789012345678901234567890123456789";
      int n = 0;
      map<string, string> m = {};
      for j in 1..%d { for i in 1..100 { %s } }
      io:println(n);
      """;

  /** Uses of a value that must not keep memory after the iteration that created it. */
  private static Stream<Arguments> uses() {
    final var captures = new StringBuilder();
    final var sum = new StringBuilder("x");
    for (int i = 0; i < 18; i++) {
      captures.append("list<int> v").append(i).append(" = [i, 0]; ");
      sum.append(" + v").append(i).append("[0]");
    }
    return Stream.of(
        Arguments.of("variable", "string t = LONG + std:str(i); n = n + std:len(t);"),
        Arguments.of("argument", "n = n + std:len(std:str(i));"),
        Arguments.of("interpolation", "string t = `item ${i} of ${LONG}`; n = n + std:len(t);"),
        Arguments.of("result", "string t = twice(std:str(i)); n = n + std:len(t);"),
        Arguments.of("nested", "n = n + std:len(strings:upper(strings:trim(LONG + std:str(i))));"),
        Arguments.of("print", "io:print(strings:substring(LONG + std:str(i), 0, 0));"),
        Arguments.of("unused", "strings:upper(LONG + std:str(i));"),
        Arguments.of("list", "list<string> l = [LONG + std:str(i)]; n = n + std:len(l[0]);"),
        Arguments.of("split", "n = n + collections:size(strings:split(LONG, \"5\"));"),
        Arguments.of("set", "n = n + collections:size(collections:add(#{LONG}, std:str(i)));"),
        Arguments.of("tuple", "(string, int) t = (LONG + std:str(i), 1); n = n + t[1];"),
        Arguments.of("value", "m[\"k\"] = LONG + std:str(i);"),
        Arguments.of("key", "map<string, int> q = {}; q[LONG + std:str(i)] = 1; n = n + 1;"),
        Arguments.of(
            "removed", "list<string> l = collections:remove([LONG + i, \"a\"], 0); n = n + 1;"),
        Arguments.of("field", "Page p = Page { name: LONG + std:str(i), n: 1 }; n = n + p.n;"),
        Arguments.of("payload", "Reply r = Good(LONG + std:str(i)); n = n + std:len(label(r));"),
        Arguments.of("rows", "Rows r = Many([i, i, i, i]); n = n + 1;"),
        Arguments.of("leaf", "Tree r = Leaf(LONG + std:str(i)); n = n + 1;"),
        Arguments.of(
            "written",
            "Reply r = Good(LONG + std:str(i)); string t = case r of { Good(s): do { s = s + \"!\"; s };"
                + " Bad: \"\"; }; n = n + std:len(t);"),
        Arguments.of(
            "parameter",
            "Slot<string> s = Slot { v: LONG + std:str(i) }; s.v = s.v + \"!\"; n = n + std:len(s.v);"),
        Arguments.of("generic", "string t = same(LONG + std:str(i)); n = n + std:len(t);"),
        Arguments.of(
            "capture",
            "string t = LONG + i; fn(int) -> string f = fn(x) -> t; n = n + std:len(f(1));"),
        Arguments.of(
            "mixed",
            "string t = LONG + i; fn(int) -> int f = fn(x) -> x + i + std:len(t); n = f(1);"),
        Arguments.of("function", "fn(int, int) -> int f = sorting:ascending; n = n + f(1, 1);"),
        Arguments.of("compare", "boolean b = (LONG + std:str(i)) == \"a\"; n = n + 1;"),
        Arguments.of(
            "error", "file:LinesResult r = file:lines(File { id: 0 - 1, path: \"\" }); n = n + 1;"),
        Arguments.of("captures", captures + "fn(int) -> int f = fn(x) -> " + sum + "; n = f(1);"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("uses")
  void testSteadyUsesC(final String name, final String use) throws Exception {
    final var peak = directory.resolve("peak");
    CBuildDriver.build(Path.of("src/test/c/peak.c"), peak);
    final var kept = growth(peak, use) - growth(peak, "n = n + i;");
    assertTrue(kept < 490_000, "%d bytes in 490,000 iterations".formatted(kept));
  }

  /** The memory that 490,000 more iterations of {@code use} need. */
  private long growth(final Path peak, final String use) throws Exception {
    final var program = USES.replace("%s", use);
    return peakC(peak, program, 5000) - peakC(peak, program, 100);
  }

  /** The number of a type has more than eight bits. */
  @Test
  void testManyTypesC() throws Exception {
    final var types = new StringBuilder("program many; import io;\n");
    for (int i = 0; i < 300; i++) types.append("type T%d { string s; }\n".formatted(i));
    final var program =
        types
            + """
            int n = 0;
            for j in 1..%d { for i in 1..100 { list<T299> l = [T299 { s: `a longer text ${i}` }]; n = n + 1; } }
            io:println(n);
            """;
    final var peak = directory.resolve("peak");
    CBuildDriver.build(Path.of("src/test/c/peak.c"), peak);
    steady(peakC(peak, program, 100), peakC(peak, program, 3000));
  }

  @Test
  void testGrowingC() throws Exception {
    compiled(this::c, TEXT, 20000, 200000, 20);
    final var peak = directory.resolve("peak");
    CBuildDriver.build(Path.of("src/test/c/peak.c"), peak);
    assertTrue(peakC(peak, TEXT, 20000) < 10_000_000);
  }

  private static void steady(final long before, final long after) {
    assertTrue(after < before * 1.5, "%d, then %d".formatted(before, after));
  }

  @Test
  void testSteadyHeapC() throws Exception {
    final var peak = directory.resolve("peak");
    CBuildDriver.build(Path.of("src/test/c/peak.c"), peak);
    steady(peakC(peak, REPEAT, 1000), peakC(peak, REPEAT, 10000));
  }

  @Test
  void testSteadyGenericC() throws Exception {
    final var peak = directory.resolve("peak");
    CBuildDriver.build(Path.of("src/test/c/peak.c"), peak);
    steady(peakC(peak, GENERIC, 1000), peakC(peak, GENERIC, 20000));
  }

  @Test
  void testSteadyPartsC() throws Exception {
    final var peak = directory.resolve("peak");
    CBuildDriver.build(Path.of("src/test/c/peak.c"), peak);
    steady(peakC(peak, PARTS, 1000), peakC(peak, PARTS, 20000));
  }

  @Test
  void testParts() throws Exception {
    requireWasm();
    final var program = PARTS.formatted(50);
    final var expected = TestHelper.run(program);
    assertEquals("22", expected);
    assertEquals(expected, TestHelper.bytecode(program));
    assertEquals(expected, TestHelper.jvm(program));
    assertEquals(expected, c(program).run("").strip());
    assertEquals(expected, wasm(program).run("").strip());
  }

  private long peakC(final Path peak, final String program, final int times) throws Exception {
    final var file = directory.resolve("repeat" + times + ".safe").toString();
    final var binary =
        SafeRuntime.build(program.formatted(times), file, false, List.of(), Capabilities.all());
    final var process =
        new ProcessBuilder(peak.toString(), binary.toAbsolutePath().toString()).start();
    final var output = new String(process.getInputStream().readAllBytes());
    assertEquals(0, process.waitFor());
    return Long.parseLong(output.substring(output.indexOf("peak ") + 5).strip());
  }

  @Test
  void testSteadyHeapWasm() throws Exception {
    requireWasm();
    steady(peakWasm(1000), peakWasm(10000));
  }

  private static long peakWasm(final int times) throws Exception {
    final var parsed = SafeRuntime.parse(REPEAT.formatted(times), "repeat.safe", false);
    final var output =
        WasmPipeline.run(
            new WasmPipeline(parsed.registry(), Capabilities.all()).compile(parsed.program()),
            new WasmPipeline.RunOptions(
                List.of(), null, Map.of("SAFE_HEAP_REPORT", "1"), List.of()));
    final var label = "wasm heap peak = ";
    return Long.parseLong(output.substring(output.indexOf(label) + label.length()).split(" ")[0]);
  }

  @Test
  void testSavingInterpreter() throws Exception {
    final var place = directory.resolve("saved").toString().replace('\\', '/');
    growth(TestHelper::run, SAVE.replace("PLACE", place), 10000, 100000, 15);
    assertEquals(100000 * "some text".length(), Files.size(directory.resolve("saved")));
  }

  @Test
  void testSharingC() throws Exception {
    compiled(this::c, SHARE, 200, 20000, 2);
  }

  @Test
  void testPassingC() throws Exception {
    compiled(this::c, PASS, 200, 20000, 2);
  }

  @Test
  void testWritingC() throws Exception {
    compiled(this::c, WRITE, 10000, 100000, 15);
  }

  @Test
  void testNestingC() throws Exception {
    compiled(this::c, NEST, 10000, 100000, 15);
  }

  @Test
  void testAppendingC() throws Exception {
    compiled(this::c, APPEND, 10000, 100000, 15);
  }

  @Test
  void testMappingC() throws Exception {
    compiled(this::c, MAP, 10000, 100000, 15);
  }

  /** Each addition copies the set, but it must not compare all elements with each other. */
  @Test
  void testCollectingC() throws Exception {
    compiled(this::c, SET, 500, 5000, 50);
  }

  @Test
  void testMappingWasm() throws Exception {
    requireWasm();
    compiled(CostTests::wasm, MAP, 10000, 100000, 15);
  }

  @Test
  void testSharingWasm() throws Exception {
    requireWasm();
    compiled(CostTests::wasm, SHARE, 200, 20000, 2);
  }

  @Test
  void testWritingWasm() throws Exception {
    requireWasm();
    compiled(CostTests::wasm, WRITE, 10000, 100000, 15);
  }

  @Test
  void testNestingWasm() throws Exception {
    requireWasm();
    compiled(CostTests::wasm, NEST, 10000, 100000, 15);
  }

  @Test
  void testAppendingWasm() throws Exception {
    requireWasm();
    compiled(CostTests::wasm, APPEND, 10000, 100000, 15);
  }
}
