package io.safelang.analyzer;

import io.safelang.ModuleRegistry;
import io.safelang.ast.ASTNode;
import io.safelang.ast.FunctionDeclarationNode;
import io.safelang.ast.ProgramNode;
import io.safelang.runtime.BuiltinRegistry;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Finds out whether code can use a nondeterministic builtin or a host value such as {@code OS}.
 * Strict mode rejects such code. {@link Reach} decides what code can reach.
 */
class PurityChecker {

  /**
   * Why code is nondeterministic.
   *
   * @param name the builtin or host value
   * @param user the function that uses it, or null if the checked code uses it itself
   */
  record Cause(String name, String user) {}

  private final Map<FunctionDeclarationNode, Cause> causes = new IdentityHashMap<>();
  // Functions that were searched to the end without finding a cause.
  private final Set<FunctionDeclarationNode> clean =
      Collections.newSetFromMap(new IdentityHashMap<>());
  private final Reach reach;

  PurityChecker(final ProgramNode program, final ModuleRegistry registry) {
    this.reach = new Reach(program, registry);
  }

  /** Why {@code function} is nondeterministic, or null if it is not. */
  Cause cause(final FunctionDeclarationNode function, final String module) {
    if (causes.containsKey(function)) return causes.get(function);
    final var cause = search(List.of(new Reach.Target(function, module)));
    if (cause != null) causes.put(function, cause);
    return cause;
  }

  /** Why code at the top level of {@code module} is nondeterministic, or null if it is not. */
  Cause cause(final ASTNode node, final String module) {
    return cause(reach.uses(node, module));
  }

  /** The cause for each top-level statement of {@code source}, which is null if there is none. */
  List<Cause> causes(final ProgramNode source, final String module) {
    return reach.statements(source, module).stream().map(this::cause).toList();
  }

  private Cause cause(final Reach.Uses uses) {
    final var name = refused(uses);
    return name != null ? new Cause(name, null) : search(uses.targets());
  }

  /** Visit every function that can be reached, nearest first. */
  private Cause search(final List<Reach.Target> start) {
    final Set<FunctionDeclarationNode> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    final var pending = new ArrayDeque<>(start);
    while (!pending.isEmpty()) {
      final var target = pending.poll();
      final var function = target.function();
      if (clean.contains(function) || !seen.add(function)) continue;
      final var uses = reach.uses(target);
      final var name = refused(uses);
      if (name != null) return new Cause(name, target.name());
      pending.addAll(uses.targets());
    }
    clean.addAll(seen);
    return null;
  }

  /** The first nondeterministic builtin or host value that code uses itself, or null. */
  private static String refused(final Reach.Uses uses) {
    if (!uses.hosts().isEmpty()) return uses.hosts().getFirst();
    return uses.builtins().stream()
        .filter(name -> !BuiltinRegistry.isStrictAllowed(name))
        .findFirst()
        .orElse(null);
  }
}
