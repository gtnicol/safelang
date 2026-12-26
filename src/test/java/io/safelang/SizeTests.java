package io.safelang;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * A string and a bytes value have a largest size on every target, so that doubling one ends with an
 * error. {@link LimitsTests} changes it.
 */
class SizeTests {

  /** {@code big} has exactly the largest size; {@code half} has half of it. */
  private static final String HEADER =
      """
      program test;
      import io;
      import std;
      import strings;
      import collections;
      string grow(string start, int times) {
          string text = start;
          for i in 1..times { text = text + text; }
          return text;
      }
      const string half = grow("0123456789abcdef", 21);
      const string big = half + half;
      """;

  @TempDir Path directory;

  private void refused(final Target target, final String program) throws Exception {
    refused(target, "string", program);
  }

  private void refused(final Target target, final String kind, final String program)
      throws Exception {
    final var output = target.run(directory, program);
    assertTrue(output.startsWith("failed: "), program + output);
    assertTrue(output.contains(kind + " size exceeds maximum of 67108864 bytes"), output);
  }

  @ParameterizedTest
  @EnumSource
  void testLargest(final Target target) throws Exception {
    assertEquals("67108864", target.run(directory, HEADER + "io:println(std:len(big));"));
  }

  @ParameterizedTest
  @EnumSource
  void testDoubling(final Target target) throws Exception {
    refused(target, HEADER + "io:println(std:len(grow(\"x\", 60)));");
  }

  @ParameterizedTest
  @EnumSource
  void testBuilders(final Target target) throws Exception {
    final var expressions =
        List.of(
            "big + \"x\"",
            "`${half}${half}x`",
            "strings:join([half, half], \",\")",
            "strings:replace(\"aaaaaaaa\", \"a\", grow(\"x\", 24))",
            "std:str([half, half])",
            "std:str({\"a\": half, \"b\": half})");
    for (final var expression : expressions) {
      refused(target, HEADER + "io:println(std:len(%s));".formatted(expression));
    }
  }

  @ParameterizedTest
  @EnumSource
  void testPatternReplacement(final Target target) throws Exception {
    // A short text and a long replacement, because the steps of a pattern are limited too.
    refused(
        target,
        HEADER + "io:println(std:len(strings:replaceall(\"aaaaaaaa\", \"a\", grow(\"x\", 24))));");
  }

  /**
   * One match whose replacement repeats a group until the text has 2 GiB. C and Wasm have no
   * groups.
   */
  @ParameterizedTest
  @EnumSource(names = {"INTERPRETER", "VM", "JVM"})
  void testPatternGroups(final Target target) throws Exception {
    refused(
        target,
        HEADER
            + "io:println(std:len(strings:replaceall(grow(\"a\", 14), \"(a+)\", grow(\"$1\", 17))));");
  }

  @ParameterizedTest
  @EnumSource
  void testSizeCountsBytes(final Target target) throws Exception {
    // Three bytes each: 16 Mi characters fit in no string.
    refused(target, HEADER + "io:println(std:len(grow(\"\\u20ac\", 25)));");
  }

  @ParameterizedTest
  @EnumSource
  void testManyCopies(final Target target) throws Exception {
    // One call that asks for 32 TiB must not reserve it first.
    refused(
        target,
        HEADER
            + """
            list<string> copies = [];
            for i in 1..1000000 { copies = collections:append(copies, half); }
            io:println(std:len(strings:join(copies, "")));
            """);
  }

  // ========== bytes ==========

  private static final String BYTES =
      """
      program test;
      import io;
      import binary;
      bytes grow(int times) {
          bytes data = binary:pack(7, 1);
          for i in 1..times { data = binary:concat(data, data); }
          return data;
      }
      """;

  @ParameterizedTest
  @EnumSource
  void testLargestBytes(final Target target) throws Exception {
    final var program = BYTES + "io:println(binary:length(grow(26)));";
    assertEquals("67108864", target.run(directory, program));
    final var allocated = BYTES + "io:println(binary:length(binary:alloc(67108864)));";
    assertEquals("67108864", target.run(directory, allocated));
  }

  @ParameterizedTest
  @EnumSource
  void testBytes(final Target target) throws Exception {
    final var expressions =
        List.of("grow(60)", "binary:concat(grow(26), grow(0))", "binary:alloc(67108865)");
    for (final var expression : expressions) {
      refused(target, "bytes", BYTES + "io:println(binary:length(%s));".formatted(expression));
    }
    refused(target, BYTES + "const string text = binary:hex(grow(26));\nio:println(1);");
  }
}
