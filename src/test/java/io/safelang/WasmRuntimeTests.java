package io.safelang;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.safelang.compiler.wasm.WasmPipeline;
import io.safelang.runtime.Capabilities;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Interpreter parity and bounds checking of the Wasm runtime. */
class WasmRuntimeTests {

  private static final String HEADER =
      """
      program test;
      import io;
      import std;
      import file;
      import binary;
      import strings;
      import collections;
      """;

  private static final String OPERANDS =
      """
      program test;
      import io;
      import binary;
      type Point { float x; string s; }
      enum E { A, B(int) }
      float half(float v) { return v / 2.0; }
      int one(int v) { return v; }
      list<float> fs = [1.5, 2.5];
      list<string> ss = ["b", "a"];
      list<int> ns = [4, 2];
      int i = 3;
      float f = 1.5;
      string s = "abc";
      """;

  @TempDir Path directory;

  @BeforeAll
  static void setup() throws Exception {
    try {
      Assumptions.assumeTrue(
          new ProcessBuilder("wasmtime", "--version").start().waitFor() == 0,
          "wasmtime not available");
    } catch (final IOException exception) {
      Assumptions.abort("wasmtime not available");
    }
  }

  private String run(final String source) throws Exception {
    final var options =
        SafeFrontend.Options.defaults()
            .withSource(Path.of("stdlib/io.safe"))
            .withPreloads(SafeFrontend.stdlibModules(), true);
    final var loaded = SafeFrontend.bootstrap(source, options);
    final var pipeline = new WasmPipeline(loaded.registry(), Capabilities.all());
    return WasmPipeline.run(
        pipeline.compile(loaded.program()),
        new WasmPipeline.RunOptions(List.of(), "", Map.of(), List.of(directory.toString(), ".")));
  }

  private void parity(final String body) throws Exception {
    assertEquals(TestHelper.run(HEADER + body), run(HEADER + body).stripTrailing());
  }

  /**
   * Both the interpreter and this target stop with the same text, which contains {@code message}.
   */
  private void trapped(final String message, final String body) {
    final var expected =
        assertThrows(RuntimeException.class, () -> TestHelper.run(HEADER + body)).getMessage();
    assertTrue(expected.contains(message), expected);
    final var error = assertThrows(SAFEException.class, () -> run(HEADER + body));
    assertTrue(error.getMessage().endsWith(": " + expected), error.getMessage());
  }

  @Test
  void testPackIsBigEndian() throws Exception {
    parity(
        """
        for width in [1, 2, 4, 8] {
            bytes b = binary:pack(66051, width);
            for i in 0..(width - 1) { io:print(binary:get(b, i)); io:print(" "); }
            io:println(binary:unpack(b, 0, width));
        }
        io:println(binary:unpack(binary:pack(-2, 8), 0, 8));
        """);
  }

  @Test
  void testReplaceAllOccurrences() throws Exception {
    parity(
        """
        io:println(strings:replace("aba", "a", "x"));
        io:println(strings:replace("aaaa", "aa", "b"));
        io:println(strings:replace("abc", "", "-"));
        io:println(strings:replace("abc", "q", "-"));
        io:println(strings:replace("aaa", "a", ""));
        """);
  }

  @Test
  void testSplitOnEmptyDelimiter() throws Exception {
    parity(
        """
        io:println(strings:split("abc", ""));
        io:println(std:len(strings:split("abc", "")));
        io:println(std:len(strings:split("", "")));
        io:println(strings:split("a,b,,c", ","));
        """);
  }

  @Test
  void testNegation() throws Exception {
    parity(
        """
        float twice(float x) { return x * 2.0; }
        io:println(-1.5);
        float f = 2.5;
        io:println(-f);
        io:println(-twice(f));
        io:println(-(f + 1.0));
        int n = 7;
        io:println(-n);
        """);
  }

  @Test
  void testLargestIntegers() throws Exception {
    parity(
        """
        int most = 576460752303423487;
        io:println(most);
        io:println(-most - 1);
        io:println(-576460752303423488);
        """);
  }

  /** An int has 64 bits, also where 60 of them fit into a value. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "576460752303423488",
        "1152921504606846977",
        "9223372036854775807",
        "most + 1",
        "-most - 2",
        "most * 2",
        "4294967296 * n / 5 + most",
        "2147483648 * 268435456 - 1",
        "1 << 60",
        "std:integer(\"576460752303423488\")"
      })
  void testLargeInts(final String expression) throws Exception {
    parity(
        "int most = 576460752303423487;\nint n = 214748364;\nint x = "
            + expression
            + ";\nio:println(x);\nio:println(x - 1 == most);\n");
  }

  @ParameterizedTest
  @ValueSource(strings = {"most + 1", "-most - 2", "most * 2", "4294967296 * n", "least / -1"})
  void testOverflowTraps(final String expression) {
    trapped(
        "overflow",
        "int most = 9223372036854775807;\nint least = -most - 1;\nint n = 4294967296;\nio:println("
            + expression
            + ");\n");
  }

  @ParameterizedTest
  @ValueSource(strings = {"-1", "3", "4294967296"})
  void testIndexOutOfRangeTraps(final String index) {
    final var set = "int i = %s;\n".formatted(index);
    trapped("out of bounds", set + "list<int> xs = [1, 2, 3];\nio:println(xs[i]);\n");
    trapped("out of bounds", set + "list<int> xs = [1, 2, 3];\nxs[i] = 4;\nio:println(xs[0]);\n");
    trapped("out of bounds", set + "io:println(strings:charAt(\"abc\", i));\n");
    trapped("out of bounds", set + "io:println(binary:get(binary:encode(\"abc\"), i));\n");
    trapped("out of bounds", set + "bytes b = binary:put(binary:encode(\"abc\"), i, 1);\n");
    trapped("out of bounds", set + "io:println(binary:unpack(binary:encode(\"abc\"), i, 1));\n");
  }

  @Test
  void testRangeOutOfBoundsTraps() {
    trapped("out of bounds", "io:println(strings:substring(\"abc\", 1, 9));\n");
    trapped("out of bounds", "io:println(collections:slice([1, 2, 3], 1, 9));\n");
    trapped("invalid range", "bytes b = binary:slice(binary:encode(\"abc\"), 1, 9);\n");
    trapped("invalid range", "bytes b = binary:slice(binary:encode(\"abc\"), 2, 1);\n");
    trapped(
        "exceeds buffer", "bytes b = binary:patch(binary:alloc(2), 1, binary:encode(\"abc\"));\n");
  }

  @Test
  void testInvalidAllocationTraps() {
    trapped("invalid size", "int n = -1;\nio:println(binary:length(binary:alloc(n)));\n");
  }

  /** The new list must hold its own references, or freeing it frees the original's strings. */
  @Test
  void testDerivedListsOwnTheirElements() throws Exception {
    parity(
        """
        list<string> build(int n) {
            list<string> xs = [];
            for i in 1..n { xs = collections:append(xs, "item" + std:str(i)); }
            return xs;
        }
        int churn(list<string> xs) {
            list<string> a = collections:reverse(xs);
            list<string> b = collections:slice(xs, 0, 2);
            list<string> c = collections:remove(xs, 0);
            return std:len(a) + std:len(b) + std:len(c);
        }
        list<string> xs = build(4);
        for i in 1..5 { io:println(churn(xs)); }
        list<string> other = build(8);
        io:println(xs);
        io:println(other);
        """);
  }

  /**
   * Callers own what a function returns, so a local, parameter, field or element reached through a
   * conditional must not be freed on return. {@code fresh} reuses the freed block if it was.
   */
  @Test
  void testReturnedValuesAreOwned() throws Exception {
    final var source =
        """
        program test;
        import io;
        import std;
        import strings;
        import collections;
        type Box { string text; }
        string fresh(string s) { return strings:replace(s, "a", "u"); }
        string choice(string p) {
            const string c = fresh(p);
            const int n = 1;
            return if (n > 0) then c else "";
        }
        string match(string p) { const string c = fresh(p); return case 1 of { 1: c; _: ""; }; }
        string block(string p) { const string c = fresh(p); return do { int q = 1; c }; }
        string field(string p) { const Box b = Box { text: fresh(p) }; return b.text; }
        string element(string p) { const list<string> xs = [fresh(p)]; return xs[0]; }
        string same(string p) { return p; }
        string assigned(string p) { p = fresh(p); return p; }
        string stringified(string p) { const string c = fresh(p); const string d = std:str(c); return d; }
        string stored(string p) {
            list<string> xs = ["", ""];
            xs[0] = fresh(p);
            const string c = fresh(p);
            xs[1] = c;
            return xs[0] + xs[1];
        }
        string changed(string p) {
            Box b = Box { text: fresh(p) };
            const string c = fresh("bat");
            b.text = c;
            return b.text;
        }
        string called(string p) {
            const string c = fresh(p);
            const fn(string) -> string f = fn(string x) -> x;
            const string d = f(c);
            return d + c;
        }
        void show(string value) {
            const string other = fresh("zazz");
            io:println(value + " " + other);
        }
        void probe() {
            const string a = choice("cat"); show(a);
            const string b = match("cat"); show(b);
            const string c = block("cat"); show(c);
            const string d = field("cat"); show(d);
            const string e = element("cat"); show(e);
            const string h = fresh("cat");
            const string i = same(h); show(i); show(h);
            const string j = assigned(h); show(j); show(h);
            const string k = stringified("cat"); show(k);
            const string l = stored("cat"); show(l);
            const string m = changed("cat"); show(m);
            const string n = called("cat"); show(n);
        }
        for i in 1..20 { probe(); }
        """;
    assertEquals(TestHelper.run(source), run(source).stripTrailing());
  }

  /** Operands whose types only the runtime knows must behave as on the interpreter. */
  @Test
  void testOperatorsFollowOperandTypes() throws Exception {
    final var expressions =
        List.of(
            "half(3.0) + half(5.0)",
            "fs[0] * fs[1]",
            "half(-3.0) < half(-5.0)",
            "half(3.0) == half(3.0)",
            "half(4.0) == 2",
            "0.0 == -half(0.0)",
            "1 + 2.5",
            "i * f",
            "one(3) * half(3.0)",
            "(f + f) * (f - 1.0)",
            "-half(3.0)",
            "one(7) % one(4) + ns[0] / ns[1]",
            "(i + 1) * (i - 5) / 2",
            "one(1) << i",
            "one(-16) >> 2",
            "one(6) & 3 | 8 ^ 1",
            "5u + 3u",
            "7u / 2u == 3u",
            "5u - 3u",
            "6u & 3u",
            "ss[0] + ss[1]",
            "ss[0] + ns[0]",
            "\"a\" + half(3.0)",
            "ss[0] == \"b\"",
            "ss[0] != ss[1]",
            "[1, 2] == [1, 2]",
            "[1, 2] == [2, 1]",
            "[[\"a\"], [\"b\"]] == [[\"a\"], [\"b\"]]",
            "(1, \"a\") == (1, \"a\")",
            "{\"a\": 1, \"b\": 2} == {\"b\": 2, \"a\": 1}",
            "{\"a\": 1} == {\"a\": 2}",
            "A == A",
            "B(1) == B(1)",
            "B(1) == B(2)",
            "Point { x: 1.5, s: \"p\" } == Point { x: 1.5, s: \"p\" }",
            "Point { x: 1.5, s: \"p\" } == Point { x: 1.5, s: \"q\" }",
            "[1, 2] in [[1, 2], [3]]",
            "binary:encode(\"ab\") < binary:encode(\"b\")",
            "binary:encode(\"ab\") == binary:encode(\"ab\")");
    final var body = new StringBuilder(OPERANDS);
    for (final var expression : expressions) {
      body.append("io:println(").append(expression).append(");\n");
    }
    assertEquals(TestHelper.run(body.toString()), run(body.toString()).stripTrailing());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "one(7) / one(0)",
        "one(7) / 0",
        "half(7.0) / half(0.0)",
        "one(1) << 64",
        "3u - 5u",
        "s < s",
        "ss[0] >= ss[1]"
      })
  void testInvalidOperandsTrap(final String expression) {
    final var source = OPERANDS + "io:println(" + expression + ");\n";
    assertThrows(RuntimeException.class, () -> TestHelper.run(source));
    assertThrows(SAFEException.class, () -> run(source));
  }

  @Test
  void testEnumMapKeys() throws Exception {
    final var source =
        """
        program test;
        import io;
        import std;
        enum Color { Red, Shade(int) }
        map<Color, int> m = {};
        m[Red] = 5;
        m[Shade(1)] = 6;
        m[Shade(1)] = 7;
        m[Shade(2)] = 8;
        io:println(std:len(m));
        io:println(m[Red] + m[Shade(1)]);
        """;
    assertEquals(TestHelper.run(source), run(source).stripTrailing());
  }

  @Test
  void testAssertionMessage() {
    trapped("too small: 3", "int n = 3;\nassert n > 5, \"too small: \" + std:str(n);\n");
    trapped("Assertion failed", "int n = 3;\nassert n > 5;\n");
  }

  @Test
  void testDirectoryListing() throws Exception {
    final var many = Files.createDirectory(directory.resolve("many"));
    for (var index = 0; index < 300; index++) {
      Files.createFile(many.resolve("a-rather-long-file-name-" + index + ".txt"));
    }
    parity(
        """
        list<string> names = collections:sort(file:listdir("%1$s"));
        io:println(std:len(names));
        for name in names { io:println(name); }
        io:println(file:isdir("%1$s"));
        io:println(file:isdir("%1$s/none"));
        """
            .formatted(many));
  }

  @Test
  void testRelativePaths() throws Exception {
    final var relative = Path.of("target", "wasm-relative");
    Files.createDirectories(relative);
    try {
      for (final var path : List.of(relative.toString(), "./" + relative)) {
        parity(
            """
            file:write("%1$s/a.txt", "hello");
            io:println(file:exists("%1$s/a.txt"));
            io:println(file:listdir("%1$s"));
            io:println(file:isdir("%1$s"));
            io:println(binary:size("%1$s/a.txt"));
            io:println(file:delete("%1$s/a.txt"));
            """
                .formatted(path));
      }
    } finally {
      Files.deleteIfExists(relative.resolve("a.txt"));
      Files.delete(relative);
    }
  }

  @Test
  void testOverlongPathFails() throws Exception {
    final var body =
        "io:println(file:exists(\"%s/\" + strings:repeat(\"d/\", 600) + \"x\"));\n"
            .formatted(directory);
    assertEquals("false", run(HEADER + body).stripTrailing());
  }

  @Test
  void testMissingBinaryFileTraps() {
    trapped("bopen", "int h = binary:open(\"%s/none\", \"r\");\n".formatted(directory));
  }

  @Test
  void testStoreRecovery() throws Exception {
    final var header = HEADER + "import lsm;\n";
    final var store = directory.resolve("db");
    run(
        header
            + """
            LSM db = lsm:create("%s");
            for i in 0..11 { db = lsm:put(db, "k", binary:pack(i, 1)); db = lsm:flush(db); }
            """
                .formatted(store));
    final var read =
        header + "LSM db = lsm:open(\"%s\");\nio:println(binary:get(lsm:get(db, \"k\"), 0));\n";
    assertEquals("11", run(read.formatted(store)).stripTrailing());
    assertEquals("11", TestHelper.run(read.formatted(store)));
    final var error =
        assertThrows(
            SAFEException.class,
            () -> run(header + "LSM db = lsm:create(\"%s\");\n".formatted(store)));
    assertTrue(error.getMessage().contains("lsm:open"), error.getMessage());
  }
}
