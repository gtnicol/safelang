package io.safelang.runtime;

import java.util.Locale;

/**
 * What {@code OS}, {@code ARCH}, {@code OS_VERSION} and {@code PLATFORM} are. The names are the
 * same on every target, although Java and C get other ones from the system. {@code safe_host} in
 * {@code safe_runtime.h} has the same rules.
 *
 * @param system {@code macos}, {@code linux}, {@code windows}, {@code wasi}, or the name that the
 *     system has for itself, in lower case
 * @param processor {@code x86_64}, {@code aarch64}, {@code wasm32}, or another name in lower case
 * @param version the version of macOS, or of the kernel on other systems
 */
public record Host(String system, String processor, String version) {

  /** The machine that runs this program. */
  public static final Host CURRENT =
      of(
          System.getProperty("os.name"),
          System.getProperty("os.arch"),
          System.getProperty("os.version"));

  /** What a WebAssembly module runs on. It cannot ask for the machine below. */
  public static final Host WASI = new Host("wasi", "wasm32", "preview1");

  static Host of(final String system, final String processor, final String version) {
    final var name = system.toLowerCase(Locale.ROOT);
    final var machine = processor.toLowerCase(Locale.ROOT);
    return new Host(
        name.startsWith("mac") ? "macos" : name.startsWith("windows") ? "windows" : name,
        switch (machine) {
          case "amd64" -> "x86_64";
          case "arm64" -> "aarch64";
          default -> machine;
        },
        version);
  }

  /** The value of a system variable, or null if it does not depend on the host. */
  public String value(final String variable) {
    return switch (variable) {
      case "OS", "PLATFORM" -> system;
      case "ARCH" -> processor;
      case "OS_VERSION" -> version;
      default -> null;
    };
  }
}
