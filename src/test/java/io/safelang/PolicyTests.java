package io.safelang;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.safelang.compiler.jvm.JvmBackend;
import io.safelang.runtime.Capabilities;
import io.safelang.runtime.Host;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** What the environment permits a compiled program, and the system variables that it has. */
class PolicyTests {

  @TempDir Path temporary;

  /** The canonical directory of the test, which holds the root and a secret next to it. */
  private Path directory;

  private Path root;

  @BeforeEach
  void setup() throws Exception {
    directory = temporary.toRealPath();
    root = Files.createDirectories(directory.resolve("root/inner")).getParent();
    Files.writeString(root.resolve("inner/data.txt"), "inside");
    Files.writeString(directory.resolve("secret.txt"), "secret");
    Files.createDirectory(directory.resolve("rooted"));
    Files.writeString(directory.resolve("rooted/data.txt"), "secret");
    Files.createSymbolicLink(root.resolve("link"), directory);
    Files.createSymbolicLink(root.resolve("near"), Path.of("inner"));
  }

  private String execute(final Target target, final String root, final String statements)
      throws Exception {
    final var source = "program test;\nimport io;\nimport file;\n" + statements;
    return target.run(directory, Map.of("SAFE_FS_ROOT", root), source);
  }

  private static String read(final String path) {
    return "io:println(case file:read(\"%s\") of { Ok(text): text; Err(message): message; });\n"
        .formatted(path);
  }

  // ========== SAFE_FS_ROOT ==========

  @ParameterizedTest
  @EnumSource(names = {"JVM", "C", "WASM"})
  void testInsideRoot(final Target target) throws Exception {
    final var paths =
        List.of(
            "inner/data.txt",
            "inner/../inner/./data.txt",
            "near/data.txt",
            root + "/inner/data.txt",
            root + "//inner/../inner/data.txt");
    for (final var path : paths) {
      assertEquals("inside", execute(target, root.toString(), read(path)), path);
    }
    assertEquals("inside", execute(target, root + "/", read("inner/data.txt")));
    final var write = "file:write(\"inner/new.txt\", \"text\");\n" + read("inner/new.txt");
    assertEquals("text", execute(target, root.toString(), write));
    assertEquals("text", Files.readString(root.resolve("inner/new.txt")));
  }

  @ParameterizedTest
  @EnumSource(names = {"JVM", "C", "WASM"})
  void testOutsideRoot(final Target target) throws Exception {
    final var paths =
        List.of(
            "../secret.txt",
            "inner/../../secret.txt",
            directory + "/secret.txt",
            root + "/../secret.txt",
            directory + "/rooted/data.txt");
    for (final var path : paths) {
      final var output = execute(target, root.toString(), read(path));
      assertTrue(output.contains("path escapes the sandbox root"), path + ": " + output);
      assertFalse(output.contains("secret\n") || output.endsWith("secret"), path + ": " + output);
    }
  }

  /** The engine refuses such a link on Wasm, so that the file seems not to exist. */
  @ParameterizedTest
  @EnumSource(names = {"JVM", "C", "WASM"})
  void testLinkOutsideRoot(final Target target) throws Exception {
    final var output = execute(target, root.toString(), read("link/secret.txt"));
    assertFalse(output.endsWith("secret"), output);
    execute(target, root.toString(), "file:write(\"link/new.txt\", \"text\");\n");
    assertFalse(Files.exists(directory.resolve("new.txt")));
    execute(target, root.toString(), "io:println(file:delete(\"link/secret.txt\"));\n");
    assertTrue(Files.exists(directory.resolve("secret.txt")));
  }

  @ParameterizedTest
  @EnumSource(names = {"JVM", "C", "WASM"})
  void testWholeRoot(final Target target) throws Exception {
    final var source = "program test;\nimport io;\nimport file;\n" + read(root + "/inner/data.txt");
    // The engine opens this directory for a program on Wasm.
    assertEquals(
        "inside", target.run(Path.of("/"), directory, Map.of("SAFE_FS_ROOT", "/"), source));
  }

  @Test
  void testMissingRoot() throws Exception {
    final var output = execute(Target.WASM, directory + "/none", read("secret.txt"));
    assertTrue(output.contains("SAFE_FS_ROOT: cannot open the directory"), output);
  }

  // ========== SAFE_EXEC_ALLOW ==========

  @ParameterizedTest
  @EnumSource(names = {"JVM", "C"})
  void testCommands(final Target target) throws Exception {
    final var source =
        """
        program test;
        import io;
        import system;
        string text(string command) {
            return case system:exec([command, "1"]) of { Ok(output): "ran"; Err(message): message; };
        }
        io:println(text("echo") + ", " + text("true"));
        """;
    final var refused = "command not allowed: ";
    final var expected =
        Map.of(
            "echo,true", "ran, ran",
            "echo", "ran, " + refused + "true",
            "", refused + "echo, " + refused + "true");
    for (final var entry : expected.entrySet()) {
      final var environment = Map.of("SAFE_EXEC_ALLOW", entry.getKey());
      assertEquals(entry.getValue(), target.run(directory, environment, source));
    }
  }

  // ========== System variables ==========

  @ParameterizedTest
  @EnumSource
  void testVariables(final Target target) throws Exception {
    final var source =
        """
        program test;
        import io;
        int next(int MAX_TUPLE_SIZE) { return MAX_TUPLE_SIZE + 1; }
        string twice(string text) { return text + text; }
        io:println(MAX_LIST_SIZE + 1);
        io:println(MAX_TUPLE_SIZE);
        io:println(next(5));
        io:println(twice(VERSION));
        fn(int) -> int more = fn(int n) -> n + MAX_LIST_SIZE;
        io:println(more(2));
        """;
    assertEquals("2001\n64\n6\n1.01.0\n2002", target.run(directory, "list=2000", source).strip());
    final var own = "program test;\nimport io;\nconst int MAX_LIST_SIZE = 7;\n";
    assertEquals("7", target.run(directory, "list=2000", own + "io:println(MAX_LIST_SIZE);\n"));
  }

  @Test
  void testHostVariablesJVM() throws Exception {
    final var source = "program test;\nimport io;\nio:println(`${OS} ${ARCH}`);\n";
    final var expected = Host.CURRENT.system() + " " + Host.CURRENT.processor();
    assertEquals(expected, Target.JVM.run(directory, source));
    final var parsed = SafeRuntime.parse(source, "program.safe", false);
    final var error =
        assertThrows(
            SAFEException.class,
            () ->
                JvmBackend.classBytes(
                    parsed.program(), parsed.registry(), "Program", Capabilities.none()));
    assertTrue(error.getMessage().contains("'OS' requires capability ENVIRONMENT"));
  }

  /** A path can be longer than the operating system allows until it is normalized. */
  @ParameterizedTest
  @EnumSource(names = {"JVM", "C", "WASM"})
  void testLongPaths(final Target target) throws Exception {
    Files.writeString(root.resolve("a"), "wrong");
    Files.writeString(root.resolve("ab"), "right");
    final var source =
        """
        import strings;
        string show(ReadResult r) {
            return case r of {
                Ok(text): text;
                Err(message): if ("File name too long" in message) then "too long" else "other";
            };
        }
        for n in [1, 400, 480, 500, 510, 511, 512, 513, 520, 2000, 3000] {
            io:println(show(file:read(strings:repeat("./", n) + "ab")) + show(file:read(strings:repeat("./", n) + "/ab")));
        }
        io:println(show(file:read(strings:repeat("x/../", 1000) + "ab")));
        """;
    final var expected = "rightright\n".repeat(11) + "right";
    assertEquals(expected, execute(target, root.toString(), source).strip());
    final var names =
        """
        import strings;
        for n in [900, 1000, 1100, 5000] {
            const boolean found = case file:read(strings:repeat("abc/", n / 4) + "x") of { Ok(t): true; Err(m): false; };
            io:println(found);
        }
        """;
    for (final var place : List.of(root.toString(), directory + "/none")) {
      if (target == Target.WASM && place.endsWith("none")) continue; // it does not start
      assertEquals("false\nfalse\nfalse\nfalse", execute(target, place, names).strip());
    }
  }

  /** The limit also applies to what has no size, such as a device. */
  @ParameterizedTest
  @EnumSource
  void testLimitOfDevice(final Target target) throws Exception {
    final var source =
        """
        program test;
        import io;
        import file;
        import csv;
        io:println(case file:read("/dev/zero") of { Ok(t): "ok"; Err(m): m; });
        io:println(case file:open("/dev/zero", "r") of { Ok(f): "ok"; Err(m): m; });
        io:println(case file:read("/dev/null") of { Ok(t): "ok"; Err(m): m; });
        csv:load("/dev/zero");
        """;
    final var refused = "File exceeds the 5000-byte read limit: /dev/zero";
    final var output =
        target.run(Path.of("/dev"), directory, Map.of("SAFE_LIMITS", "file=5000"), source);
    assertTrue(output.contains(refused + "\n" + refused + "\nok\n"), output);
    assertEquals(3, output.split(refused, -1).length - 1, output);
  }

  /** A pipe has no size and no position. On Wasm, wasmtime does not wait for the writer. */
  @ParameterizedTest
  @EnumSource(names = {"INTERPRETER", "VM", "JVM", "C"})
  void testPipe(final Target target) throws Exception {
    final var pipe = directory.resolve("pipe");
    assertEquals(0, new ProcessBuilder("mkfifo", pipe.toString()).start().waitFor());
    final var source =
        """
        program test;
        import io;
        import file;
        io:println(case file:read("%s") of { Ok(t): t; Err(m): m; });
        """
            .formatted(pipe);
    for (final var length : List.of(10, 5000)) {
      final var writer =
          new ProcessBuilder(
                  "perl",
                  "-e",
                  "alarm 60; open(my $f, '>', $ARGV[0]); print $f 'a' x $ARGV[1];",
                  pipe.toString(),
                  length.toString())
              .start();
      final var expected =
          length == 10 ? "a".repeat(10) : "File exceeds the 1024-byte read limit: " + pipe;
      final var output = target.run(directory, Map.of("SAFE_LIMITS", "file=1024"), source);
      assertEquals(expected, output.strip());
      writer.waitFor();
    }
  }
}
