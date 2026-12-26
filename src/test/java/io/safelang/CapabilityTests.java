package io.safelang;

import static org.junit.jupiter.api.Assertions.*;

import io.safelang.bytecode.BytecodeVM;
import io.safelang.compiler.bytecode.BytecodeCompiler;
import io.safelang.interpreter.Interpreter;
import io.safelang.runtime.Capabilities;
import io.safelang.runtime.Capability;
import io.safelang.runtime.HostPolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Host capability enforcement: dangerous builtins are denied unless the embedder grants the
 * matching capability, enforced at runtime on the interpreter and — crucially — the bytecode VM
 * (which bypasses source-level strict analysis).
 */
class CapabilityTests {

  private String writes() {
    return """
      program test;
      import io;
      import file;
      file:write("%s", "x");
      io:println("done");
      """
        .formatted(directory.resolve("written.txt"));
  }

  private static final String PURE =
      """
      program test;
      import io;
      io:println("hello");
      """;

  private static void interpret(final String source, final Capabilities capabilities) {
    final var parsed = SafeFrontend.bootstrap(source, SafeFrontend.Options.defaults());
    final var interpreter = new Interpreter(List.of(), capabilities);
    interpreter.setRegistry(parsed.registry());
    interpreter.interpret(parsed.program());
  }

  private static void runOnVm(final String source, final Capabilities capabilities) {
    final var parsed = SafeFrontend.bootstrap(source, SafeFrontend.Options.defaults());
    final var compiler = new BytecodeCompiler();
    compiler.setRegistry(parsed.registry());
    final var module = compiler.compile(parsed.program());
    new BytecodeVM(module, List.of(), capabilities).execute();
  }

  @Test
  void testInterpreterDeniesFileWithoutCapability() {
    final var error =
        assertThrows(RuntimeException.class, () -> interpret(writes(), Capabilities.none()));
    assertTrue(error.getMessage().contains("capability denied"));
    assertTrue(error.getMessage().contains("FILESYSTEM"));
  }

  @Test
  void testInterpreterAllowsFileWhenGranted() {
    assertDoesNotThrow(() -> interpret(writes(), Capabilities.of(Capability.FILESYSTEM)));
  }

  @Test
  void testWrongCapabilityStillDenies() {
    // Granting NETWORK does not grant FILESYSTEM.
    assertThrows(
        RuntimeException.class, () -> interpret(writes(), Capabilities.of(Capability.NETWORK)));
  }

  @Test
  void testPureProgramUnaffectedByDenyAll() {
    assertDoesNotThrow(() -> interpret(PURE, Capabilities.none()));
  }

  private static final String READS_OS =
      """
      program test;
      import io;
      io:println(OS);
      """;

  private static final String HTTP_BAD_URL =
      """
      program test;
      import io;
      import http;
      HttpResult r = http:get("ht!tp://no where/x");
      io:println("survived");
      """;

  @Test
  void testInterpreterDeniesHostGlobalWithoutEnvironment() {
    // OS/ARCH/OS_VERSION/PLATFORM require ENVIRONMENT; ungranted, they are not defined at all.
    final var error =
        assertThrows(RuntimeException.class, () -> interpret(READS_OS, Capabilities.none()));
    assertTrue(error.getMessage().contains("OS"));
  }

  @Test
  void testInterpreterAllowsHostGlobalWithEnvironment() {
    assertDoesNotThrow(() -> interpret(READS_OS, Capabilities.of(Capability.ENVIRONMENT)));
  }

  @Test
  void testVmDeniesHostGlobalWithoutEnvironment() {
    assertThrows(RuntimeException.class, () -> runOnVm(READS_OS, Capabilities.none()));
  }

  @Test
  void testVariableDoesNotReplaceDeniedHostGlobal() {
    final var program =
        "program test;\nimport io;\nstring f() { return OS; }\nstring OS = \"own\";\n";
    assertDoesNotThrow(() -> interpret(program + "io:println(OS);", Capabilities.none()));
    assertDoesNotThrow(() -> runOnVm(program + "io:println(OS);", Capabilities.none()));
    final var call = program + "io:println(f());";
    for (final var error :
        List.of(
            assertThrows(RuntimeException.class, () -> interpret(call, Capabilities.none())),
            assertThrows(RuntimeException.class, () -> runOnVm(call, Capabilities.none())))) {
      assertTrue(error.getMessage().endsWith("variable: OS"), error.getMessage());
    }
  }

  @Test
  void testMalformedUrlYieldsErrNotCrash() {
    // A malformed URL must return HttpResult.Err (the program keeps running), not throw.
    assertDoesNotThrow(() -> interpret(HTTP_BAD_URL, Capabilities.of(Capability.NETWORK)));
  }

  @Test
  void testBytecodeVmEnforcesAtRuntime() {
    // The .safeb path runs no source analysis, so the VM's runtime gate is the only protection.
    final var error =
        assertThrows(RuntimeException.class, () -> runOnVm(writes(), Capabilities.none()));
    assertTrue(error.getMessage().contains("capability denied"));
  }

  @Test
  void testBytecodeVmAllowsWhenGranted() {
    assertDoesNotThrow(() -> runOnVm(writes(), Capabilities.of(Capability.FILESYSTEM)));
  }

  @Test
  void testScriptEngineDeniesByDefault() {
    final var engine = new javax.script.ScriptEngineManager().getEngineByName("safe");
    assertThrows(javax.script.ScriptException.class, () -> engine.eval(writes()));
  }

  @Test
  void testScriptEngineGrantsViaBinding() throws Exception {
    final var engine = new javax.script.ScriptEngineManager().getEngineByName("safe");
    engine.put("safe.capabilities", "filesystem");
    assertDoesNotThrow(() -> engine.eval(writes()));
  }

  @Test
  void testScriptEnginePureWorksWithoutGrant() {
    final var engine = new javax.script.ScriptEngineManager().getEngineByName("safe");
    assertDoesNotThrow(() -> engine.eval(PURE));
  }

  private static final String CALLS_HTTP =
      """
      program test;
      import io;
      import http { get, HttpResult };
      HttpResult r = http:get("http://example.com");
      io:println("done");
      """;

  @Test
  void testJvmAotGateRefusesUngrantedBuiltin() throws Exception {
    // A self-executing jar built with NETWORK denied must not emit the network builtin.
    final var file = directory.resolve("cap.safe");
    final var error =
        assertThrows(
            Exception.class,
            () ->
                io.safelang.SafeRuntime.jvm(
                    CALLS_HTTP,
                    file.toString(),
                    false,
                    List.of(),
                    Capabilities.all().without(Capability.NETWORK)));
    assertTrue(error.getMessage().contains("NETWORK"));
  }

  @Test
  void testJvmAotEmitsWhenGranted() throws Exception {
    final var file = directory.resolve("cap.safe");
    assertDoesNotThrow(
        () ->
            io.safelang.SafeRuntime.jvm(
                CALLS_HTTP, file.toString(), false, List.of(), Capabilities.all()));
  }

  private String writesOnWasm() {
    return """
      program test;
      import io;
      import file;
      WriteResult w = file:write("%s", "x");
      io:println("done");
      """
        .formatted(directory.resolve("written.txt"));
  }

  @Test
  void testWasmAotGateRefusesUngrantedFilesystem() throws Exception {
    final var file = directory.resolve("cap.safe");
    final var error =
        assertThrows(
            Exception.class,
            () ->
                io.safelang.SafeRuntime.wasm(
                    writesOnWasm(),
                    file.toString(),
                    false,
                    List.of(),
                    Capabilities.all().without(Capability.FILESYSTEM)));
    assertTrue(error.getMessage().contains("FILESYSTEM"));
  }

  @Test
  void testWasmAotEmitsWhenFilesystemGranted() throws Exception {
    final var file = directory.resolve("cap.safe");
    assertDoesNotThrow(
        () ->
            io.safelang.SafeRuntime.wasm(
                writesOnWasm(), file.toString(), false, List.of(), Capabilities.all()));
  }

  @Test
  void testSafeRuntimeDeniesByDefault() {
    // The programmatic API fails safe: a no-policy run of a host-using program is denied.
    final var error =
        assertThrows(
            RuntimeException.class,
            () -> io.safelang.SafeRuntime.run(writes(), "deny.safe", List.of(), false));
    assertTrue(error.getMessage().contains("capability denied"));
  }

  @Test
  void testSafeRuntimeRunsWhenPolicyGranted() {
    assertDoesNotThrow(
        () ->
            io.safelang.SafeRuntime.run(
                writes(),
                "grant.safe",
                List.of(),
                false,
                List.of(),
                io.safelang.runtime.HostPolicy.trusted()));
  }

  @Test
  void testParseAndAliases() {
    final var caps = Capabilities.parse("fs, net");
    assertTrue(caps.granted(Capability.FILESYSTEM));
    assertTrue(caps.granted(Capability.NETWORK));
    assertFalse(caps.granted(Capability.PROCESS));
    assertTrue(Capabilities.parse("all").granted(Capability.PROCESS));
    assertFalse(Capabilities.parse("").granted(Capability.FILESYSTEM));
    assertFalse(Capabilities.all().without(Capability.PROCESS).granted(Capability.PROCESS));
  }

  @Test
  void testBinarySizeStaysInsideRoot() throws Exception {
    final var directory = Files.createTempDirectory("safe-size");
    final var root = Files.createDirectory(directory.resolve("root"));
    final var secret = Files.writeString(directory.resolve("secret.txt"), "0123456789");
    final var inside = Files.writeString(root.resolve("inside.txt"), "abc");
    try {
      final var policy = HostPolicy.trusted().toBuilder().fsRoot(root).build();
      final var source = "program test;\nimport binary;\nassert binary:size(\"%s\") == %d;\n";
      assertDoesNotThrow(() -> run(source.formatted("inside.txt", 3), policy));
      final var error =
          assertThrows(RuntimeException.class, () -> run(source.formatted(secret, 10), policy));
      assertTrue(error.getMessage().contains("sandbox root"), error.getMessage());
    } finally {
      Files.delete(inside);
      Files.delete(root);
      Files.delete(secret);
      Files.delete(directory);
    }
  }

  private static void run(final String source, final HostPolicy policy) {
    SafeRuntime.run(source, "test.safe", List.of(), false, List.of(), policy);
  }

  @Test
  void testModuleGlobalsRespectCapabilities() throws Exception {
    final var directory = Files.createTempDirectory("safe-module");
    final var module =
        Files.writeString(
            directory.resolve("probe.safe"),
            "module probe;\npublic string platform() { return OS; }\n");
    try {
      final var source = "program test;\nimport probe;\nstring s = probe:platform();\n";
      final var path = List.of(directory);
      assertThrows(
          RuntimeException.class,
          () -> SafeRuntime.run(source, "t", List.of(), false, path, HostPolicy.sandbox()));
      assertDoesNotThrow(
          () -> SafeRuntime.run(source, "t", List.of(), false, path, HostPolicy.trusted()));
    } finally {
      Files.delete(module);
      Files.delete(directory);
    }
  }

  private static final String READS_ENVIRONMENT =
      "program test;\nimport env;\nboolean b = env:has(\"PATH\");\n";

  @Test
  void testWarningListenerDoesNotChangePolicy() throws Exception {
    final var error =
        assertThrows(
            RuntimeException.class,
            () -> SafeRuntime.run(READS_ENVIRONMENT, "t", List.of(), false, warning -> {}));
    assertTrue(error.getMessage().contains("capability denied"), error.getMessage());

    final var directory = Files.createTempDirectory("safe-listener");
    final var file = directory.resolve("test.safe").toString();
    try {
      assertThrows(
          SAFEException.class,
          () -> SafeRuntime.compile(READS_ENVIRONMENT, file, false, warning -> {}));
      assertThrows(
          SAFEException.class,
          () -> SafeRuntime.wasm(READS_ENVIRONMENT, file, false, warning -> {}));
    } finally {
      try (var paths = Files.list(directory)) {
        for (final var path : paths.toList()) Files.delete(path);
      }
      Files.delete(directory);
    }
  }

  @Test
  void testDirectConstructionDeniesByDefault() {
    final var parsed = SafeFrontend.bootstrap(READS_ENVIRONMENT, SafeFrontend.Options.defaults());
    final var interpreter = new Interpreter();
    interpreter.setRegistry(parsed.registry());
    assertThrows(RuntimeException.class, () -> interpreter.interpret(parsed.program()));

    final var compiler = new BytecodeCompiler();
    compiler.setRegistry(parsed.registry());
    final var module = compiler.compile(parsed.program());
    assertThrows(RuntimeException.class, () -> new BytecodeVM(module).execute());
  }

  @TempDir Path directory;

  /** Builds {@code body} for {@code target} without any permission. */
  private void build(final String target, final String body) {
    final var source = "program test;\nimport io;\n" + body;
    final var file = directory.resolve("program.safe").toString();
    switch (target) {
      case "c" -> SafeRuntime.compile(source, file, false, List.of(), Capabilities.none());
      case "jvm" -> SafeRuntime.jvm(source, file, false, List.of(), Capabilities.none());
      default -> SafeRuntime.wasm(source, file, false, List.of(), Capabilities.none());
    }
  }

  private void built(final String body) {
    for (final var target : List.of("c", "jvm", "wasm")) {
      assertDoesNotThrow(() -> build(target, body), target);
    }
  }

  private void refused(final Capability capability, final String body) {
    for (final var target : List.of("c", "jvm", "wasm")) {
      final var error = assertThrows(SAFEException.class, () -> build(target, body), target);
      assertTrue(error.getMessage().contains(capability.name()), error.getMessage());
    }
  }

  @Test
  void testConstructorNamedLikeBuiltinNeedsNoPermission() {
    final var start = "enum E { input(string) }\n";
    built(start + "E make() { return input(\"a\"); }\nio:println(make());");
    refused(
        Capability.STDIN,
        start + "E make() { return input(io:input(\"\")); }\nio:println(make());");
  }

  @Test
  void testTopLevelNameHidesHostValue() {
    built("string OS = \"fake\";\nio:println(OS);");
    built("const (OS, ARCH) = (\"a\", \"b\");\nio:println(OS + ARCH);");
    refused(Capability.ENVIRONMENT, "io:println(OS);\nstring OS = \"fake\";");
    refused(
        Capability.ENVIRONMENT,
        "string f() { return OS; }\nstring OS = \"fake\";\nio:println(f());");
    refused(Capability.ENVIRONMENT, "for OS in [\"a\"] { io:println(OS); }\nio:println(OS);");
  }

  /** The server with TLS reads the files of the certificate and the key. */
  @Test
  void testSecureServerNeedsFiles() {
    final var source =
        """
        program test;
        import http;
        Response answer(Request request) { return http:response(200, "ok"); }
        http:serve_until%s(0, answer, fn(int n) -> true%s);
        """;
    final var secure = source.formatted("_tls", ", \"c.pem\", \"k.pem\"");
    final var file = directory.resolve("program.safe").toString();
    final var network = Capabilities.of(Capability.NETWORK);
    final var both = Capabilities.of(Capability.NETWORK, Capability.FILESYSTEM);
    final var plain = source.formatted("", "");
    assertDoesNotThrow(() -> SafeRuntime.compile(plain, file, false, List.of(), network));
    assertDoesNotThrow(() -> SafeRuntime.jvm(plain, file, false, List.of(), network));
    assertDoesNotThrow(() -> interpret(plain, network));
    assertDoesNotThrow(() -> SafeRuntime.compile(secure, file, false, List.of(), both));
    assertDoesNotThrow(() -> SafeRuntime.jvm(secure, file, false, List.of(), both));
    final var errors =
        List.of(
            assertThrows(
                SAFEException.class,
                () -> SafeRuntime.compile(secure, file, false, List.of(), network)),
            assertThrows(
                SAFEException.class,
                () -> SafeRuntime.jvm(secure, file, false, List.of(), network)),
            assertThrows(RuntimeException.class, () -> interpret(secure, network)),
            assertThrows(RuntimeException.class, () -> runOnVm(secure, network)));
    for (final var error : errors) {
      assertTrue(error.getMessage().contains("FILESYSTEM"), error.getMessage());
    }
  }
}
