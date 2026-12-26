package io.safelang;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.safelang.bytecode.BytecodeVM;
import io.safelang.compiler.bytecode.BytecodeCompiler;
import io.safelang.interpreter.Interpreter;
import io.safelang.runtime.HostPolicy;
import io.safelang.runtime.Limits;
import io.safelang.scripting.SAFEScriptEngineFactory;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import javax.script.Compilable;
import javax.script.ScriptEngine;
import javax.script.ScriptException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** {@link Limits} come from {@code SAFE_LIMITS} on every target, or from the policy in Java. */
class LimitsTests {

  private static final String PRINT = "program test;\nimport io;\nio:println(1);\n";

  /** Prints 2^times + 1, the length of the longest string. */
  private static final String SIZE =
      """
      program test;
      import io;
      import std;
      string text = "x";
      for i in 1..%d { text = text + text; }
      io:println(std:len(text + "x"));
      """;

  private static final String LIST =
      """
      program test;
      import io;
      import std;
      import collections;
      list<int> values = [];
      while (std:len(values) < %1$d) bound (%1$d) { values = collections:append(values, 1); }
      io:println(std:len(values));
      """;

  private static final String RANGE =
      "program test;\nimport io;\nint n = 0;\nfor i in 1..%d { n = n + 1; }\nio:println(n);\n";

  private static final String DEPTH =
      """
      program test;
      import io;
      int count(int n) { return if (n <= 1) then 1 else count(n - 1) + 1; }
      io:println(count(%d));
      """;

  @TempDir Path directory;

  private void refused(
      final Target target, final String limits, final String source, final String message)
      throws Exception {
    final var output = target.run(directory, limits, source);
    assertTrue(output.contains(message), target + ": " + output);
  }

  // ========== Names, defaults and ranges ==========

  @Test
  void testDefaults() {
    final var limits = Limits.defaults();
    assertEquals(67108864, limits.size());
    assertEquals(1000, limits.depth());
    assertEquals(Duration.ofSeconds(30), limits.execTimeout());
    assertEquals(limits, Limits.parse(""));
    assertEquals(limits, limits.toBuilder().build());
  }

  @Test
  void testParse() {
    final var expected =
        Limits.defaults().toBuilder()
            .size(200_000_000)
            .execTimeout(Duration.ofSeconds(60))
            .serverLine(100)
            .build();
    assertEquals(expected, Limits.parse("size=200000000,execTimeout=60,serverLine=100"));
  }

  @Test
  void testInvalidDuration() {
    final var builder = Limits.defaults().toBuilder().httpTimeout(Duration.ofMillis(1500));
    assertThrows(IllegalArgumentException.class, builder::build);
  }

  private record Row(String name, long least, long most, long value) {}

  /** The table in a C file. */
  private static List<Row> table(final String file) throws Exception {
    final var text = Files.readString(Path.of("src/main/resources", file));
    final var values = new HashMap<String, Long>();
    final var fields = Pattern.compile("(?m)^        \\.(\\w+) = ([\\d* ]+),$").matcher(text);
    while (fields.find()) {
      var product = 1L;
      for (final var factor : fields.group(2).split("\\*"))
        product *= Long.parseLong(factor.trim());
      values.put(fields.group(1), product);
    }
    final var rows = new ArrayList<Row>();
    final var entries =
        Pattern.compile("\\{\"(\\w+)\", &safe_policy\\.limits\\.(\\w+), (\\d+), (\\d+)}")
            .matcher(text);
    while (entries.find()) {
      final var name = entries.group(1);
      assertEquals(name, entries.group(2));
      final var least = Long.parseLong(entries.group(3));
      final var most = Long.parseLong(entries.group(4));
      rows.add(new Row(name, least, most, values.get(name)));
    }
    return rows;
  }

  private static long number(final Object value) {
    return value instanceof Duration time ? time.toSeconds() : ((Integer) value).longValue();
  }

  @Test
  void testTables() throws Exception {
    final var rows = table("safe_policy.h");
    final var components = Limits.class.getRecordComponents();
    assertEquals(components.length, rows.size());
    for (int i = 0; i < components.length; i++) {
      final var row = rows.get(i);
      final var accessor = components[i].getAccessor();
      assertEquals(components[i].getName(), row.name());
      assertEquals(number(accessor.invoke(Limits.defaults())), row.value(), row.name());
      for (final var value : List.of(row.least(), row.most())) {
        final var limits = Limits.parse(row.name() + "=" + value);
        assertEquals(value, number(accessor.invoke(limits)), row.name());
      }
      final var message =
          row.name() + " must be a number from " + row.least() + " to " + row.most();
      for (final var value : List.of(row.least() - 1, row.most() + 1)) {
        final var text = row.name() + "=" + value;
        final var error =
            assertThrows(IllegalArgumentException.class, () -> Limits.parse(text), text);
        assertEquals(message, error.getMessage());
      }
    }
  }

  @ParameterizedTest
  @EnumSource
  void testInvalid(final Target target) throws Exception {
    final var size = "size must be a number from 1024 to 1000000000";
    final var cases = new HashMap<String, String>();
    for (final var value : List.of("", "=", "=64M", "=-5", "=1023", "=1000000001")) {
      cases.put("size" + value, size);
    }
    cases.put("size=99999999999999999999", size);
    cases.put("depth=9,size=1,foo=1", size);
    cases.put("foo=1", "'foo' is not a limit");
    cases.put("siz=2000", "'siz' is not a limit");
    cases.put("depth=9,", "'' is not a limit");
    cases.put(" depth=9", "' depth' is not a limit");
    for (final var entry : cases.entrySet()) {
      final var limits = entry.getKey();
      final var error = assertThrows(IllegalArgumentException.class, () -> Limits.parse(limits));
      assertEquals(entry.getValue(), error.getMessage(), limits);
    }
    // Processes are slow, so the Java targets try only one of the cases.
    final var tried = target == Target.C || target == Target.WASM ? cases : Map.of("size=1", size);
    for (final var entry : tried.entrySet()) {
      final var output = target.run(directory, entry.getKey(), PRINT);
      assertTrue(output.contains("SAFE_LIMITS: " + entry.getValue()), entry + ": " + output);
      assertTrue(!output.startsWith("1"), output);
    }
  }

  // ========== Every target, from the environment ==========

  @ParameterizedTest
  @EnumSource
  void testSize(final Target target) throws Exception {
    assertEquals("4097", target.run(directory, "size=5000", SIZE.formatted(12)));
    refused(target, "size=4096", SIZE.formatted(12), "string size exceeds maximum of 4096 bytes");
    assertEquals("67108865", target.run(directory, "size=70000000", SIZE.formatted(26)));
  }

  @ParameterizedTest
  @EnumSource
  void testList(final Target target) throws Exception {
    assertEquals("1500", target.run(directory, "list=1500", LIST.formatted(1500)));
    assertEquals("1500", target.run(directory, "list=1500", RANGE.formatted(1500)));
    refused(target, "list=1500", LIST.formatted(1501), "maximum of 1500");
    refused(target, "list=1500", RANGE.formatted(1501), "range size exceeds maximum of 1500");
    assertEquals("10000001", target.run(directory, "list=20000000", RANGE.formatted(10_000_001)));
  }

  @ParameterizedTest
  @EnumSource(mode = EnumSource.Mode.EXCLUDE, names = "WASM") // the engine limits the stack there
  void testDepth(final Target target) throws Exception {
    assertEquals("50", target.run(directory, "depth=50", DEPTH.formatted(50)));
    refused(target, "depth=50", DEPTH.formatted(51), "epth");
    assertEquals("1000", target.run(directory, "size=2000", DEPTH.formatted(1000)));
    refused(target, "size=2000", DEPTH.formatted(1001), "epth");
    if (target == Target.INTERPRETER) return; // see testDeepInterpreter
    assertEquals("1500", target.run(directory, "depth=1500", DEPTH.formatted(1500)));
  }

  /** Programs that print 1, and the smallest depth with which they run. */
  private static final Map<String, Integer> CALLS =
      Map.ofEntries(
          Map.entry("fn(int) -> int f = fn(int n) -> n; io:println(f(1));", 1),
          Map.entry("fn() -> int f = fn() -> 1; fn() -> int g = fn() -> f(); io:println(g());", 2),
          Map.entry(
              "void g(int n) { assert n > 0; } fn(int) -> void f = fn(int n) -> g(n); f(1); io:println(1);",
              2),
          Map.entry("int one() { return 1; } fn() -> int f = one; io:println(f());", 1),
          Map.entry("int same(int n) { return n; } fn(int) -> int f = same; io:println(f(1));", 1),
          Map.entry(
              "int same(int n) { return n; } fn(int) -> int f = fn(int n) -> same(n);"
                  + " io:println(f(1));",
              2),
          Map.entry(
              "import functional; io:println(functional:map([0], fn(int n) -> n + 1)[0]);", 2),
          Map.entry("import functional; io:println(functional:map([1], std:str)[0]);", 2),
          Map.entry("int f(int n = 1) { return n; } io:println(f());", 1),
          Map.entry("int g() { return 1; } int f(int n = g()) { return n; } io:println(f());", 2),
          Map.entry(
              "int g() { return 1; } int f(int n = g()) { return n; }"
                  + " fn() -> int h = fn() -> f(); io:println(h());",
              3),
          Map.entry(
              "int f(int n, int m = if (n > 0) then f(n - 1) else 1) decreases(n) { return m; }"
                  + " io:println(f(5));",
              6));

  @ParameterizedTest
  @EnumSource
  void testDepthOfCalls(final Target target) throws Exception {
    final var header = "program test;\nimport io;\nimport std;\n";
    for (final var entry : CALLS.entrySet()) {
      final var source = header + entry.getKey();
      final var least = entry.getValue();
      assertEquals("1", target.run(directory, "depth=" + least, source), source);
      if (least == 1) continue;
      final var message = "Maximum call depth exceeded (" + (least - 1) + ") in: ";
      refused(target, "depth=" + (least - 1), source, message);
    }
  }

  /** Lambdas that call each other stop at the limit, before the stack of a target ends. */
  @ParameterizedTest
  @EnumSource
  void testDeepLambdas(final Target target) throws Exception {
    final var source =
        """
        program test;
        import io;
        fn(int) -> int wrap(fn(int) -> int f) { return fn(int n) -> f(n) + 1; }
        fn(int) -> int f = fn(int n) -> n;
        for i in 1..%d { f = wrap(f); }
        io:println(f(0));
        """;
    final var message = "Maximum call depth exceeded (1000) in: lambda";
    assertEquals("999", target.run(directory, "", source.formatted(999)));
    refused(target, "", source.formatted(1000), message);
    refused(target, "", source.formatted(200_000), message);
  }

  /** The default values of a call belong to it, so a recursion through them ends too. */
  @ParameterizedTest
  @EnumSource
  void testDeepDefaults(final Target target) throws Exception {
    final var source =
        """
        program test;
        import io;
        int f(int n, int m = if (n > 0) then f(n - 1) else 0) decreases(n) { return m + 1; }
        io:println(f(200000));
        """;
    refused(target, "", source, "Maximum call depth exceeded (1000) in: f");
  }

  /** The interpreter needs a larger stack than most threads have. */
  @Test
  void testDeepInterpreter() throws Exception {
    final var result = new AtomicReference<String>();
    final var source = DEPTH.formatted(4900);
    final var thread =
        new Thread(
            null,
            () -> result.set(execute(Target.INTERPRETER, "depth=5000", source)),
            "deep",
            256L * 1024 * 1024);
    thread.start();
    thread.join();
    assertEquals("4900", result.get());
  }

  /** Measures are kept for each call, so they need the same room. */
  @Test
  void testDeepMeasures() throws Exception {
    final var source = DEPTH.formatted(4900).replace("(int n) {", "(int n) decreases(n) {");
    for (final var target : List.of(Target.VM, Target.C)) {
      assertEquals("4900", target.run(directory, "depth=5000", source));
    }
  }

  @ParameterizedTest
  @EnumSource
  void testFile(final Target target) throws Exception {
    Files.writeString(directory.resolve("data.txt"), "0123456789");
    final var header = "program test;\nimport io;\nimport file;\n";
    final var path = "\"" + directory.resolve("data.txt") + "\"";
    final var whole =
        "io:println(case file:read(%s) of { Ok(text): text; Err(message): \"refused\"; });\n"
            .formatted(path);
    final var handle =
        """
        string content(File f) {
            return case file:%s(f) of { Ok(value): `${value}`; Err(message): "refused"; };
        }
        io:println(case file:open(%s, "r") of { Ok(f): content(f); Err(message): "refused"; });
        """;
    final var expected = new LinkedHashMap<String, String>();
    expected.put(whole, "0123456789");
    expected.put(handle.formatted("load", path), "0123456789");
    expected.put(handle.formatted("lines", path), "[0123456789]");
    for (final var entry : expected.entrySet()) {
      final var source = header + entry.getKey();
      assertEquals(entry.getValue(), target.run(directory, "file=10", source));
      assertEquals("refused", target.run(directory, "file=9", source));
    }
    final var load =
        "program test;\nimport io;\nimport json;\nio:println(json:load(%s));\n".formatted(path);
    refused(target, "file=9", load, "File exceeds the 9-byte read limit");
    final var bytes =
        "program test;\nimport io;\nimport binary;\n"
            + "const int id = binary:open(%s, \"r\");\n".formatted(path)
            + "io:println(binary:length(binary:read(id, 10)));\n";
    assertEquals("10", target.run(directory, "file=10", bytes));
    refused(target, "file=9", bytes, "bread: invalid read count 10");
  }

  /** {@code sread} counts characters, but the limit counts bytes. */
  @ParameterizedTest
  @EnumSource
  void testStream(final Target target) throws Exception {
    final var source =
        """
        program test;
        import io;
        import file;
        string part(Stream s, int n) {
            return case file:sread(s, n) of { Ok(text): text; Err(message): message; };
        }
        io:println(case file:sopen("%s", "r") of { Ok(s): part(s, 3); Err(m): m; });
        """
            .formatted(directory.resolve("text.txt"));
    for (final var text : List.of("abcd", "\u00e9\u00e9\u00e9\u00e9", "\ud83d\ude00ab\u00e9")) {
      Files.writeString(directory.resolve("text.txt"), text);
      final var expected = text.substring(0, text.offsetByCodePoints(0, 3));
      final var length = expected.getBytes(StandardCharsets.UTF_8).length;
      assertEquals(expected, target.run(directory, "file=" + length, source));
      if (length == 3) continue; // the count is refused
      refused(
          target,
          "file=" + (length - 1),
          source,
          "sread: text exceeds the " + (length - 1) + "-byte limit");
    }
    refused(target, "file=2", source, "sread: invalid count 3");
  }

  @ParameterizedTest
  @EnumSource
  void testMatches(final Target target) throws Exception {
    final var source =
        """
        program test;
        import io;
        import std;
        import strings;
        string text = "a";
        for i in 1..22 { text = text + text; }
        io:println(std:len(strings:findall(text, "a")));
        """;
    refused(target, "list=1000", source, "list size exceeds maximum of 1000");
  }

  /** The groups of all matches together need much more memory than those of one. */
  @Test
  void testMemoryOfMatches() throws Exception {
    final var source =
        """
        program test;
        import io;
        import std;
        import strings;
        string text = "a";
        for i in 1..17 { text = text + text; }
        io:println(std:len(strings:replaceall(text, "a|" + strings:repeat("(b)", 400), "")));
        """;
    final var file = Files.writeString(directory.resolve("groups.safe"), source);
    final var command = Target.java(SafeMain.class, "run", file.toString());
    command.add(1, "-Xmx64m");
    assertEquals("0", Target.output("", command));
  }

  @ParameterizedTest
  @EnumSource(names = {"INTERPRETER", "VM", "C"})
  void testVariable(final Target target) throws Exception {
    final var source = PRINT.replace("(1)", "(MAX_LIST_SIZE)");
    assertEquals("10000000", target.run(directory, "size=2000", source));
    assertEquals("2000", target.run(directory, "list=2000", source));
  }

  // ========== In Java, for each program ==========

  private static HostPolicy policy(final String limits) {
    return HostPolicy.sandbox().toBuilder().limits(Limits.parse(limits)).build();
  }

  private static String execute(final Target target, final String limits, final String source) {
    final var output = new StringWriter();
    try {
      final var parsed = SafeRuntime.parse(source, "program.safe", false);
      if (target == Target.VM) {
        final var compiler = new BytecodeCompiler();
        compiler.setRegistry(parsed.registry());
        final var module = compiler.compile(parsed.program());
        final var machine = new BytecodeVM(module, List.of(), policy(limits));
        machine.setOutput(output);
        machine.execute();
      } else {
        final var interpreter = new Interpreter(List.of(), policy(limits));
        interpreter.setRegistry(parsed.registry());
        interpreter.setOutput(output);
        interpreter.interpret(parsed.program());
      }
    } catch (final SAFEException exception) {
      return exception.getMessage();
    }
    return output.toString().strip();
  }

  @ParameterizedTest
  @EnumSource(names = {"INTERPRETER", "VM"})
  void testPolicy(final Target target) {
    final var source = SIZE.formatted(12);
    assertEquals("4097", execute(target, "size=5000", source));
    assertEquals("string size exceeds maximum of 4096 bytes", execute(target, "size=4096", source));
    assertTrue(execute(target, "depth=9", DEPTH.formatted(10)).contains("epth"));
    // Nothing stays when a program has ended, not even with an error.
    assertSame(Limits.environment(), Limits.current());
  }

  @ParameterizedTest
  @EnumSource(names = {"INTERPRETER", "VM"})
  void testThreads(final Target target) throws Exception {
    try (var executor = Executors.newFixedThreadPool(8)) {
      final var results = new ArrayList<Future<String>>();
      for (int i = 0; i < 80; i++) {
        final var limits = i % 2 == 0 ? "size=4096" : "size=5000";
        results.add(executor.submit(() -> execute(target, limits, SIZE.formatted(12))));
      }
      for (int i = 0; i < 80; i++) {
        final var expected = i % 2 == 0 ? "string size exceeds maximum of 4096 bytes" : "4097";
        assertEquals(expected, results.get(i).get());
      }
    }
  }

  private static String jvm(final String source) {
    try {
      return TestHelper.jvm(source);
    } catch (final SAFEException exception) {
      return exception.getMessage();
    }
  }

  /** A program that runs inside another one does not change the limits of the outer one. */
  @Test
  void testNested() throws Exception {
    final var outer = Limits.parse("size=4096");
    final var results =
        outer.run(
            () -> {
              final var first = execute(Target.INTERPRETER, "size=5000", SIZE.formatted(12));
              assertSame(outer, Limits.current());
              return List.of(first, jvm(SIZE.formatted(12)));
            });
    assertEquals(List.of("4097", "string size exceeds maximum of 4096 bytes"), results);
  }

  /** An application with limits of its own does not need a correct environment. */
  public static final class Application {
    public static void main(final String[] arguments) {
      final var parsed = SafeRuntime.parse(SIZE.formatted(12), "program.safe", false);
      final var interpreter = new Interpreter(List.of(), policy("size=4097"));
      interpreter.setRegistry(parsed.registry());
      interpreter.interpret(parsed.program());
    }
  }

  @Test
  void testPolicyWinsOverEnvironment() throws Exception {
    final var command = Target.java(Application.class);
    assertEquals("4097", Target.output("size=2000", command));
    assertEquals("4097", Target.output("wrong", command));
  }

  // ========== Script engine ==========

  @Test
  void testEngine() throws Exception {
    final var engine = new SAFEScriptEngineFactory().getScriptEngine();
    final var script = "string t = \"%s\"; t + t;".formatted("x".repeat(600));
    assertEquals(1200, engine.eval(script).toString().length());
    for (final var limits : List.of("size=1024", Limits.parse("size=1024"))) {
      engine.put("safe.limits", limits);
      final var error = assertThrows(ScriptException.class, () -> engine.eval(script));
      assertEquals("string size exceeds maximum of 1024 bytes", error.getMessage());
    }
    engine.put("safe.limits", "size=1");
    final var error = assertThrows(ScriptException.class, () -> engine.eval(script));
    assertEquals("safe.limits: size must be a number from 1024 to 1000000000", error.getMessage());
  }

  /** The limits of a script count for its bindings, whether they are lower or higher. */
  @Test
  void testBindings() throws Exception {
    final var length = "import std; std:len(value);";
    final var large = new HashMap<Object, String>();
    large.put("x".repeat(1025), "string size exceeds maximum of 1024 bytes");
    large.put(List.of("x".repeat(1025)), "string size exceeds maximum of 1024 bytes");
    large.put(new byte[1025], "bytes size exceeds maximum of 1024 bytes");
    large.put(Collections.nCopies(1001, 1L), "list size exceeds maximum of 1000");
    for (final var limits : List.of("size=1024,list=1000", Limits.parse("size=1024,list=1000"))) {
      for (final var entry : large.entrySet()) {
        for (final var script : List.of(length, "1;")) {
          final var engine = engine(limits, entry.getKey());
          assertEquals(
              entry.getValue(),
              assertThrows(ScriptException.class, () -> engine.eval(script)).getMessage());
          final var compiled = ((Compilable) engine).compile(script);
          assertEquals(
              entry.getValue(), assertThrows(ScriptException.class, compiled::eval).getMessage());
        }
      }
      assertEquals(1024L, engine(limits, "x".repeat(1024)).eval(length));
    }
    final var engine = engine("size=200000000", "x".repeat(70_000_000));
    assertEquals(70_000_000L, engine.eval(length));
    assertEquals(70_000_000L, ((Compilable) engine).compile(length).eval());
  }

  private static ScriptEngine engine(final Object limits, final Object value) {
    final var engine = new SAFEScriptEngineFactory().getScriptEngine();
    engine.put("safe.limits", limits);
    engine.put("value", value);
    return engine;
  }
}
