package io.safelang;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Checks that a wrong replacement stops the program on every target. */
class RegexTests {

  @TempDir Path directory;

  private void fails(final Target target, final String replacement, final String message)
      throws Exception {
    final var source =
        """
        program regex;
        import io;
        import strings;
        io:println(strings:replaceall("ab", "a", "%s"));
        """
            .formatted(replacement);
    final var output = target.run(directory, source);
    assertTrue(output.startsWith("failed: ") && output.endsWith(message), output);
  }

  @ParameterizedTest
  @EnumSource
  void testReplacement(final Target target) throws Exception {
    fails(target, "$1", "No group 1");
    fails(target, "x$", "Illegal group reference: group index is missing");
    fails(target, "$x", "Illegal group reference");
    fails(target, "x\\\\", "character to be escaped is missing");
  }
}
