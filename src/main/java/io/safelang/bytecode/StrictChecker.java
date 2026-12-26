package io.safelang.bytecode;

import io.safelang.runtime.BuiltinRegistry;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Checks that the main code of a file cannot reach a nondeterministic builtin or a host value such
 * as {@code OS}. A function counts as reached when reached code calls it or creates a value of it.
 *
 * <p>Functions that nothing refers to are ignored, because a file holds all functions of the
 * modules it imports. The check assumes a file that {@link BytecodeReader} accepted.
 */
public final class StrictChecker {

  private static final String MAIN = "main";

  private final BytecodeModule module;
  private final Map<String, FunctionDefinition> functions = new HashMap<>();
  private final Set<String> declared = new HashSet<>();
  private final Set<FunctionDefinition> seen = new HashSet<>();
  private final ArrayDeque<FunctionDefinition> pending = new ArrayDeque<>();

  private StrictChecker(final BytecodeModule module) {
    this.module = module;
    for (final var function : module.functions()) functions.put(function.name(), function);
    for (final var global : module.globals()) declared.add(global.name());
  }

  /** Throws if the main code can reach something nondeterministic. */
  public static void check(final BytecodeModule module) {
    new StrictChecker(module).run();
  }

  private void run() {
    scan(module.main(), MAIN);
    while (!pending.isEmpty()) {
      final var function = pending.poll();
      if (!seen.add(function)) continue;
      scan(function.bytecode(), function.name());
      scan(function.requires(), function.name());
      scan(function.ensures(), function.name());
      scan(function.decreases(), function.name());
    }
  }

  private void scan(final byte[] code, final String user) {
    if (code == null) return;
    final var buffer = ByteBuffer.wrap(code);
    while (buffer.hasRemaining()) {
      final var start = buffer.position();
      final var instruction = OpCode.fromCode(buffer.get() & 0xFF);
      switch (instruction) {
        case CALL -> call(name(buffer), user);
        case CLOSURE -> pending.add(module.function(buffer.getShort() & 0xFFFF));
        case LOAD_GLOBAL -> {
          final var name = name(buffer);
          // A program can declare a variable of its own with this name. It never shows the host
          // value.
          if (BuiltinRegistry.isHost(name) && !declared.contains(name)) refuse(name, user);
        }
        default -> {}
      }
      buffer.position(start + instruction.getInstructionSize());
    }
  }

  /** Follows the name rules of {@link BytecodeVM}: a function of the file hides a builtin. */
  private void call(final String name, final String user) {
    final var function = functions.get(name);
    if (function != null) {
      pending.add(function);
      return;
    }
    final var builtin = name.startsWith("$") ? name.substring(1) : name;
    if (!BuiltinRegistry.isStrictAllowed(builtin)) refuse(builtin, user);
  }

  private String name(final ByteBuffer buffer) {
    return module.pool().getString(buffer.getShort() & 0xFFFF);
  }

  private static void refuse(final String name, final String user) {
    throw new BytecodeException(
        "This file is not allowed in strict mode: '"
            + user.replace('$', ':')
            + "' uses '"
            + name
            + "'");
  }
}
