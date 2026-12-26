package io.safelang;

import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.safelang.bytecode.BytecodeModule;
import io.safelang.bytecode.BytecodeReader;
import io.safelang.bytecode.BytecodeVM;
import io.safelang.bytecode.BytecodeWriter;
import io.safelang.bytecode.ConstantPool;
import io.safelang.bytecode.Decompiler;
import io.safelang.bytecode.StrictChecker;
import io.safelang.compiler.bytecode.BytecodeCompiler;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.StringWriter;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Random;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;

/**
 * Changes random bytes of valid files. Each file is refused, ends, or stops with a SAFE error. The
 * constants stay as they are, because a loop with a changed bound can be valid but slow.
 */
class MutationTests {

  private static final int HEADER = 36;
  private static final int FILES = Integer.getInteger("mutation.files", 20_000);
  private static final long SEED = Long.getLong("mutation.seed", 5);

  private static final String[] PROGRAMS = {
    """
    program loops;
    import io;
    import std;
    int count = 0;
    for i in 1..3 { for c in "ab" { count = count + 1; } int j = 0; while (j < 2) bound (4) { j = j + 1; } }
    set<int> s = #{1, 2};
    map<string, int> m = {"a": 1, "b": 2};
    for x in s { count = count + x; }
    for k in m { count = count + m[k]; }
    io:println(std:str(count) + " " + std:str(3 in s));
    """,
    """
    program values;
    import io;
    enum Shape { Dot, Circle(int), Box(int, string) }
    type Point { int x; list<int> l; }
    int area(Shape s) { return case s of { Dot: 0; Circle(r) if r > 2: r * r; Circle(r): r; Box(w, n): w; }; }
    Point p = Point { x: 1, l: [1, 2, 3] };
    p.x = 4;
    p.l[1] = area(Circle(3)) + area(Box(2, "b")) + area(Dot);
    const (a, b) = (p.x, "t");
    io:println(p);
    const float f = if (a > 3 && b == "t") then 1.5 else 2.5;
    io:println(f);
    io:println((7 % 4) | (1 << 3) ^ ~2);
    """,
    """
    program calls;
    import io;
    import functional;
    int fact(int n) requires (n >= 0) ensures (result > 0) decreases (n) {
      return if (n <= 1) then 1 else n * fact(n - 1);
    }
    int twice(fn(int) -> int f, int x = 2) { return f(f(x)); }
    int run(int k) { fn(int) -> int g = fn(int y) -> y + k; return twice(g) + twice(g, 5); }
    int base = 3;
    io:println(fact(5));
    io:println(run(base));
    io:println(functional:map([1, 2, 3], fn(int v) -> v * 2));
    assert base == 3, "base";
    """
  };

  private static byte[] file(final String source) throws IOException {
    final var parsed = SafeRuntime.parse(source, "test.safe", false);
    final var compiler = new BytecodeCompiler();
    compiler.setRegistry(parsed.registry());
    final var output = new ByteArrayOutputStream();
    new BytecodeWriter().write(compiler.compile(parsed.program()), output);
    return output.toByteArray();
  }

  /** The number of bytes of the header and the constants. */
  private static int constants(final byte[] file) throws IOException {
    int size = HEADER;
    for (final var entry : read(file).pool().entries()) {
      size +=
          switch (entry) {
            case ConstantPool.StringEntry(String value) -> 3 + length(value);
            case ConstantPool.NameEntry(String value) -> 3 + length(value);
            default -> 9;
          };
    }
    return size;
  }

  private static int length(final String text) {
    return text.getBytes(StandardCharsets.UTF_8).length;
  }

  private static BytecodeModule read(final byte[] bytes) throws IOException {
    return new BytecodeReader().read(new ByteArrayInputStream(bytes));
  }

  private static byte[] change(final byte[] file, final int start, final Random random) {
    final var bytes = file.clone();
    final var changes = 1 + random.nextInt(3);
    for (int i = 0; i < changes; i++) {
      final var position =
          random.nextInt(20) == 0
              ? 4 + random.nextInt(28)
              : start + random.nextInt(bytes.length - start);
      bytes[position] =
          (byte)
              switch (random.nextInt(4)) {
                case 0 -> random.nextInt(256);
                case 1 -> bytes[position] + 1;
                case 2 -> bytes[position] - 1;
                default -> bytes[start + random.nextInt(bytes.length - start)];
              };
    }
    final var checksum = new CRC32();
    checksum.update(bytes, HEADER, bytes.length - HEADER);
    ByteBuffer.wrap(bytes).putInt(32, (int) checksum.getValue());
    return bytes;
  }

  /** Returns whether the file passed the checks. */
  private static boolean run(final byte[] bytes) throws IOException {
    final BytecodeModule module;
    try {
      module = read(bytes);
    } catch (final SAFEException refused) {
      return false;
    }
    new Decompiler().decompile(module);
    try {
      StrictChecker.check(module);
      final var machine = new BytecodeVM(module);
      machine.setOutput(new StringWriter());
      machine.execute();
    } catch (final SAFEException stopped) {
      if (stopped.getCause() instanceof RuntimeException) {
        // The VM reports it as a SAFE error, but the message comes from Java.
        assertTrue(stopped.getCause() instanceof SAFEException, () -> trace(stopped));
      }
    }
    return true;
  }

  private static String trace(final Throwable failure) {
    final var cause = failure.getCause();
    return cause + " at " + cause.getStackTrace()[0];
  }

  @Test
  void testRandomChanges() throws IOException {
    final var random = new Random(SEED);
    int passed = 0;
    for (final var program : PROGRAMS) {
      final var file = file(program);
      final var start = constants(file);
      for (int i = 0; i < FILES / PROGRAMS.length + 1; i++) {
        final var bytes = change(file, start, random);
        try {
          if (assertTimeoutPreemptively(Duration.ofSeconds(20), () -> run(bytes))) passed++;
        } catch (final Throwable failure) {
          fail(failure + "\n" + HexFormat.of().formatHex(bytes), failure);
        }
      }
    }
    // Enough files pass the checks, so running them is tested too.
    assertTrue(passed > FILES / 20, "passed: " + passed);
    System.out.println("passed the checks: " + passed + " of " + FILES);
  }
}
