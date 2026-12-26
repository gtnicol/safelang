package io.safelang;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.safelang.runtime.Capabilities;
import io.safelang.runtime.Host;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** The names of the system and the processor are the same on every target. */
class HostTests {

  private static final String SOURCE =
      "program test;\nimport io;\nstring all() { return `${OS} ${PLATFORM} ${ARCH} ${OS_VERSION}`; }\n"
          + "io:println(all());\n";

  @TempDir Path directory;

  @ParameterizedTest
  @EnumSource
  void testValues(final Target target) throws Exception {
    final var host = target == Target.WASM ? Host.WASI : Host.CURRENT;
    assertEquals(
        host.system() + " " + host.system() + " " + host.processor() + " " + host.version(),
        target.run(directory, SOURCE));
  }

  @Test
  void testCurrent() {
    assertTrue(Set.of("macos", "linux", "windows").contains(Host.CURRENT.system()));
    assertTrue(Set.of("x86_64", "aarch64").contains(Host.CURRENT.processor()));
  }

  @Test
  void testPermissionWasm() {
    final var file = directory.resolve("test.safe").toString();
    final var error =
        assertThrows(
            SAFEException.class,
            () -> SafeRuntime.wasm(SOURCE, file, false, List.of(), Capabilities.none()));
    assertTrue(error.getMessage().contains("'OS' requires capability ENVIRONMENT"));
  }
}
