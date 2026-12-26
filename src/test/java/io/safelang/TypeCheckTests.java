package io.safelang;

import static org.junit.jupiter.api.Assertions.*;

import io.safelang.analyzer.SemanticAnalyzer;
import io.safelang.analyzer.SemanticException;
import io.safelang.parser.SAFEParser;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class TypeCheckTests {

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

  // --- Negative tests: type mismatches that should be rejected ---

  @Test
  void mapValueNestedMapInsteadOfInt() {
    assertThrows(
        SemanticException.class,
        () ->
            analyze(
                """
                program test;
                map<string, int> x = {"a": {"x": 1}};
                """));
  }

  @Test
  void listAssignedToInt() {
    assertThrows(
        SemanticException.class,
        () ->
            analyze(
                """
                program test;
                int x = [1, 2, 3];
                """));
  }

  @Test
  void mapValueListInsteadOfInt() {
    assertThrows(
        SemanticException.class,
        () ->
            analyze(
                """
                program test;
                map<string, int> x = {"a": [1, 2]};
                """));
  }

  @Test
  void mapAssignedToList() {
    assertThrows(
        SemanticException.class,
        () ->
            analyze(
                """
                program test;
                list<int> x = {"a": 1};
                """));
  }

  @Test
  void intLiteralAssignedToString() {
    assertThrows(
        SemanticException.class,
        () ->
            analyze(
                """
                program test;
                string x = 42;
                """));
  }

  @Test
  void stringLiteralAssignedToInt() {
    assertThrows(
        SemanticException.class,
        () ->
            analyze(
                """
                program test;
                int x = "hello";
                """));
  }

  @Test
  void mixedElementTypesInList() {
    assertThrows(
        SemanticException.class,
        () ->
            analyze(
                """
                program test;
                list<int> x = [1, "two", 3];
                """));
  }

  // --- Positive tests: valid declarations should parse successfully ---

  @Test
  void correctNestedMapType() {
    assertDoesNotThrow(
        () ->
            analyze(
                """
                program test;
                map<string, map<string, int>> x = {"a": {"x": 1}};
                """));
  }

  @Test
  void correctNestedListType() {
    assertDoesNotThrow(
        () ->
            analyze(
                """
                program test;
                list<list<int>> x = [[1, 2], [3, 4]];
                """));
  }

  @Test
  void correctMapOfListType() {
    assertDoesNotThrow(
        () ->
            analyze(
                """
                program test;
                map<string, list<int>> x = {"a": [1, 2, 3]};
                """));
  }

  @Test
  void emptyListAllowed() {
    assertDoesNotThrow(
        () ->
            analyze(
                """
                program test;
                list<int> x = [];
                """));
  }

  @Test
  void emptyMapAllowed() {
    assertDoesNotThrow(
        () ->
            analyze(
                """
                program test;
                map<string, int> x = {};
                """));
  }

  @Test
  void testUnknownTypes() {
    final var programs =
        Map.of(
            "int f(Nope x) { return 1; }", "Unknown type: Nope",
            "list<Nope> f() { return []; }", "Unknown type: Nope",
            "type T { map<string, int|Nope> m; }", "Unknown type: Nope",
            "enum E { A(Nope), B }", "Unknown type: Nope",
            "type A = fn(int) -> Nope;", "Unknown type: Nope",
            "int f(Parsed x) { return 1; }", "Unknown type: Parsed",
            "int f(json:Parsed x) { return 1; }", "Module 'json' has no public type 'Parsed'",
            "int f(json:Nope x) { return 1; }", "Module 'json' has no public type 'Nope'",
            "int f(xml:Xml x) { return 1; }",
                "Unknown type: xml.Xml. Module 'xml' is not imported");
    programs.forEach(
        (code, message) -> {
          final var exception =
              assertThrows(
                  SemanticException.class,
                  () -> TestHelper.analyze("program test; import json; " + code),
                  code);
          assertTrue(exception.getMessage().contains(message), exception.getMessage());
        });
  }

  @Test
  void testEndlessTypes() {
    for (final var code :
        List.of(
            "type S { S s; }",
            "type S { T t; } type T { int x; S s; }",
            "type S { (int, S) pair; }")) {
      final var exception =
          assertThrows(
              SemanticException.class, () -> TestHelper.analyze("program test; " + code), code);
      assertTrue(exception.getMessage().contains("'S' contains itself"), exception.getMessage());
    }
    TestHelper.analyze(
        "program test; type S { list<S> l; E e; S|int u; fn(S) -> S f; } enum E { Has(S), No }");
  }

  @Test
  void testKnownTypes() {
    TestHelper.analyze(
        "program test; import json; import xml { parse };"
            + " type First { Second second; } type Second { int x; } type Box<T> { T value; }"
            + " int f(First a, json:Json b, Json c, xml:Xml d) { return 1; }");
  }

  /** A guard only checks the variables of its pattern. */
  @Test
  void testGuardWritesRejected() {
    final var start =
        "program test; enum E { A(int), L(list<int>), N } type P { int x; } enum Q { B(P) } ";
    final var guards =
        Map.of(
            "x", "int r = case A(1) of { A(x) if (do { x = 2; x > 1 }): x; _: 0; };",
            "l", "int r = case L([1]) of { L(l) if (do { l[0] = 2; true }): l[0]; _: 0; };",
            "p", "int r = case B(P { x: 1 }) of { B(p) if (do { p.x = 2; true }): p.x; };",
            "y",
                "int r = case A(1) of { A(y) if (case A(2) of { A(z): do { y = z; true }; _: true; }): y; _: 0; };");
    for (final var entry : guards.entrySet()) {
      final var error =
          assertThrows(SemanticException.class, () -> TestHelper.analyze(start + entry.getValue()));
      final var text = "A guard cannot change '" + entry.getKey() + "'";
      assertTrue(error.getMessage().contains(text), error.getMessage());
    }
    TestHelper.analyze(
        start
            + "int n = 0; int r = case A(1) of { A(x) if (do { int y = x; y = y + 1; n = y; y > 1 }):"
            + " do { x = 3; x }; _: 0; };"
            + "int s = case A(1) of { A(x) if (case A(2) of { A(z): do { z = 3; true }; _: true; }): x;"
            + " _: 0; };");
  }

  /** The types that stand for the type parameters of a struct or enum. */
  @Test
  void testTypeParameters() {
    final var opt = "enum Opt<T> { None, Has(T) } ";
    final var box = "type P { int x; } type Box<U> { U v; } ";
    final var pair = "type Pair<T> { T a; T b; } ";
    final var cases =
        List.of(
            List.of("expected Opt<string> but got Opt<int>", opt + "Opt<string> o = Has(1);"),
            List.of(
                "expected Opt<string> but got Opt<int>",
                "enum Opt { None, Has(?T) } Opt<string> o = Has(1);"),
            List.of(
                "'Box' has 1 type parameter(s) but got 2",
                box + "int f(Box<int, int> b) { return 1; }"),
            List.of(
                "Field 'b' of type 'Pair': expected int but got string",
                pair + "Pair<int> p = Pair { a: 1, b: \"x\" };"),
            List.of(
                "Field 'v': expected int but got string",
                box + "Box<int> b = Box { v: 1 }; b.v = \"s\";"),
            List.of(
                "whose type is a type parameter",
                box + "Box<P> b = Box { v: P { x: 1 } }; b.v.x = 2;"),
            List.of(
                "expected string but got int",
                opt + "Opt<int> o = Has(1); string s = case o of { Has(v): v; None: 0; };"));
    for (final var entry : cases) {
      final var exception =
          assertThrows(
              SemanticException.class,
              () -> TestHelper.analyze("program test; " + entry.getLast()),
              entry.getLast());
      assertTrue(
          exception.getMessage().contains(entry.getFirst()),
          entry.getFirst() + " <- " + exception.getMessage());
    }
    TestHelper.analyze(
        "program test; import functional; "
            + opt
            + box
            + "Opt<string> o = None; o = Has(\"a\"); Box<Opt<string>> b = Box { v: o };"
            + " list<Box<int>> l = [Box { v: 1 }];"
            + " list<int> m = functional:map(l, fn(Box<int> i) -> i.v + 1);");
  }
}
