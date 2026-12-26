package io.safelang;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.safelang.runtime.Capability;
import io.safelang.runtime.HostPolicy;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Results do not depend on the language settings of the machine. */
class LocaleTests {

  private static final String SOURCE =
      """
      program test;
      import io;
      import std;
      import strings;
      io:println(std:typeof(1));
      io:println(strings:upper("title i"));
      io:println(strings:lower("TITLE I"));
      """;
  private static final String EXPECTED = "int\nTITLE I\ntitle i";

  private final Locale saved = Locale.getDefault();

  @BeforeEach
  void setup() {
    Locale.setDefault(Locale.forLanguageTag("tr-TR"));
  }

  @AfterEach
  void teardown() {
    Locale.setDefault(saved);
  }

  @Test
  void testInterpreter() {
    assertEquals(EXPECTED, TestHelper.run(SOURCE));
  }

  @Test
  void testVM() {
    assertEquals(EXPECTED, TestHelper.bytecode(SOURCE));
  }

  @Test
  void testJVM() {
    assertEquals(EXPECTED, TestHelper.jvm(SOURCE));
  }

  @Test
  void testCapability() {
    assertEquals(Capability.STDIN, Capability.parse("STDIN"));
    assertEquals(Capability.FILESYSTEM, Capability.parse("FILESYSTEM"));
  }

  @Test
  void testHosts() {
    final var policy =
        HostPolicy.sandbox().toBuilder().netAllow(List.of("*.INTERN.example")).build();
    assertTrue(policy.hostAllowed("site.intern.example"));
  }

  @Test
  void testMessage() {
    final var source = "program test;\nimport io;\nio:println(io:input(\"\"));\n";
    final var failure =
        assertThrows(SAFEException.class, () -> SafeRuntime.jvm(source, "test.safe", false));
    assertTrue(failure.getMessage().contains("--allow stdin"), failure.getMessage());
  }

  @Test
  void testNumbersInMessages() {
    Locale.setDefault(Locale.forLanguageTag("ar-EG-u-nu-arab"));
    assertEquals("text (at line 12, column 3)", new SAFEException("text", 12, 3).getMessage());
  }
}
