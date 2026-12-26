package io.safelang;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Checks that no function, lambda or library function takes NaN, which it would hand on unnoticed.
 */
class NaNTests {

  @TempDir Path directory;

  private void rejects(final Target target, final String parameter, final String name)
      throws Exception {
    final var source =
        """
        program nan;
        import io;
        import math;
        type Real = float;
        %s %s(%s value) { return value; }
        io:println(%s(math:sqrt(0.0 - 1.0)));
        """
            .formatted(parameter, name, parameter, name);
    assertEquals(
        "failed: NaN is not allowed as an argument to function '" + name + "'",
        target.run(directory, source));
  }

  @ParameterizedTest
  @EnumSource
  void testFloat(final Target target) throws Exception {
    rejects(target, "float", "same");
  }

  @ParameterizedTest
  @EnumSource
  void testAlias(final Target target) throws Exception {
    rejects(target, "Real", "real");
  }

  @ParameterizedTest
  @EnumSource
  void testUnion(final Target target) throws Exception {
    rejects(target, "int|float", "either");
  }

  @ParameterizedTest
  @EnumSource
  void testGeneric(final Target target) throws Exception {
    rejects(target, "?T", "any");
  }

  /** Each statement passes NaN to the function {@code name}. */
  private void stops(final Target target, final String name, final String... statements)
      throws Exception {
    for (final var statement : statements) {
      final var source =
          """
          program nan;
          import io;
          import std;
          import math;
          import collections;
          import functional;
          float bad() { return math:sqrt(0.0 - 1.0); }
          int|float either() { return bad(); }
          float same(float x, float y = bad()) { return x; }
          float one(float x) { return x; }
          %s
          """
              .formatted(statement);
      final var output = target.run(directory, source);
      // The interpreter and the VM also name the module.
      final var pattern =
          "failed: NaN is not allowed as an argument to function '([a-z]+[:$])?" + name + "'";
      assertTrue(output.matches(pattern), statement + ": " + output);
    }
  }

  @ParameterizedTest
  @EnumSource
  void testLambda(final Target target) throws Exception {
    stops(
        target,
        "lambda",
        "fn(float) -> float f = fn(float x) -> x; io:println(f(bad()));",
        "io:println(functional:map([bad()], fn(float x) -> 1));",
        "io:println(functional:map([bad()], fn(x) -> 1));",
        "io:println(functional:fold([bad()], 0.0, fn(float a, float b) -> a));");
  }

  @ParameterizedTest
  @EnumSource
  void testLibrary(final Target target) throws Exception {
    stops(target, "println", "io:println(bad());", "io:println(either());");
    stops(target, "println", "io:println(if (1 > 2) then 1.0 else either());");
    stops(target, "str", "string s = std:str(bad());");
    stops(target, "abs", "float a = math:abs(bad());");
    stops(target, "max", "float a = math:max(1.0, bad());");
    stops(target, "contains", "boolean b = collections:contains([1.0], bad());");
    stops(
        target,
        "append",
        "list<float> l = collections:append([1.0], bad());",
        "list<float> l = [1.0]; l = collections:append(l, bad());");
  }

  @ParameterizedTest
  @EnumSource
  void testFunctionValue(final Target target) throws Exception {
    stops(target, "one", "io:println(functional:map([bad()], one));");
  }

  @ParameterizedTest
  @EnumSource
  void testDefault(final Target target) throws Exception {
    stops(target, "same", "io:println(same(1.0));");
  }

  @ParameterizedTest
  @EnumSource
  void testBeforeContract(final Target target) throws Exception {
    final var source =
        """
        program nan;
        import io;
        import math;
        float low(float x) requires(x > 0.0) { return x; }
        io:println(low(math:sqrt(0.0 - 1.0)));
        """;
    assertEquals(
        "failed: NaN is not allowed as an argument to function 'low'",
        target.run(directory, source));
  }

  /** NaN is still a value that a program can calculate, keep and print as part of a text. */
  @ParameterizedTest
  @EnumSource
  void testKept(final Target target) throws Exception {
    final var source =
        """
        program nan;
        import io;
        import math;
        float bad = math:sqrt(0.0 - 1.0);
        io:println(`${bad}`);
        io:println([bad]);
        """;
    assertEquals("NaN\n[NaN]", target.run(directory, source));
  }
}
