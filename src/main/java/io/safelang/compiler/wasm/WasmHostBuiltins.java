package io.safelang.compiler.wasm;

import static io.safelang.compiler.wasm.WasmOpcode.TYPE_I32;
import static io.safelang.compiler.wasm.WasmOpcode.TYPE_I64;

import io.safelang.compiler.CompilerException;
import io.safelang.runtime.BuiltinRegistry;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

/** The functions of {@code safe_wasm_builtins.wasm} that compiled code calls. */
final class WasmHostBuiltins {

  private static final int I32 = TYPE_I32;
  private static final int I64 = TYPE_I64;
  private static final int[] NOTHING = {};

  /** Modules whose builtins need a network or processes, which this target does not have. */
  private static final Set<String> MISSING = Set.of("http", "system");

  static final List<Signature> ALL = all();

  private WasmHostBuiltins() {}

  private static List<Signature> all() {
    final var result =
        new ArrayList<>(
            List.of(
                of("safe_set_heap", NOTHING, I32),
                of("safe_describe", NOTHING, I32, I32),
                of("safe_finish", NOTHING),
                // Memory
                of("safe_block", I32, I32, I32),
                of("safe_keep", I64, I64),
                of("safe_drop", NOTHING, I64),
                of("safe_own", I64, I64),
                of("safe_own_at", I64, I64, I64),
                of("safe_store", NOTHING, I64, I64, I64),
                // Operators
                of("safe_operate", I64, I32, I64, I64),
                of("safe_negate", I64, I64),
                of("safe_invert", I64, I64),
                of("safe_truth", I32, I64),
                of("safe_append_text", I64, I64, I64),
                // Collections
                of("safe_list", I64, I32),
                of("safe_add", I64, I64, I64),
                of("safe_tuple", I64, I64),
                of("safe_unpack", NOTHING, I64, I32),
                of("safe_map", I64, I32),
                of("safe_put", I64, I64, I64, I64),
                of("safe_range", I64, I64, I64, I64),
                of("safe_iterate", I64, I64),
                of("safe_at", I64, I64, I64),
                of("safe_list_limit", I64),
                // Checks
                of("safe_stop", NOTHING, I32),
                of("safe_assert_fail", NOTHING, I64),
                of("safe_reject", NOTHING, I32),
                of("safe_deep", NOTHING, I32),
                of("safe_bound", I64, I64),
                of("safe_decrease", I64, I64, I64, I32),
                of("safe_expect", NOTHING, I64, I32, I32)));
    for (final var builtin : BuiltinRegistry.all()) {
      if (MISSING.contains(builtin.module())) continue;
      final var arity = builtin.signature().parameters().size();
      final var parameters = new int[arity + results(builtin.name()).size()];
      Arrays.fill(parameters, 0, arity, I64);
      Arrays.fill(parameters, arity, parameters.length, I32);
      result.add(of(name(builtin.name()), I64, parameters));
    }
    return List.copyOf(result);
  }

  private static Signature of(final String name, final int result, final int... parameters) {
    return new Signature(name, parameters, new int[] {result});
  }

  private static Signature of(final String name, final int[] results, final int... parameters) {
    return new Signature(name, parameters, results);
  }

  private static String name(final String builtin) {
    return "safe_on_" + builtin;
  }

  /** The function for {@code builtin}, which can also be called by another name. */
  static String function(final String builtin) {
    final var known = BuiltinRegistry.get(builtin);
    if (MISSING.contains(known.module())) {
      throw new CompilerException(
          "Network/process builtin '"
              + builtin
              + "' is not available in the WASM backend; use the interpreter, bytecode VM, JVM,"
              + " or native C backend");
    }
    return name(known.name());
  }

  /** The types of the module {@code file} whose numbers a builtin needs to create its result. */
  static List<String> results(final String builtin) {
    return switch (builtin) {
      case "fileopen" -> List.of("OpenResult", "File");
      case "fileread", "fileload", "sread" -> List.of("ReadResult");
      case "filewrite", "filesave", "swrite", "sflush" -> List.of("WriteResult");
      case "filereadlines" -> List.of("LinesResult");
      case "sopen" -> List.of("StreamResult", "Stream");
      case "sline" -> List.of("LineResult");
      default -> List.of();
    };
  }

  /** The name and the type of a function. */
  record Signature(String name, int[] parameters, int[] results) {}
}
