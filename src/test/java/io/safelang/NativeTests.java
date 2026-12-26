package io.safelang;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.safelang.compiler.c.CBuildDriver;
import io.safelang.runtime.Capabilities;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Memory safety and interpreter parity of compiled native programs. Run with {@code SAFE_CC} set to
 * {@code scripts/sanitize-cc.sh} to build every program with the address and undefined-behavior
 * sanitizers.
 */
class NativeTests {

  private static final String HEADER =
      """
      program test;
      import io;
      import std;
      import file;
      import strings;
      import collections;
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
    final var process =
        new ProcessBuilder(binary.toString())
            .directory(binary.getParent().toFile())
            .redirectErrorStream(true)
            .start();
    final var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    return new Outcome(process.waitFor(), output.stripTrailing());
  }

  private Outcome run(final String body) throws Exception {
    final var file = directory.resolve("program.safe");
    return execute(
        SafeRuntime.build(HEADER + body, file.toString(), false, List.of(), Capabilities.all())
            .toAbsolutePath());
  }

  private void parity(final String body) throws Exception {
    final var expected = TestHelper.run(HEADER + body);
    assertEquals(new Outcome(0, expected), run(body));
  }

  private void trapped(final String message, final String body) throws Exception {
    assertThrows(RuntimeException.class, () -> TestHelper.run(HEADER + body));
    final var outcome = run(body);
    assertEquals(1, outcome.status(), outcome.output());
    assertTrue(outcome.output().contains(message), outcome.output());
  }

  @Test
  void testLiteralsAreNotFormats() throws Exception {
    parity(
        """
        io:println("100%s %n %d %%");
        io:print("50% off\\n");
        int n = 5;
        io:println(`${n} %s and %n and %d`);
        assert true, "100%s";
        """);
  }

  @Test
  void testInterpolationEscapes() throws Exception {
    parity(
        """
        string name = "x";
        io:println(`first ${name}
        second "quoted" \\t tab \\\\ slash`);
        io:println(`${1.5} ${true} ${[1, 2]} ${7}`);
        """);
  }

  @Test
  void testLongInterpolation() throws Exception {
    parity(
        """
        string part = strings:repeat("ab", 35000);
        string whole = `<${part}|${part}>`;
        io:println(std:len(whole));
        io:println(strings:substring(whole, 139990, std:len(whole)));
        """);
  }

  @ParameterizedTest
  @ValueSource(strings = {"-1", "3", "4000000000"})
  void testListIndexOutOfRangeTraps(final String index) throws Exception {
    final var body = "int i = %s;\n".formatted(index);
    trapped("out of bounds", body + "list<int> xs = [1, 2, 3];\nio:println(xs[i]);\n");
    trapped(
        "out of bounds", body + "list<string> xs = [\"a\", \"b\", \"c\"];\nio:println(xs[i]);\n");
    trapped("out of bounds", body + "list<int> xs = [1, 2, 3];\nxs[i] = 9;\nio:println(xs[0]);\n");
  }

  @ParameterizedTest
  @ValueSource(strings = {"-1", "2", "4000000000", "i"})
  void testTupleIndexIsCheckedAtCompileTime(final String index) {
    final var body =
        "int i = 0;\n(int, int) pair = (1, 2);\nio:println(pair[%s]);\n".formatted(index);
    assertThrows(SAFEException.class, () -> run(body));
  }

  @Test
  void testListWritesInRange() throws Exception {
    parity(
        """
        list<int> xs = [1, 2, 3];
        xs[2] = 9;
        list<boolean> bs = [true, false];
        bs[1] = true;
        list<list<int>> grid = [[1, 2], [3, 4]];
        grid[1][0] = 7;
        list<float> fs = [1.5, 2.5];
        fs[0] = 0.5;
        io:println(xs);
        io:println(bs);
        io:println(grid);
        io:println(fs);
        """);
  }

  private String opens(final int count, final boolean close) {
    return """
        int failures = 0;
        for i in 1..%d {
            OpenResult opened = file:open("%s", "w");
            File f = case opened of { Ok(handle): handle; _: File { id: 0 - 1, path: "" }; };
            failures = if (file:valid(f)) then failures else failures + 1;
            %s
        }
        io:println(failures);
        """
        .formatted(count, directory.resolve("data.txt"), close ? "file:close(f);" : "");
  }

  @Test
  void testClosedHandlesAreReused() throws Exception {
    assertEquals(new Outcome(0, "0"), run(opens(300, true)));
  }

  @Test
  void testManyOpenHandles() throws Exception {
    assertEquals(new Outcome(0, "0"), run(opens(300, false)));
  }

  @Test
  void testInvalidHandleFails() throws Exception {
    final var outcome =
        run(
            """
            for id in [-1, 0, 255, 256, 5000000000] {
                File f = File { id: id, path: "x" };
                ReadResult loaded = file:load(f);
                io:println(case loaded of { Ok(t): "ok"; _: "err"; });
                WriteResult saved = file:save(f, "x");
                io:println(case saved of { Done: "ok"; _: "err"; });
                LinesResult lines = file:lines(f);
                io:println(case lines of { Ok(t): "ok"; _: "err"; });
                file:close(f);
            }
            """);
    assertEquals(new Outcome(0, "err\n".repeat(15).stripTrailing()), outcome);
  }

  @Test
  void testReplace() throws Exception {
    parity(
        """
        io:println(strings:replace("aXbXc", "X", "--long--"));
        io:println(strings:replace("aaaa", "aa", "b"));
        io:println(strings:replace("abc", "", "x"));
        io:println(strings:replace("aaa", "a", ""));
        """);
  }

  @Test
  void testCaseSubjectRunsOnce() throws Exception {
    parity(
        """
        enum Shape { Circle(int), Square(int), Empty }
        enum Tree { Leaf, Node(Tree, int, Tree) }
        enum Holder { Held(list<int>), Nothing }
        Shape shape() { io:println("shape"); return Square(3); }
        int number() { io:println("number"); return 3; }
        string text() { io:println("text"); return "c"; }
        Tree tree() { io:println("tree"); return Node(Node(Leaf, 1, Leaf), 2, Leaf); }
        Holder holder() { io:println("holder"); return Held([4, 5]); }
        io:println(case shape() of { Circle(r): r; Square(w): w * w; Empty: 0; });
        io:println(case number() of { 1: "one"; 2: "two"; 3: "three"; _: "many"; });
        io:println(case text() of { "a": 1; "b": 2; "c": 3; _: 4; });
        io:println(case tree() of { Leaf: 0; Node(l, v, r): v; });
        list<int> kept = case holder() of { Held(xs): xs; Nothing: [0]; };
        io:println(kept);
        io:println(case shape() of { Square(w) if w > 5: "big"; Square(w): "small"; _: "other"; });
        """);
  }

  @Test
  void testSort() throws Exception {
    parity(
        """
        io:println(collections:sort([300, 3, 20, 100, -5, 3, 1000, 200]));
        io:println(collections:sort([2.5, -1.0, 10.0, 0.5]));
        io:println(collections:sort(["pear", "apple", "fig", "apple"]));
        io:println(collections:sort([true, false, true]));
        io:println(collections:sort([1, 2, 3, 4]));
        list<int> none = [];
        io:println(collections:sort(none));
        list<int> xs = [10, 9, 100];
        io:println(collections:sort(xs));
        io:println(collections:sort(collections:slice(xs, 0, 2)));
        io:println(collections:sort(collections:keys({30: 1, 4: 2, 200: 3})));
        """);
  }

  /** 7919 and 200000 share no factor, so the loop appends each of 0..199999 once. */
  @Test
  void testSortScales() throws Exception {
    final var outcome =
        run(
            """
            list<int> xs = [];
            for i in 1..200000 { xs = collections:append(xs, (i * 7919) % 200000); }
            list<int> sorted = collections:sort(xs);
            io:println(sorted[0]);
            io:println(sorted[100000]);
            io:println(sorted[199999]);
            """);
    assertEquals(new Outcome(0, "0\n100000\n199999"), outcome);
  }

  @Test
  void testLoopOverBuiltinResult() throws Exception {
    Files.createDirectory(directory.resolve("many"));
    Files.createFile(directory.resolve("many/one.txt"));
    parity(
        """
        for f in file:listdir("%s") { io:println(f); }
        for s in collections:sort(["b", "a"]) { io:println(s); }
        for s in collections:reverse(["b", "a"]) { io:println(s); }
        for s in collections:slice(["b", "a"], 0, 1) { io:println(s); }
        for x in collections:sort([2.5, 1.5]) { io:println(x); }
        for s in strings:findall("a1b22", "[0-9]+") { io:println(s); }
        """
            .formatted(directory.resolve("many")));
  }

  @Test
  void testCollector() throws Exception {
    SafeMain.extractRuntime(directory);
    final var source = directory.resolve("collector.c");
    Files.copy(Path.of("src/test/c/collector.c"), source);
    final var binary = directory.resolve("collector");
    CBuildDriver.build(source, binary);
    final var outcome = execute(binary);
    assertNotEquals(134, outcome.status(), outcome.output());
    assertEquals(
        new Outcome(
            0, "linked 1\nshared 1\nreleased 1\nremainder 1\nlive 1\ncount 1\ndeep 1\ncaptured 1"),
        outcome);
  }

  /** A string value has a header in front of its text, which a plain C literal does not have. */
  @ParameterizedTest
  @ValueSource(strings = {"text_builtins", "text_growth", "text_sharing", "print_values"})
  void testLiteralsHaveHeaders(final String name) throws Exception {
    final var program = Path.of("src/test/resources/conformance", name + ".safe");
    final var file = directory.resolve(name + ".safe").toString();
    final var source = SafeRuntime.compile(Files.readString(program), file, false).output();
    final var process =
        new ProcessBuilder(
                CBuildDriver.resolveCompiler(),
                "-fsyntax-only",
                "-Wwrite-strings",
                source.toString())
            .redirectErrorStream(true)
            .start();
    final var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertEquals(0, process.waitFor(), output);
    assertEquals(List.of(), output.lines().filter(line -> line.contains("qualifier")).toList());
  }
}
