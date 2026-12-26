package io.safelang;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.safelang.bytecode.Assembler;
import io.safelang.bytecode.BytecodeException;
import io.safelang.bytecode.BytecodeModule;
import io.safelang.bytecode.BytecodeReader;
import io.safelang.bytecode.BytecodeVM;
import io.safelang.bytecode.BytecodeWriter;
import io.safelang.bytecode.Decompiler;
import io.safelang.bytecode.FunctionDefinition;
import io.safelang.bytecode.StrictChecker;
import io.safelang.compiler.bytecode.BytecodeCompiler;
import io.safelang.runtime.HostPolicy;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.StringWriter;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** A {@code .safeb} file that breaks a rule is refused before its first instruction runs. */
class VerifierTests {

  private static final String CONSTANTS =
      """
      .constants
        @0 int 1
        @1 name "println"
        @2 name "f"
        @3 string "x"
        @4 name "OS"
        @5 name "Color"
        @6 name "Red"
        @7 name "Green"
        @8 int 200000
      .enums
        enum Color { Red, Green(int) }
      """;

  private static BytecodeModule assemble(final String text) {
    return new Assembler().assemble(CONSTANTS + text);
  }

  private static String main(final String... lines) {
    return ".main locals=3\n" + String.join("\n", lines) + "\n.end\n";
  }

  private static String function(final String header, final String... lines) {
    return ".functions\n.function " + header + "\n" + String.join("\n", lines) + "\n.end\n";
  }

  private static void refused(final String message, final String text) {
    final var failure = assertThrows(BytecodeException.class, () -> assemble(text));
    assertTrue(failure.getMessage().contains(message), failure.getMessage());
  }

  private static byte[] bytes(final BytecodeModule module) throws IOException {
    final var output = new ByteArrayOutputStream();
    new BytecodeWriter().write(module, output);
    return output.toByteArray();
  }

  private static BytecodeModule read(final byte[] bytes) throws IOException {
    return new BytecodeReader().read(new ByteArrayInputStream(bytes));
  }

  private static void unreadable(final String message, final byte[] bytes) {
    final var failure = assertThrows(BytecodeException.class, () -> read(bytes));
    assertTrue(failure.getMessage().contains(message), failure.getMessage());
  }

  private static byte[] seal(final byte[] bytes) {
    final var checksum = new CRC32();
    checksum.update(bytes, 36, bytes.length - 36);
    ByteBuffer.wrap(bytes).putInt(32, (int) checksum.getValue());
    return bytes;
  }

  private static String run(final BytecodeModule module) {
    final var output = new StringWriter();
    final var machine = new BytecodeVM(module);
    machine.setOutput(output);
    machine.execute();
    return output.toString().stripTrailing();
  }

  // ========== Reading ==========

  private static byte[] header(final int position, final int value) {
    final var bytes = new byte[36];
    ByteBuffer.wrap(bytes).put(BytecodeModule.MAGIC).putShort((short) BytecodeModule.VERSION);
    ByteBuffer.wrap(bytes).putInt(position, value);
    return bytes;
  }

  @Test
  void testCounts() {
    for (int position = 8; position < 32; position += 4) {
      for (final var value : new int[] {-1, 1, Integer.MIN_VALUE, Integer.MAX_VALUE}) {
        unreadable("Invalid bytecode", header(position, value));
      }
    }
  }

  @Test
  void testChecksumOfEmptyBody() {
    unreadable("checksum mismatch", header(32, 12345));
  }

  @Test
  void testShortFile() throws IOException {
    final var bytes = bytes(assemble(main("halt")));
    for (int length = 0; length < bytes.length; length++) {
      final var part = Arrays.copyOf(bytes, length);
      final var sealed = length > 36 ? seal(part) : part;
      assertThrows(BytecodeException.class, () -> read(sealed));
    }
  }

  @Test
  void testExtraBytes() throws IOException {
    final var bytes = bytes(assemble(main("halt")));
    unreadable("after the main code", seal(Arrays.copyOf(bytes, bytes.length + 1)));
  }

  @Test
  void testLengthOfFunction() throws IOException {
    final var module =
        assemble(function("f params=0 locals=0", "push_void", "return") + main("halt"));
    final var bytes = bytes(module);
    final var code = new String(bytes, StandardCharsets.ISO_8859_1).lastIndexOf("\0\0\0\2\6\103");
    for (final var length : new int[] {-1, 100, Integer.MAX_VALUE}) {
      ByteBuffer.wrap(bytes).putInt(code, length);
      unreadable("Invalid bytecode", seal(bytes));
    }
  }

  private static byte[] constants(final String... texts) throws IOException {
    final var output = new ByteArrayOutputStream();
    final var stream = new DataOutputStream(output);
    stream.write(header(8, texts.length));
    for (final var text : texts) {
      stream.writeByte(3);
      stream.writeUTF(text);
    }
    stream.writeByte(0x44);
    final var bytes = output.toByteArray();
    ByteBuffer.wrap(bytes).putInt(28, 1);
    return seal(bytes);
  }

  @Test
  void testConstantTwice() throws IOException {
    assertDoesNotThrow(() -> read(constants("a", "b")));
    unreadable("constant 1 is there twice", constants("a", "a"));
  }

  // ========== Tables ==========

  @Test
  void testNamesTwice() {
    final var one = "\n.function f params=0 locals=0\npush_void\nreturn\n.end\n";
    refused("function 'f' is there twice", ".functions" + one + one + main("halt"));
    refused("global 'x' is there twice", ".globals\n  var x\n  const x\n" + main("halt"));
    refused("field 'a' is there twice", ".types\n  type T { a: int, a: int }\n" + main("halt"));
    refused("variant 'A' is there twice", ".enums\n  enum E { A, A }\n" + main("halt"));
  }

  @Test
  void testSlots() {
    final var body = new String[] {"push_void", "return"};
    refused("4097 local slots", function("f params=0 locals=4097", body) + main("halt"));
    refused("local slots", function("f params=2 locals=1", body) + main("halt"));
    refused("256 parameters", function("f params=256 locals=300", body) + main("halt"));
    refused("local slots", ".main locals=5000\nhalt\n.end\n");
    // The VM stores the result for the contract after the parameters.
    refused(
        "local slots",
        function("f params=1 locals=1", "push_void", "return", ".ensures", "push_true")
            + main("halt"));
  }

  // ========== V1 and V2 ==========

  @Test
  void testOperands() {
    refused("constant 99 does not exist", main("const_int @99", "pop", "halt"));
    refused("constant 3 is not an integer", main("const_int @3", "pop", "halt"));
    refused("constant 3 is not an integer", main("const_uint @3", "pop", "halt"));
    refused("constant 0 is not a float", main("const_float @0", "pop", "halt"));
    refused("constant 0 is not a text", main("const_str @0", "pop", "halt"));
    refused("constant 0 is not a text", main("load_global @0", "pop", "halt"));
    refused("local slot 3 does not exist", main("load_local 3", "pop", "halt"));
    refused("local slot 3 does not exist", main("push_void", "store_local 3", "halt"));
    refused("local slot 3 does not exist", main("push_void", "iter_init 3", "halt"));
    refused("function 9 does not exist", main("closure 9 0", "pop", "halt"));
    refused("type 0 does not exist", main("new_object 0 0", "pop", "halt"));
    refused("enum 1 does not exist", main("new_enum 1 0 0", "pop", "halt"));
    refused("variant 2 does not exist", main("new_enum 0 2 0", "pop", "halt"));
    refused("global 'x' is not declared", main("load_global @3", "pop", "halt"));
    refused("global 'x' is not declared", main("push_void", "store_global @3", "halt"));
    refused("global 'OS' is not declared", main("push_void", "store_global @4", "halt"));
    assertDoesNotThrow(() -> assemble(main("load_global @6", "pop", "halt")));
  }

  @Test
  void testMessageNamesPosition() {
    refused("Invalid bytecode in the main code at 1: ", main("push_void", "load_local 7", "halt"));
    refused(
        "Invalid bytecode in 'f' at 1: ",
        function("f params=0 locals=0", "push_void", "load_local 7", "return") + main("halt"));
  }

  @Test
  void testJumps() {
    refused("a jump into an instruction", main("jump 1", "const_int @0", "pop", "halt"));
    refused("a jump out of the code", main("jump 50", "halt"));
    refused("a jump out of the code", main("jump -50", "halt"));
  }

  private static byte[] raw(final int... code) throws IOException {
    final var module = new BytecodeModule();
    final var bytes = new byte[code.length];
    for (int i = 0; i < code.length; i++) bytes[i] = (byte) code[i];
    module.setLocals(1);
    module.setMain(bytes);
    return bytes(module);
  }

  @Test
  void testInstructions() throws IOException {
    unreadable("unknown opcode 0x0", raw(0x44, 0));
    unreadable("the instruction is cut off", raw(0x44, 0x01, 0));
    unreadable("ends without", raw());
  }

  // ========== V3 ==========

  @Test
  void testLoops() {
    refused("a jump back that is not a loop", main("L0:", "jump L0", "halt"));
    refused(
        "a jump back that is not a loop", main("L0:", "nop", "push_true", "jump_true L0", "halt"));
    refused(
        "a jump back that is not a loop",
        main(
            "push_void",
            "iter_init 0",
            "L0:",
            "iter_next 1 L1",
            "push_true",
            "jump_true L0",
            "L1:",
            "halt"));
  }

  /** After its last round such a loop would go back to its start without end. */
  @Test
  void testLoopThatEndsInside() {
    refused(
        "the end of a loop is inside the loop",
        main("const_int @0", "iter_init 0", "L0:", "iter_next 1 L1", "L1:", "jump L0", "halt"));
  }

  @Test
  void testPathWithoutSteps() {
    refused("a path needs at least 1 step", main("push_void", "dup", "set_path 0", "pop", "halt"));
  }

  @Test
  void testCodeThatIsNotReached() {
    refused("constant 99 does not exist", main("halt", "const_int @99"));
  }

  @Test
  void testControlCharacters() {
    final var text = "\r\0\u0085\u2028\\u0041\\n\"; end\\";
    final var module = assemble(main("halt"));
    module.pool().addString(text);
    final var again = new Assembler().assemble(new Decompiler().decompile(module));
    assertEquals(text, again.pool().getString(9));
  }

  @Test
  void testLoopThatStartsAgain() {
    refused(
        "a loop starts again inside itself",
        main(
            "const_int @0",
            "iter_init 0",
            "L0:",
            "iter_next 1 L1",
            "const_int @0",
            "iter_init 0",
            "jump L0",
            "L1:",
            "halt"));
  }

  @Test
  void testOuterLoopThatStartsAgain() {
    final var before =
        List.of(
            "const_int @0", "iter_init 0", "L0:", "iter_next 1 L9", "const_int @0", "iter_init 2");
    final var again = List.of("const_int @0", "iter_init 0");
    final var inner = List.of("L1:", "iter_next 3 L2");
    final var after = List.of("jump L0", "L9:", "halt");
    // Inside an inner loop, and after it.
    for (final var middle :
        List.of(
            List.of(inner, again, List.of("jump L1", "L2:")),
            List.of(inner, List.of("jump L1", "L2:"), again))) {
      final var lines = new ArrayList<>(before);
      middle.forEach(lines::addAll);
      lines.addAll(after);
      refused(
          "a loop starts again inside itself",
          ".main locals=4\n" + String.join("\n", lines) + "\n.end\n");
    }
  }

  /** Loops that are not inside each other can use the same slot, and many take little time. */
  @Test
  void testManyLoops() {
    final var code = new StringBuilder(".main locals=2\n");
    for (int i = 0; i < 128_000; i++) {
      final var start = "L" + 2 * i;
      final var end = "L" + (2 * i + 1);
      code.append("const_int @0\niter_init 0\n").append(start).append(":\niter_next 1 ");
      code.append(end).append("\njump ").append(start).append("\n").append(end).append(":\n");
    }
    assertTimeoutPreemptively(
        Duration.ofSeconds(10), () -> assemble(code.append("halt\n.end\n").toString()));
  }

  /** Two loops that overlap could start each other again without end. */
  @Test
  void testLoopsThatOverlap() {
    refused(
        "loops overlap",
        main(
            "const_int @0",
            "iter_init 0",
            "L0:",
            "iter_next 1 L9",
            "const_int @0",
            "iter_init 1",
            "L1:",
            "iter_next 2 L2",
            "jump L3",
            "L2:",
            "jump L0",
            "L3:",
            "const_int @0",
            "iter_init 0",
            "jump L1",
            "L9:",
            "halt"));
  }

  // ========== V4 ==========

  @Test
  void testStack() {
    refused("needs 1 value but the stack has 0", main("pop", "halt"));
    refused("needs 2 values but the stack has 1", main("push_true", "add", "halt"));
    refused(
        "a different number of values",
        main(
            "const_int @0",
            "iter_init 0",
            "L0:",
            "iter_next 1 L1",
            "push_true",
            "jump L0",
            "L1:",
            "halt"));
    refused(
        "a different number of values",
        main("push_true", "jump_true L0", "push_true", "L0:", "halt"));
    refused("must end with an empty stack", main("push_true", "halt"));
  }

  @Test
  void testEnds() {
    refused("ends without 'halt'", main("nop"));
    refused("'return' is not allowed", main("push_void", "return"));
    refused("ends without 'return'", function("f params=0 locals=0", "nop") + main("halt"));
    refused("'halt' is not allowed", function("f params=0 locals=0", "halt") + main("halt"));
    refused(
        "'return' needs exactly 1 value",
        function("f params=0 locals=0", "push_void", "push_void", "return") + main("halt"));
    refused(
        "needs 1 value but the stack has 0",
        function("f params=0 locals=0", "return")
            + main("push_void", "call 2 0", "pop", "pop", "halt"));
  }

  @Test
  void testContracts() {
    final var start = new String[] {"push_void", "return", ".requires"};
    for (final var block : List.of("push_true\nreturn", "halt", "push_true\npush_true", "nop")) {
      final var lines =
          Stream.concat(Arrays.stream(start), Stream.of(block)).toArray(String[]::new);
      assertThrows(
          BytecodeException.class,
          () -> assemble(function("f params=0 locals=0", lines) + main("halt")),
          block);
    }
  }

  // ========== V5 ==========

  @Test
  void testCalls() {
    final var two = function("f params=2 locals=2", "push_void", "return");
    refused("'f' takes 2 arguments but gets 1", two + main("push_void", "call 2 1", "pop", "halt"));
    refused(
        "'println' does not take 3 arguments",
        main("push_void", "dup", "dup", "call 1 3", "pop", "halt"));
    refused("function 'x' does not exist", main("call 3 0", "pop", "halt"));
    refused("variant 'Green' has 1 field but gets 0", main("new_enum 0 1 0", "pop", "halt"));
    refused(
        "a closure of 'f' has no slots for 1 captured value",
        two + main("push_void", "closure 0 1", "pop", "halt"));
  }

  @Test
  void testCallValue() {
    final var module =
        assemble(
            function("f params=1 locals=1", "push_void", "return")
                + main("closure 0 0", "call_value 0", "pop", "halt"));
    final var failure = assertThrows(BytecodeException.class, () -> run(module));
    assertEquals("Function 'f' takes 1 argument but gets 0", failure.getMessage());
  }

  // ========== V6 ==========

  @Test
  void testDeclaredHostValue() {
    final var module =
        assemble(
            ".globals\n  var OS\n"
                + main(
                    "jump L1",
                    "const_int @0",
                    "store_global @4",
                    "L1:",
                    "load_global @4",
                    "call 1 1",
                    "pop",
                    "halt"));
    assertDoesNotThrow(() -> StrictChecker.check(module));
    final var machine = new BytecodeVM(module, List.of(), HostPolicy.trusted());
    final var failure = assertThrows(BytecodeException.class, machine::execute);
    assertEquals("Undefined global variable: OS", failure.getMessage());
  }

  // ========== Running ==========

  @Test
  void testStackLimit() {
    final var pushes = new String[5000];
    Arrays.fill(pushes, "push_void");
    final var pops = new String[5000];
    Arrays.fill(pops, "pop");
    final var body =
        String.join("\n", pushes)
            + "\ncall 2 0\npop\n"
            + String.join("\n", pops)
            + "\npush_void\nreturn";
    final var module =
        assemble(function("f params=0 locals=0", body) + main("call 2 0", "pop", "halt"));
    final var failure = assertThrows(BytecodeException.class, () -> run(module));
    assertEquals("The stack exceeds 1000000 values", failure.getMessage());
  }

  @Test
  void testDeepValue() {
    final var module =
        assemble(
            main(
                "new_list 0",
                "store_local 2",
                "const_int @8",
                "iter_init 0",
                "L0:",
                "iter_next 1 L1",
                "load_local 2",
                "new_list 1",
                "store_local 2",
                "jump L0",
                "L1:",
                "load_local 2",
                "call 1 1",
                "pop",
                "halt"));
    final var failure = assertThrows(SAFEException.class, () -> run(module));
    assertTrue(failure.getMessage().contains("nested too deeply"), failure.getMessage());
  }

  // ========== The compiler ==========

  /** Examples of rejected programs. */
  private static final Set<String> REJECTED =
      Set.of(
          "closure_untyped.safe",
          "closure_after_return.safe",
          "alias_large.safe",
          "alias_private.safe",
          "union_member.safe",
          "tuple_write.safe",
          "compare_text.safe",
          "compare_list.safe",
          "unknown_member.safe");

  private static Stream<Path> programs() throws IOException {
    final var result = Stream.<Path>builder();
    for (final var name :
        List.of("examples", "tests", "benchmarks", "src/test/resources/conformance")) {
      try (var files = Files.list(Path.of(name))) {
        files
            .filter(file -> file.toString().endsWith(".safe"))
            .filter(file -> !REJECTED.contains(file.getFileName().toString()))
            .sorted()
            .forEach(result::add);
      }
    }
    return result.build();
  }

  private static BytecodeModule compile(final String source, final String name) {
    final var options =
        SafeFrontend.Options.defaults()
            .withSource(Path.of(name).toAbsolutePath())
            .withModulePath(TestHelper.MODULES);
    final var parsed = SafeFrontend.bootstrap(source, options);
    final var compiler = new BytecodeCompiler();
    compiler.setRegistry(parsed.registry());
    return compiler.compile(parsed.program());
  }

  @ParameterizedTest
  @MethodSource("programs")
  void testCompiledProgramAccepted(final Path path) throws IOException {
    final var bytes = bytes(compile(Files.readString(path), path.toString()));
    final var module = read(bytes);
    final var again = new Assembler().assemble(new Decompiler().decompile(module));
    assertEquals(module.functions(), again.functions());
    assertTrue(Arrays.equals(module.main(), again.main()));
  }

  @Test
  void testVariablesOfTopLevelLoops() throws IOException {
    final var source =
        """
        program test;
        import io;
        for i in 1..2 { const int k = i; io:println(k); }
        for i in 1..2 { int k = i; k = k + 1; io:println(k); }
        int n = 0;
        while (n < 2) bound (5) { const (a, b) = (n, 1); n = a + b; io:println(n); }
        """;
    final var module = read(bytes(compile(source, "test.safe")));
    assertEquals("1\n2\n2\n3\n1\n2", run(module));
    assertEquals("1\n2\n2\n3\n1\n2", TestHelper.run(source).stripTrailing());
  }

  /** The names of types and enums may repeat, because instructions refer to them by number. */
  @Test
  void testModulesWithEqualNames() throws IOException {
    final var source =
        "program test;\nimport io;\nimport json;\nimport xml;\nio:println(json:parse(\"[1]\"));\n";
    assertEquals(
        TestHelper.run(source).stripTrailing(), run(read(bytes(compile(source, "test.safe")))));
  }

  /** Types that got another name because two modules declare them. */
  @Test
  void testTextWithEqualNames() {
    final var source =
        "program test;\nimport io;\nimport json;\nimport xml;\n"
            + "io:println(json:parse(\"[1]\"));\nio:println(xml:parse(\"<a>b</a>\"));\n";
    final var text = new Decompiler().decompile(compile(source, "test.safe"));
    assertEquals(TestHelper.run(source).stripTrailing(), run(new Assembler().assemble(text)));
  }

  @Test
  void testTextWithoutEncoding() {
    final var module = assemble(main("halt"));
    module.pool().addString("\uD800");
    final var failure = assertThrows(BytecodeException.class, () -> bytes(module));
    assertEquals("A text cannot be written as UTF-8: half of a character", failure.getMessage());
  }

  @Test
  void testRejectedFunctionIsNotRun() throws IOException {
    final var module = assemble(main("push_true", "call 1 1", "pop", "halt"));
    module.add(new FunctionDefinition("f", 2, 0, 0, new byte[] {0x43}, null, null, null));
    unreadable("Invalid bytecode in 'f' at 0", bytes(module));
  }
}
