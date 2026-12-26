package io.safelang;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Checks that a failed contract gives the same message on every target. */
class ContractTests {

  @TempDir Path directory;

  private void fails(final Target target, final String expected, final String call)
      throws Exception {
    final var source =
        """
        program contracts;
        import io;
        int low(int x = 0 - 1) requires(x > 0) { return x; }
        int high(int x) ensures(result > 0) { return x; }
        void quiet(int x) ensures(x > 0) { return; }
        void silent(int x) ensures(x > 0) { io:print(""); }
        %s
        """
            .formatted(call);
    assertEquals("failed: " + expected, target.run(directory, source));
  }

  @ParameterizedTest
  @EnumSource
  void testRequires(final Target target) throws Exception {
    fails(target, "Requires contract failed for function: low", "io:println(low(0));");
  }

  @ParameterizedTest
  @EnumSource
  void testDefault(final Target target) throws Exception {
    fails(target, "Requires contract failed for function: low", "io:println(low());");
  }

  @ParameterizedTest
  @EnumSource
  void testEnsures(final Target target) throws Exception {
    fails(target, "Ensures contract failed for function: high", "io:println(high(0));");
    fails(target, "Ensures contract failed for function: quiet", "quiet(0);");
    fails(target, "Ensures contract failed for function: silent", "silent(0);");
  }
}
