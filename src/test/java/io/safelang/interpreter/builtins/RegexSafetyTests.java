package io.safelang.interpreter.builtins;

import static org.junit.jupiter.api.Assertions.*;

import io.safelang.interpreter.InterpreterException;
import io.safelang.runtime.BuiltinExecutors;
import io.safelang.runtime.Limits;
import io.safelang.runtime.SAFEValue;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** A regular expression takes time in proportion to the text, and stops at the limit of steps. */
class RegexSafetyTests {

  private BuiltinExecutors executors;
  private Limits limits = Limits.defaults();

  @BeforeEach
  void setup() {
    executors = new BuiltinExecutors();
    StringBuiltins.register(executors);
  }

  private SAFEValue call(final String name, final SAFEValue... args) {
    return limits.run(() -> executors.get(name).execute(List.of(args)));
  }

  /** An engine that goes back to try other ways needs exponential time for this pattern. */
  @Test
  void testNestedRepeatsAreFast() {
    final var text = SAFEValue.ofString("a".repeat(28) + "X");
    final var pattern = SAFEValue.ofString("(.*a){20}");
    assertTimeoutPreemptively(
        Duration.ofSeconds(5),
        () -> {
          assertTrue(call("matches", text, pattern).asBoolean());
          assertFalse(call("matches", text, SAFEValue.ofString("(.*a){20}$")).asBoolean());
          assertEquals("xX", call("replaceall", text, pattern, SAFEValue.ofString("x")).asString());
        });
  }

  @Test
  void testStepLimit() {
    limits = Limits.parse("steps=1000");
    final var text = SAFEValue.ofString("a".repeat(2000));
    final var pattern = SAFEValue.ofString("b");
    final var error =
        assertThrows(InterpreterException.class, () -> call("matches", text, pattern));
    assertTrue(error.getMessage().contains("step budget"), error.getMessage());
  }

  @Test
  void testNormalRegexStillWorks() {
    assertTrue(
        call("matches", SAFEValue.ofString("hello123"), SAFEValue.ofString("[a-z]+[0-9]+"))
            .asBoolean());
    final var all =
        call("findall", SAFEValue.ofString("a1b2c3"), SAFEValue.ofString("[0-9]")).asList();
    assertEquals(3, all.size());
    assertEquals(
        "X-X",
        call(
                "replaceall",
                SAFEValue.ofString("a-b"),
                SAFEValue.ofString("[a-z]"),
                SAFEValue.ofString("X"))
            .asString());
  }
}
