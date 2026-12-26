package io.safelang.compiler.wasm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.safelang.SafeRuntime;
import io.safelang.runtime.Capabilities;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Collectors;
import java.util.stream.DoubleStream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Values whose form on Wasm differs from the other targets: floats, and files read by WASI. */
class WasmValueTests {

  private static final String HEADER = "program test;\nimport io;\nimport std;\nimport file;\n";

  @TempDir Path temporary;

  private Path directory;

  @BeforeEach
  void setup() throws Exception {
    directory = temporary.toRealPath();
  }

  private static void require() throws Exception {
    if ("true".equals(System.getenv("SAFE_REQUIRE_TARGETS"))) return;
    try {
      new ProcessBuilder("wasmtime", "--version").start().waitFor();
    } catch (final IOException exception) {
      Assumptions.abort("wasmtime not available");
    }
  }

  private String run(final String source) throws Exception {
    require();
    final var parsed = SafeRuntime.parse(source, "program.safe", false);
    final var pipeline = new WasmPipeline(parsed.registry(), Capabilities.all());
    final var options =
        new WasmPipeline.RunOptions(List.of(), null, Map.of(), List.of(directory.toString()));
    final var status = WasmPipeline.runWithStatus(pipeline.compile(parsed.program()), options);
    return (status.exit() == 0 ? "" : "failed: ") + status.output().stripTrailing();
  }

  private List<String> print(final double[] values) throws Exception {
    final var source =
        DoubleStream.of(values)
            .mapToObj(value -> "io:println(" + new BigDecimal(value).toPlainString() + ");")
            .map(line -> line.contains(".") ? line : line.replace(");", ".0);"))
            .collect(Collectors.joining("\n", HEADER, "\n"));
    return run(source).lines().toList();
  }

  /** Numbers with up to 14 digits look as in Java. */
  @Test
  void testShortFloats() throws Exception {
    final var values =
        new double[] {
          0.0,
          0.1,
          0.25,
          0.3,
          1.0,
          1.5,
          9.99,
          100.0,
          0.001,
          0.000999,
          1234567.0,
          9999999.0,
          1.0e7,
          12345678.0,
          123456789.125,
          1.0e21,
          1.0e22,
          5.0e-7,
          1.0e100,
          2.5e-100,
          3.14159265358979,
          -0.5,
          -1.0e-5,
          -2.0e10,
          0.0078125,
          1.0e300,
          1.0e-300
        };
    final var expected = DoubleStream.of(values).mapToObj(Double::toString).toList();
    assertEquals(expected, print(values));
  }

  /** Floats keep all their bits, and look as in Java. */
  @Test
  void testRandomFloats() throws Exception {
    final var random = new Random(7);
    final var values =
        DoubleStream.concat(
                DoubleStream.of(
                    Double.MAX_VALUE, Double.MIN_NORMAL, 1.0 / 3, Math.PI, Math.E, 0.1 + 0.2, 1e23),
                DoubleStream.generate(
                        () -> (random.nextDouble() - 0.5) * Math.pow(10, random.nextInt(-290, 290)))
                    .limit(200))
            .toArray();
    final var expected = DoubleStream.of(values).mapToObj(Double::toString).toList();
    assertEquals(expected, print(values));
  }

  @Test
  void testDecimal() throws Exception {
    final var texts = List.of("0.1", "-2.5", "3.14159", "1e3", "1.5E-7", "12345678901234567890.5");
    final var source =
        texts.stream()
            .map("io:println(std:decimal(\"%s\"));"::formatted)
            .collect(Collectors.joining("\n", HEADER, "\n"));
    assertEquals(
        List.of("0.1", "-2.5", "3.14159", "1000.0", "1.5E-7", "1.2345678901234567E19"),
        run(source).lines().toList());
  }

  @Test
  void testLongLines() throws Exception {
    final var line = "x".repeat(10_000);
    Files.writeString(directory.resolve("lines.txt"), line + "\r\n\n" + line + "y\nlast");
    final var source =
        """
        OpenResult opened = file:open("%s/lines.txt", "r");
        File f = case opened of { Ok(f): f; Err(m): File { id: 0 - 1, path: "" }; };
        list<string> none = [];
        list<string> all = case file:lines(f) of { Ok(l): l; Err(m): none; };
        for text in all { io:println(std:len(text)); }
        io:println(f.path);
        file:close(f);
        io:println(case file:open("%s/missing.txt", "r") of { Ok(f): "opened"; Err(m): m; });
        """
            .formatted(directory, directory);
    assertEquals(
        "10001\n0\n10001\n4\n"
            + directory
            + "/lines.txt\nCannot open file: "
            + directory
            + "/missing.txt",
        run(HEADER + source));
  }

  /** Blocks above 64 KiB are not used again, so many growing copies would fill the memory. */
  @Test
  void testLargeFile() throws Exception {
    final var size = 40_000_000;
    Files.writeString(directory.resolve("large.txt"), "0123456789".repeat(size / 10));
    final var source =
        "io:println(case file:read(\"%s/large.txt\") of { Ok(t): std:len(t); Err(m): 0 - 1; });"
            .formatted(directory);
    final var output = run(HEADER + source);
    assertTrue(output.equals(Integer.toString(size)), output);
  }
}
