package io.safelang.analyzer;

import io.safelang.ModuleRegistry;
import io.safelang.ast.ASTNode;
import io.safelang.ast.FreeVariables;
import io.safelang.ast.FunctionCallNode;
import io.safelang.ast.FunctionDeclarationNode;
import io.safelang.ast.LambdaNode;
import io.safelang.ast.TraversingASTVisitor;
import io.safelang.ast.VariableDeclarationNode;
import io.safelang.ast.VariableReferenceNode;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/**
 * Finds constants that need the value of a constant declared later. Constants are calculated in the
 * order of their declarations, and a function can read any of them, so {@code const int A = f();}
 * may run {@code f} before the constants it reads have a value.
 */
final class ConstantOrder {

  private final List<VariableDeclarationNode> constants = new ArrayList<>();
  private final Map<String, Integer> positions = new HashMap<>();
  private final Map<String, FunctionDeclarationNode> functions = new HashMap<>();

  private final ModuleRegistry registry;

  /** {@code registry} must already know which calls run a variable. */
  ConstantOrder(final List<ASTNode> declarations, final ModuleRegistry registry) {
    this.registry = registry;
    for (final var declaration : declarations) {
      if (declaration instanceof FunctionDeclarationNode function) {
        functions.put(function.name(), function);
      } else if (declaration instanceof VariableDeclarationNode constant) {
        positions.put(constant.name(), constants.size());
        constants.add(constant);
      }
    }
  }

  /** Every constant that needs a later one, with the name of the later one. */
  Map<VariableDeclarationNode, String> early() {
    final var found = new HashMap<VariableDeclarationNode, String>();
    for (int i = 0; i < constants.size(); i++) {
      final var constant = constants.get(i);
      if (stored(constant)) continue;
      final var later = later(constant, i);
      if (later != null) found.put(constant, later);
    }
    return found;
  }

  /**
   * True when the initializer calls no function and reads no constant of the program, so the
   * functions in it are only stored.
   */
  private boolean stored(final VariableDeclarationNode constant) {
    final var used = new ArrayList<ASTNode>();
    constant.accept(
        new TraversingASTVisitor<Void>() {
          @Override
          public Void visitLambda(final LambdaNode node) {
            return null;
          }

          @Override
          public Void visitFunctionCall(final FunctionCallNode node) {
            if (node.hasPrefix()
                || functions.containsKey(node.name())
                || positions.containsKey(node.name())) {
              used.add(node);
            }
            return super.visitFunctionCall(node);
          }

          @Override
          public Void visitVariableReference(final VariableReferenceNode node) {
            if (!node.hasPrefix() && positions.containsKey(node.parts().getFirst())) used.add(node);
            return null;
          }
        });
    return used.isEmpty();
  }

  private String later(final VariableDeclarationNode constant, final int position) {
    final var seen = new HashSet<String>();
    final var pending = new ArrayDeque<>(names(constant));
    while (!pending.isEmpty()) {
      final var name = pending.pop();
      if (!seen.add(name)) continue;
      final var target = positions.get(name);
      if (target != null) {
        if (target >= position) return name;
        pending.addAll(names(constants.get(target)));
      } else if (functions.containsKey(name)) {
        final var function = functions.get(name);
        pending.addAll(FreeVariables.of(function, registry::isClosure));
        pending.addAll(calls(function.code()));
      }
    }
    return null;
  }

  private List<String> names(final VariableDeclarationNode constant) {
    if (!constant.hasInitializer()) return List.of();
    final var nodes = List.of(constant.initializer());
    final var names = calls(nodes);
    names.addAll(FreeVariables.of(List.of(), nodes, registry::isClosure));
    return names;
  }

  /** The functions that {@code nodes} call, which no variable of the same name hides. */
  private List<String> calls(final List<ASTNode> nodes) {
    final var names = new ArrayList<String>();
    final var visitor =
        new TraversingASTVisitor<Void>() {
          @Override
          public Void visitFunctionCall(final FunctionCallNode node) {
            if (!node.hasPrefix() && !registry.isClosure(node)) names.add(node.name());
            return super.visitFunctionCall(node);
          }
        };
    nodes.forEach(node -> node.accept(visitor));
    return names;
  }
}
