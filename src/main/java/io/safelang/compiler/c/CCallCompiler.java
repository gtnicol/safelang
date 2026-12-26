package io.safelang.compiler.c;

import io.safelang.ast.FunctionCallNode;
import io.safelang.ast.Writes;
import io.safelang.compiler.CompilerException;
import io.safelang.runtime.BuiltinRegistry;
import java.util.ArrayList;
import java.util.List;

/**
 * Emits C code for SAFE function calls.
 *
 * <p>Handles every flavour the language supports:
 *
 * <ul>
 *   <li>module-qualified calls ({@code io:println})
 *   <li>builtin functions (delegated to {@link CBuiltinResolver} via the context)
 *   <li>enum variant constructors ({@code Some(x)}, {@code Ok(v)})
 *   <li>intra-module user-function calls
 *   <li>top-level user-function calls
 *   <li>closure invocation through a {@code fn<...>} variable
 *   <li>calls with missing arguments, which run a function that calculates the default values
 * </ul>
 *
 * <p>Stateless apart from the injected {@link CCallContext}.
 */
final class CCallCompiler {

  private final CCallContext context;
  private final COwnership ownership;

  CCallCompiler(final CCallContext context, final COwnership ownership) {
    this.context = context;
    this.ownership = ownership;
  }

  String compile(final FunctionCallNode node) {
    final var name = node.name();

    // Each argument carries a reference of its own, which the callee releases when it returns.
    final var arguments = node.arguments();
    if (context.closure(node)) return invoke(node);
    final var values = new ArrayList<String>();
    for (int i = 0; i < arguments.size(); i++) values.add(context.argument(node, i));

    // Module-qualified calls: io:println -> mangled name or builtin
    if (node.hasPrefix()) {
      final var prefix = node.prefix();
      if (context.modules().contains(prefix)) {
        // Qualified enum variant construction: mod:Ok(42). If the prefix module exports an
        // enum whose variant matches `name`, emit the variant constructor. C flattens modules
        // at codegen time so the owning enum is a compile-time identifier.
        final var owner = context.owner(node);
        if (owner != null) return call(owner + "_" + name + "_new", node, values);

        // Try builtin resolution only if the prefix matches the builtin's module.
        // Skip when the module defines a wrapper that returns a different type than the
        // raw builtin (e.g., file:read returns ReadResult via fileload, not raw char*).
        final var module = BuiltinRegistry.module(name);
        if (module != null && module.equals(prefix)) {
          final var wrapper =
              context.registry() != null ? context.registry().functions(prefix).get(name) : null;
          final var skip =
              wrapper != null
                  && wrapper.returns() != null
                  && !wrapper.returns().name().equals(BuiltinRegistry.returns(name));
          if (!skip) {
            final var builtin = context.resolveLibrary(name, arguments);
            if (builtin != null) return builtin;
          }
        }

        // Call mangled module function — enforce visibility
        if (context.registry() != null) {
          final var declaration = context.registry().functions(prefix).get(name);
          if (declaration != null && !declaration.isPublic()) {
            throw new CompilerException(
                "Cannot access private function '" + name + "' in module '" + prefix + "'");
          }
        }
        final var mangled = context.mangle(prefix, name);
        return pad(prefix + ":" + name, mangled, node, values);
      }
      return call(prefix + "_" + name, node, values);
    }

    // Enum variant construction: Some(x), Ok(v), etc.
    final var owner = context.owner(node);
    if (owner != null) return call(owner + "_" + name + "_new", node, values);

    // In a module, builtins take precedence over functions of the same name. In the program,
    // functions do.
    if (context.currentModule() != null || !context.emitted().contains(name)) {
      final var builtin = context.resolveBuiltin(name, arguments);
      if (builtin != null) return builtin;
    }

    // Intra-module call resolution
    if (context.currentModule() != null) {
      // Check if function name is a builtin — builtins take priority
      // to prevent module wrappers from self-recursing
      if (!BuiltinRegistry.isBuiltin(name)) {
        final var mangled = context.mangle(context.currentModule(), name);
        if (context.emitted().contains(mangled)) {
          return pad(mangled, mangled, node, values);
        }
      }
    }

    // Regular function call — mangle user-defined functions to avoid libc collisions
    if (context.emitted().contains(name)) {
      final var mangled = context.mangle(name);
      return pad(name, mangled, node, values);
    }
    // Calls in a module that was not analyzed are not recorded.
    if (context.variables().containsKey(name)) return invoke(node);
    return pad(name, name, node, values);
  }

  /**
   * Call the C function {@code target} with the {@code values} of the arguments of {@code node}.
   */
  private String call(final String target, final FunctionCallNode node, final List<String> values) {
    return ownership.ordered(
        node.arguments(), values, parts -> target + "(" + String.join(", ", parts) + ")");
  }

  /** Call the C function {@code target}, or the function that fills in the missing arguments. */
  private String pad(
      final String key,
      final String target,
      final FunctionCallNode node,
      final List<String> values) {
    final var declaration = context.functions().get(key);
    final var count = node.arguments().size();
    final var missing = declaration != null && count < declaration.parameters().size();
    return call(missing ? partial(target, count) : target, node, values);
  }

  /** The C function that calls {@code target} with default values after {@code count} arguments. */
  static String partial(final String target, final int count) {
    return "__default" + count + "_" + target;
  }

  /** Emit an indirect closure call: cast the function pointer and apply the args. */
  private String invoke(final FunctionCallNode node) {
    final var arguments = node.arguments();
    // Parse fn<P1, P2, ..., R> to get param types and return type
    final var parameters = context.params(context.infer(node.reference()));
    final var ctype = parameters.isEmpty() ? "int64_t" : context.translate(parameters.getLast());

    final var generic = converts(node, parameters);
    final var name = generic ? "__closure__" : context.emit(node.reference());

    // Build cast: RetType(*)(P1, P2, ..., void*)
    final var cast = new StringBuilder("(");
    cast.append(ctype).append("(*)(");
    for (int i = 0; i < arguments.size(); i++) {
      if (i > 0) cast.append(", ");
      if (i < parameters.size() - 1) {
        cast.append(context.translate(parameters.get(i)));
      } else {
        cast.append("int64_t");
      }
    }
    if (!arguments.isEmpty()) cast.append(", ");
    cast.append("void*))");

    // Build call: ((RetType(*)(Params, void*))name->fn)(args, name->context)
    // Closures are always boxed (SAFEClosure*).
    final var builder = new StringBuilder();
    builder.append("(").append(cast).append(name).append("->fn)(");
    for (int i = 0; i < arguments.size(); i++) {
      if (i > 0) builder.append(", ");
      builder.append(generic ? "__given" + i + "__" : context.emit(arguments.get(i)));
    }
    if (!arguments.isEmpty()) builder.append(", ");
    builder.append(name).append("->context)");
    return generic ? hold(node, parameters, builder.toString()) : builder.toString();
  }

  /**
   * True if an argument of a call through a variable has or gets a type with type variables, is a
   * temporary, or acts while the call already uses other values.
   */
  private boolean converts(final FunctionCallNode node, final List<String> parameters) {
    final var arguments = node.arguments();
    if (Writes.change(node.reference(), arguments)) return true;
    if (arguments.size() > 1 && arguments.stream().anyMatch(ownership::acts)) return true;
    for (int i = 0; i < arguments.size() && i < parameters.size() - 1; i++) {
      if (CTypes.open(parameters.get(i))
          || CTypes.open(context.infer(arguments.get(i)))
          || ownership.isTemporary(arguments.get(i))) {
        return true;
      }
    }
    return false;
  }

  /**
   * Keep the converted arguments of {@code call} until it is done, since a closure borrows them.
   */
  private String hold(
      final FunctionCallNode node, final List<String> parameters, final String call) {
    final var builder = new StringBuilder("({ ");
    final var releases = new StringBuilder();
    final var closure = node.reference();
    final var kept = Writes.change(closure, node.arguments());
    builder
        .append("SAFEClosure* __closure__ = ")
        .append(kept ? ownership.own(closure) : context.emit(closure))
        .append("; ");
    if (kept) releases.append(ownership.release("__closure__", context.infer(closure)));
    for (int i = 0; i < node.arguments().size(); i++) {
      final var argument = node.arguments().get(i);
      final var type = parameters.get(i);
      final var name = "__given" + i + "__";
      final var borrowed =
          !CTypes.differ(context.infer(argument), type)
              && !ownership.isTemporary(argument)
              && !Writes.change(argument, node.arguments().subList(i + 1, node.arguments().size()));
      builder
          .append(context.translate(type))
          .append(" ")
          .append(name)
          .append(" = ")
          .append(borrowed ? context.emit(argument) : ownership.own(argument, type))
          .append("; ");
      if (!borrowed) releases.append(ownership.release(name, type));
    }
    if (releases.isEmpty()) return builder.append(call).append("; })").toString();
    if ("void".equals(parameters.getLast())) {
      return builder.append(call).append("; ").append(releases).append("})").toString();
    }
    return builder
        .append("__auto_type __result__ = ")
        .append(call)
        .append("; ")
        .append(releases)
        .append("__result__; })")
        .toString();
  }
}
