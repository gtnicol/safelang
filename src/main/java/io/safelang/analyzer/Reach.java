package io.safelang.analyzer;

import io.safelang.ModuleRegistry;
import io.safelang.SAFEException;
import io.safelang.ast.ASTNode;
import io.safelang.ast.DestructureNode;
import io.safelang.ast.FreeVariables;
import io.safelang.ast.FunctionCallNode;
import io.safelang.ast.FunctionDeclarationNode;
import io.safelang.ast.ProgramNode;
import io.safelang.ast.TraversingASTVisitor;
import io.safelang.ast.VariableDeclarationNode;
import io.safelang.ast.VariableReferenceNode;
import io.safelang.runtime.BuiltinRegistry;
import io.safelang.runtime.Capabilities;
import io.safelang.runtime.Capability;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Finds the functions and builtins that code can reach.
 *
 * <p>A function that is named counts as called, because a function value can be called anywhere
 * later. Calls through variables therefore need no treatment of their own.
 */
public final class Reach {

  /** A function and its module, which is null for a function of the program. */
  record Target(FunctionDeclarationNode function, String module) {
    String name() {
      return module == null ? function.name() : module + ":" + function.name();
    }
  }

  /** What a piece of code names itself: host values such as {@code OS}, builtins and functions. */
  record Uses(List<String> hosts, List<String> builtins, List<Target> targets) {}

  /** The functions and constants that a module or the program declares. */
  private record Names(Map<String, FunctionDeclarationNode> functions, Set<String> constants) {
    static Names of(final ProgramNode program) {
      final var functions = new HashMap<String, FunctionDeclarationNode>();
      final var constants = new HashSet<String>();
      for (final var declaration : program.declarations()) {
        if (declaration instanceof FunctionDeclarationNode function) {
          functions.put(function.name(), function);
        } else if (declaration instanceof VariableDeclarationNode constant) {
          constants.add(constant.name());
        }
      }
      return new Names(functions, constants);
    }
  }

  private final Map<String, Names> modules = new HashMap<>();
  private final Names program;
  private final ModuleRegistry registry;

  Reach(final ProgramNode program, final ModuleRegistry registry) {
    this.program = Names.of(program);
    this.registry = registry;
  }

  /**
   * The modules of {@code registry} with only those functions that {@code program} can reach. All
   * functions of the program itself count as reachable, and so do the constants and the top-level
   * code of every module.
   *
   * @throws SAFEException if reachable code uses a builtin without its permission
   */
  public static ModuleRegistry select(
      final ProgramNode program, final ModuleRegistry registry, final Capabilities capabilities) {
    final var reach = new Reach(program, registry);
    final var pending = new ArrayDeque<Target>();
    reach.start(program, null, capabilities, pending);
    for (final var module : registry.modules()) {
      reach.start(registry.program(module), module, capabilities, pending);
    }
    final Set<FunctionDeclarationNode> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    while (!pending.isEmpty()) {
      final var target = pending.poll();
      if (!seen.add(target.function())) continue;
      final var uses = reach.uses(target);
      permit(uses, target, capabilities);
      pending.addAll(uses.targets());
    }
    final var result = new ModuleRegistry(registry);
    for (final var name : registry.modules()) {
      final var module = registry.program(name);
      final var declarations =
          module.declarations().stream()
              .filter(node -> !(node instanceof FunctionDeclarationNode) || seen.contains(node))
              .toList();
      result.register(
          name,
          new ProgramNode(
              module.line(),
              module.column(),
              module.header(),
              module.name(),
              module.imports(),
              declarations,
              module.statements()));
    }
    return result;
  }

  /** Add what runs without a call: constants, top-level code, and functions of the program. */
  private void start(
      final ProgramNode source,
      final String module,
      final Capabilities capabilities,
      final ArrayDeque<Target> pending) {
    final var found = statements(source, module);
    for (final var declaration : source.declarations()) {
      if (declaration instanceof VariableDeclarationNode) {
        found.add(uses(declaration, module));
      } else if (module == null && declaration instanceof FunctionDeclarationNode function) {
        pending.add(new Target(function, null));
      }
    }
    for (final var uses : found) {
      permit(uses, null, capabilities);
      pending.addAll(uses.targets());
    }
  }

  /**
   * What each top-level statement names. A variable hides a function or host value of the same name
   * from its declaration on.
   */
  List<Uses> statements(final ProgramNode source, final String module) {
    final var result = new ArrayList<Uses>();
    final var declared = new HashSet<String>();
    for (final var node : source.statements()) {
      final var names =
          new ArrayList<>(FreeVariables.of(List.of(), List.of(node), registry::isClosure));
      names.removeAll(declared);
      result.add(uses(names, node, module));
      if (node instanceof VariableDeclarationNode variable) declared.add(variable.name());
      if (node instanceof DestructureNode destructure) declared.addAll(destructure.names());
    }
    return result;
  }

  private static void permit(final Uses uses, final Target user, final Capabilities capabilities) {
    for (final var name : uses.builtins()) {
      for (final var capability : BuiltinRegistry.capabilities(name)) {
        permit("builtin", name, capability, user, capabilities);
      }
    }
    for (final var name : uses.hosts()) {
      permit("variable", name, BuiltinRegistry.variableCapability(name), user, capabilities);
    }
  }

  private static void permit(
      final String kind,
      final String name,
      final Capability capability,
      final Target user,
      final Capabilities capabilities) {
    if (capability == null || capabilities.granted(capability)) return;
    throw new SAFEException(
        "%s '%s' requires capability %s%s, which this build does not permit; rebuild with --allow %s"
            .formatted(
                kind,
                name,
                capability,
                user == null ? "" : ", used by '" + user.name() + "'",
                capability.name().toLowerCase(Locale.ROOT)));
  }

  Uses uses(final Target target) {
    final var function = target.function();
    return uses(FreeVariables.of(function, registry::isClosure), function, target.module());
  }

  /** What code at the top level of {@code module} names. */
  Uses uses(final ASTNode node, final String module) {
    return uses(FreeVariables.of(List.of(), List.of(node), registry::isClosure), node, module);
  }

  private Uses uses(final List<String> names, final ASTNode node, final String module) {
    final var scope = module == null ? program : modules.computeIfAbsent(module, this::load);
    final var hosts = new ArrayList<String>();
    final var builtins = new ArrayList<String>();
    final var targets = new ArrayList<Target>();
    for (final var name : names) {
      if (scope.constants().contains(name)) continue;
      if (scope.functions().containsKey(name)) {
        targets.add(new Target(scope.functions().get(name), module));
      } else if (BuiltinRegistry.isHost(name)) {
        hosts.add(name);
      }
    }
    node.accept(
        new TraversingASTVisitor<Void>() {
          @Override
          public Void visitFunctionCall(final FunctionCallNode call) {
            if (!registry.isClosure(call) && registry.owner(call) == null) {
              final var target = target(call, scope, module);
              if (target != null) {
                targets.add(target);
              } else {
                builtins.add(call.name());
              }
            }
            return super.visitFunctionCall(call);
          }

          @Override
          public Void visitVariableReference(final VariableReferenceNode reference) {
            if (reference.hasPrefix()) {
              final var function =
                  registry.function(reference.prefix(), reference.parts().getFirst());
              if (function != null) targets.add(new Target(function, reference.prefix()));
            }
            return null;
          }
        });
    return new Uses(hosts, builtins, targets);
  }

  private Names load(final String module) {
    return Names.of(registry.program(module));
  }

  /** The function that a call runs, or null for a builtin or an enum variant. */
  private Target target(final FunctionCallNode call, final Names scope, final String module) {
    if (call.hasPrefix()) {
      final var function = registry.function(call.prefix(), call.name());
      return function == null ? null : new Target(function, call.prefix());
    }
    // Builtins win over functions of the same name in a module, and lose in the program.
    if (module != null && BuiltinRegistry.accepts(call.name(), call.arguments().size())) {
      return null;
    }
    final var function = scope.functions().get(call.name());
    return function == null ? null : new Target(function, module);
  }
}
