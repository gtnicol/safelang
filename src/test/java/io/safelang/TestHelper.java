package io.safelang;

import io.safelang.ast.ProgramNode;
import io.safelang.bytecode.BytecodeVM;
import io.safelang.compiler.bytecode.BytecodeCompiler;
import io.safelang.interpreter.Interpreter;
import io.safelang.runtime.Capabilities;
import io.safelang.runtime.HostPolicy;
import java.io.StringWriter;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

public final class TestHelper {

  /** Modules that only tests import. */
  static final List<Path> MODULES = List.of(Path.of("src/test/resources/modules"));

  private TestHelper() {}

  static List<String> stdlibModules() {
    return SafeFrontend.stdlibModules();
  }

  private static Loaded load(final String source) {
    final var options =
        SafeFrontend.Options.defaults()
            .withSource(Path.of("stdlib/io.safe"))
            .withPreloads(SafeFrontend.stdlibModules(), true)
            .withModulePath(MODULES);
    final var result = SafeFrontend.bootstrap(source, options);
    return new Loaded(result.program(), result.registry());
  }

  /** What the last program of this thread has printed, even if it stopped with an error. */
  private static final ThreadLocal<StringWriter> PRINTED = new ThreadLocal<>();

  static String printed() {
    return PRINTED.get().toString();
  }

  private static StringWriter capture() {
    PRINTED.set(new StringWriter());
    return PRINTED.get();
  }

  public static String run(final String source) {
    final var capture = capture();
    final var loaded = load(source);
    final var interpreter = new Interpreter(List.of(), HostPolicy.trusted());
    interpreter.setRegistry(loaded.registry());
    interpreter.setOutput(capture);
    interpreter.interpret(loaded.program());
    return capture.toString().stripTrailing();
  }

  public static String bytecode(final String source) {
    final var capture = capture();
    final var loaded = load(source);
    final var compiler = new BytecodeCompiler();
    compiler.setRegistry(loaded.registry());
    final var compiled = compiler.compile(loaded.program());
    final var vm = new BytecodeVM(compiled, List.of(), HostPolicy.trusted());
    vm.setOutput(capture);
    vm.execute();
    return capture.toString().stripTrailing();
  }

  public static String jvm(final String source) {
    final var loaded = load(source);
    final var bytes =
        io.safelang.compiler.jvm.JvmBackend.classBytes(
            loaded.program(),
            loaded.registry(),
            "io/safelang/generated/Program",
            Capabilities.all());
    final var capture = capture();
    io.safelang.compiler.jvm.JvmRuntime.setOutput(capture);
    try {
      final var generated = new BytesLoader().define("io.safelang.generated.Program", bytes);
      generated.getMethod("main", String[].class).invoke(null, (Object) new String[0]);
    } catch (final ReflectiveOperationException exception) {
      final var cause = exception.getCause() != null ? exception.getCause() : exception;
      if (cause instanceof RuntimeException runtime) {
        throw runtime;
      }
      throw new RuntimeException(cause);
    } finally {
      io.safelang.compiler.jvm.JvmRuntime.clearOutput();
    }
    return capture.toString().stripTrailing();
  }

  private static final class BytesLoader extends ClassLoader {
    Class<?> define(final String name, final byte[] bytes) {
      return defineClass(name, bytes, 0, bytes.length);
    }
  }

  public static String wasm(final String source) throws Exception {
    final var loaded = load(source);
    final var pipeline = new io.safelang.compiler.wasm.WasmPipeline(loaded.registry());
    return io.safelang.compiler.wasm.WasmPipeline.run(
        pipeline.compile(loaded.program()),
        io.safelang.compiler.wasm.WasmPipeline.RunOptions.permissive());
  }

  /**
   * Run with custom args/stdin/environment. Test-only escape hatch — production code should use
   * either {@link io.safelang.compiler.wasm.WasmPipeline.RunOptions#hermetic()} or {@link
   * io.safelang.compiler.wasm.WasmPipeline.RunOptions#permissive()}; this overload exists for the
   * few WasmPipelineTests cases that pin specific environments or argv.
   */
  public static String wasm(
      final String source,
      final List<String> args,
      final String stdin,
      final Map<String, String> environment)
      throws Exception {
    final var loaded = load(source);
    final var pipeline = new io.safelang.compiler.wasm.WasmPipeline(loaded.registry());
    return io.safelang.compiler.wasm.WasmPipeline.run(
        pipeline.compile(loaded.program()),
        new io.safelang.compiler.wasm.WasmPipeline.RunOptions(
            args, stdin, environment, List.of("/tmp", ".")));
  }

  public static void analyze(final String source) {
    final var options =
        SafeFrontend.Options.defaults()
            .withSource(Path.of("stdlib/io.safe"))
            .withPreloads(SafeFrontend.stdlibModules(), true)
            .withStrict(true);
    SafeFrontend.bootstrap(source, options);
  }

  /**
   * Run a strict-mode analysis with caller-supplied module sources. The variadic args are
   * alternating ({@code moduleName}, {@code moduleSource}) pairs registered before the main program
   * is analyzed. Used by StrictModeTests to reproduce cross-module strict propagation cases without
   * depending on the on-disk stdlib.
   */
  public static void runStrict(final String main, final String... moduleArgs) {
    final var registry = new ModuleRegistry();
    // Always preload the on-disk stdlib so io/std are available.
    final var loader = new io.safelang.ModuleLoader(Path.of("stdlib/io.safe"));
    for (final var name : SafeFrontend.stdlibModules()) {
      try {
        registry.register(name, loader.load(name));
      } catch (final RuntimeException ignored) {
      }
    }
    // Register caller-provided modules.
    for (var i = 0; i + 1 < moduleArgs.length; i += 2) {
      registry.register(moduleArgs[i], io.safelang.parser.SAFEParser.parse(moduleArgs[i + 1]));
    }
    // Analyze each registered module non-strict (the call site is what
    // enforces strict mode for cross-module calls).
    for (final var entry : registry.modules()) {
      final var module = registry.program(entry);
      if (module == null) continue;
      try {
        new io.safelang.analyzer.SemanticAnalyzer(registry).analyze(module, false);
      } catch (final io.safelang.analyzer.SemanticException ignored) {
      }
    }
    // Mirror SafeFrontend.bootstrap: when running strict, check every
    // loaded module's top-level statements/const initializers for
    // nondeterministic builtin calls. Module init runs at import time and
    // is invisible to the cross-module call walker, so the check has to
    // be explicit.
    for (final var entry : registry.modules()) {
      final var module = registry.program(entry);
      if (module == null) continue;
      try {
        io.safelang.analyzer.SemanticAnalyzer.checkTopLevelPurity(module, entry, registry);
      } catch (final io.safelang.analyzer.SemanticException exception) {
        throw new io.safelang.analyzer.SemanticException(
            "In module '" + entry + "': " + exception.getMessage(),
            exception.line(),
            exception.column());
      }
    }
    // Analyze the main program in strict mode.
    final var program = io.safelang.parser.SAFEParser.parse(main);
    new io.safelang.analyzer.SemanticAnalyzer(registry).analyze(program, true);
  }

  private record Loaded(ProgramNode program, ModuleRegistry registry) {}
}
