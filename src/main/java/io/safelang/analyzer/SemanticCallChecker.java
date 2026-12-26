package io.safelang.analyzer;

import io.safelang.ModuleRegistry;
import io.safelang.ast.*;
import io.safelang.runtime.BuiltinRegistry;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class SemanticCallChecker {

  private static final Set<String> RESOURCE_MODULES = Set.of("file", "binary");
  private static final Set<String> OPEN_NAMES = Set.of("open", "fileopen", "bopen");
  private static final Set<String> CLOSE_NAMES = Set.of("close", "fileclose", "bclose");

  private final TypeResolver resolver;
  private final ModuleRegistry registry;
  private final Map<String, FunctionDeclarationNode> functions;
  private final Map<String, Set<String>> selective;
  private final SemanticCallHooks hooks;

  SemanticCallChecker(
      final TypeResolver resolver,
      final ModuleRegistry registry,
      final Map<String, FunctionDeclarationNode> functions,
      final Map<String, Set<String>> selective,
      final SemanticCallHooks hooks) {
    this.resolver = resolver;
    this.registry = registry;
    this.functions = functions;
    this.selective = selective;
    this.hooks = hooks;
  }

  void check(final FunctionCallNode node) {
    expect(node);
    for (final var argument : node.arguments()) {
      hooks.analyze(argument);
    }

    final var name = node.name();
    final var closure = resolver.closure(node);
    if (closure != null) {
      registry.record(node);
      hooks.scope().markUsed(name);
      value(node, name, closure.parameterTypes());
      return;
    }
    track(node, name);

    if (node.hasPrefix()) {
      qualified(node, name);
      return;
    }

    final var enumeration = resolver.constructed(node, name, node.arguments());
    if (enumeration != null) {
      variant(node, name, enumeration);
      return;
    }

    if (unknown(name) && (functions.containsKey(name) || builtin(name))) {
      hooks.error(
          "Cannot call '"
              + name
              + "': the type of this variable is unknown and a function has the same name. "
              + "Declare the type of the variable",
          node);
      return;
    }

    if (hooks.module()) {
      final var builtin = BuiltinRegistry.id(name);
      if (builtin >= 0) {
        final var actual = node.arguments().size();
        final var min = BuiltinRegistry.minimum(builtin);
        final var max = BuiltinRegistry.arity(builtin);
        if (actual >= min && actual <= max) {
          if (hooks.strict() && !BuiltinRegistry.isStrictAllowed(name)) {
            hooks.error("Impure builtin '" + name + "' not allowed in strict mode", node);
          }
          final var signature = BuiltinRegistry.signature(name);
          if (signature != null) {
            resolver.validateArguments(signature, name, node);
          }
          return;
        }
      }
    }

    final var function = functions.get(name);
    if (function == null) {
      if (BuiltinRegistry.isBuiltin(name)) {
        hooks.error(
            "Built-in '"
                + name
                + "' requires import. Use: import "
                + BuiltinRegistry.module(name)
                + ";",
            node);
      } else {
        hooks.error("Undefined function: " + name, node);
      }
      return;
    }

    if (!arity(
        function.parameters().size(),
        resolver.requiredCount(function),
        node.arguments().size(),
        "Function '" + name + "'",
        node)) {
      return;
    }

    resolver.validateArguments(function, name, node);
    hooks.deterministic(function, null, node);
  }

  /** Note the types that the arguments must have. */
  private void expect(final FunctionCallNode node) {
    final var name = node.name();
    final var closure = resolver.closure(node);
    if (closure != null) {
      resolver.expect(closure.parameterTypes(), node.arguments());
      return;
    }
    final var enumeration =
        node.hasPrefix()
            ? registry.variant(node.prefix(), name)
            : resolver.constructed(node, name, node.arguments());
    if (enumeration != null) {
      resolver.expect(resolver.findVariant(enumeration, name).fields(), node.arguments());
      return;
    }
    final var declared =
        node.hasPrefix() ? registry.function(node.prefix(), name) : functions.get(name);
    final var function = declared != null ? declared : BuiltinRegistry.signature(name);
    if (function != null) resolver.expect(function, node.arguments());
  }

  private boolean unknown(final String name) {
    final var type = hooks.scope().variable(name);
    return hooks.scope().has(name)
        && (type == null || type.isVariable() || "?".equals(type.name()));
  }

  private boolean builtin(final String name) {
    return hooks.module() && BuiltinRegistry.isBuiltin(name);
  }

  private void track(final FunctionCallNode node, final String name) {
    if (hooks.current() != null) {
      final var qualified = node.hasPrefix() && RESOURCE_MODULES.contains(node.prefix());
      if (OPEN_NAMES.contains(name) && (qualified || BuiltinRegistry.isBuiltin(name))) {
        hooks.open();
      }
      if (CLOSE_NAMES.contains(name) && (qualified || BuiltinRegistry.isBuiltin(name))) {
        hooks.close();
      }
    }
  }

  private void qualified(final FunctionCallNode node, final String name) {
    final var module = node.prefix();
    hooks.use(module);
    if (!registry.has(module)) {
      hooks.error("Unknown module: " + module, node);
      return;
    }
    final var selected = selective.get(module);
    if (selected != null && !selected.contains(name)) {
      // Allow qualified enum variant construction (mod:Ok(...)) even when the enum's name isn't
      // in the selective set — the variant's owning enum is the gate, and the user is explicit
      // by qualifying.
      final var qualifiedVariant = registry.variant(module, name);
      if (qualifiedVariant == null) {
        hooks.error(
            "Function '"
                + name
                + "' was not included in selective import of module '"
                + module
                + "'",
            node);
        return;
      }
      variant(node, name, qualifiedVariant);
      return;
    }

    final var function = registry.function(module, name);
    if (function == null) {
      // Before erroring, check if the name refers to an enum variant exported by the module.
      // WasmCompiler.java:1054 already supports qualified variant construction but the analyzer
      // previously rejected it. This path unblocks mod:Ok(42) end-to-end.
      final var variant = registry.variant(module, name);
      if (variant != null) {
        variant(node, name, variant);
        return;
      }
      // Qualified call to a module-owned builtin with no SAFE trampoline (e.g. std:range):
      // resolve directly against the registry, mirroring the unqualified builtin path.
      final var builtin = BuiltinRegistry.id(name);
      if (builtin >= 0 && module.equals(BuiltinRegistry.module(name))) {
        if (!arity(
            BuiltinRegistry.arity(builtin),
            BuiltinRegistry.minimum(builtin),
            node.arguments().size(),
            "Function '" + module + ":" + name + "'",
            node)) {
          return;
        }
        if (hooks.strict() && !BuiltinRegistry.isStrictAllowed(name)) {
          hooks.error("Impure builtin '" + name + "' not allowed in strict mode", node);
        }
        final var signature = BuiltinRegistry.signature(name);
        if (signature != null) {
          resolver.validateArguments(signature, name, node);
        }
        return;
      }
      hooks.error("Undefined function '" + name + "' in module '" + module + "'", node);
      return;
    }
    if (!function.isPublic()) {
      hooks.error("Cannot access private function '" + name + "' in module '" + module + "'", node);
      return;
    }
    if (!arity(
        function.parameters().size(),
        resolver.requiredCount(function),
        node.arguments().size(),
        "Function '" + module + ":" + name + "'",
        node)) {
      return;
    }

    hooks.deterministic(function, module, node);

    final var builtin = BuiltinRegistry.signature(name);
    final var typed =
        (builtin != null
                && module.equals(BuiltinRegistry.module(name))
                && resolver.hasVariables(builtin))
            ? builtin
            : function;
    resolver.validateArguments(typed, name, node);
  }

  private void variant(
      final FunctionCallNode node, final String name, final EnumDeclarationNode enumeration) {
    registry.record(node, enumeration);
    final var variant = resolver.findVariant(enumeration, name);
    final var expected = variant.fields().size();
    final var actual = node.arguments().size();
    if (expected != actual) {
      hooks.error(
          "Enum variant '" + name + "' expects " + expected + " argument(s) but got " + actual,
          node);
      return;
    }
    final var bindings = new HashMap<String, TypeNode>();
    for (var index = 0; index < expected; index++) {
      final var declared = variant.fields().get(index);
      final var resolved = resolver.resolve(node.arguments().get(index));
      final var needed = resolver.check(declared, resolved, bindings);
      if (needed == null) {
        resolver.accepts(declared, resolved, node.arguments().get(index), node);
      } else {
        hooks.error(
            "Enum variant '"
                + name
                + "' argument "
                + (index + 1)
                + ": expected "
                + needed.fullName()
                + " but got "
                + resolved.fullName(),
            node);
      }
    }
  }

  private void value(final FunctionCallNode node, final String name, final List<TypeNode> params) {
    final var expected = params.size();
    final var actual = node.arguments().size();
    if (actual != expected) {
      hooks.error(
          "Function value '" + name + "' expects " + expected + " argument(s) but got " + actual,
          node);
      return;
    }
    for (var index = 0; index < actual; index++) {
      final var resolved = resolver.resolve(node.arguments().get(index));
      if (!resolver.accepts(params.get(index), resolved, node.arguments().get(index), node)) {
        hooks.error(
            "Function value '"
                + name
                + "' argument "
                + (index + 1)
                + ": expected "
                + params.get(index).fullName()
                + " but got "
                + resolved.fullName(),
            node);
      }
    }
  }

  private boolean arity(
      final int max, final int min, final int actual, final String name, final ASTNode node) {
    if (actual < min || actual > max) {
      if (min == max) {
        hooks.error(name + " expects " + max + " argument(s) but got " + actual, node);
      } else {
        hooks.error(
            name + " expects " + min + " to " + max + " argument(s) but got " + actual, node);
      }
      return false;
    }
    return true;
  }
}
