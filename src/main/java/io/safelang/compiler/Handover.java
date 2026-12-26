package io.safelang.compiler;

import io.safelang.ast.ASTNode;
import io.safelang.ast.AssignmentNode;
import io.safelang.ast.CaseExpressionNode;
import io.safelang.ast.DestructureNode;
import io.safelang.ast.DoExpressionNode;
import io.safelang.ast.EnumPatternNode;
import io.safelang.ast.FunctionCallNode;
import io.safelang.ast.IfExpressionNode;
import io.safelang.ast.TraversingASTVisitor;
import io.safelang.ast.VariableDeclarationNode;
import io.safelang.ast.VariableReferenceNode;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.BiPredicate;

/**
 * Finds the reads of an assignment's target that are the last use of its old value.
 *
 * <p>In {@code x = append(x, v)} or {@code x = f(x)} nothing can see the old value once the call
 * starts, so the call may take over the variable's reference and write to the value in place.
 */
public final class Handover {

  private final List<String> target;
  private final BiPredicate<FunctionCallNode, Integer> owner;
  private final Set<ASTNode> reads = Collections.newSetFromMap(new IdentityHashMap<>());

  private Handover(final List<String> target, final BiPredicate<FunctionCallNode, Integer> owner) {
    this.target = target;
    this.owner = owner;
  }

  /**
   * The nodes, compared by identity, that may take the old value of {@code target} when {@code
   * value} is assigned to it. {@code owner} tells whether a call takes over the argument at a
   * position.
   */
  public static Set<ASTNode> of(
      final ASTNode value,
      final List<String> target,
      final BiPredicate<FunctionCallNode, Integer> owner) {
    final var handover = new Handover(target, owner);
    handover.visit(value);
    return handover.reads;
  }

  private void visit(final ASTNode node) {
    if (reads(node, target)) {
      reads.add(node);
      return;
    }
    if (node == null || shadows(node, target.getFirst())) return;
    switch (node) {
      case IfExpressionNode choice -> {
        visit(choice.then());
        visit(choice.otherwise());
      }
      case DoExpressionNode block -> visit(block.expression());
      case CaseExpressionNode cases -> {
        // The variables of a pattern refer to parts of the subject. A call holds its result.
        final var borrowed =
            !(cases.subject() instanceof FunctionCallNode)
                && mentions(cases.subject(), target.getFirst()) > 0;
        for (final var branch : cases.branches()) {
          if (!borrowed || !binds(branch.pattern())) visit(branch.result());
        }
        visit(cases.fallback());
      }
      case FunctionCallNode call -> {
        if (mentions(call, target.getFirst()) != 1) return;
        for (int i = 0; i < call.arguments().size(); i++) {
          final var argument = call.arguments().get(i);
          if (owner.test(call, i) || !reads(argument, target)) visit(argument);
        }
      }
      default -> {}
    }
  }

  private static boolean binds(final ASTNode pattern) {
    return pattern instanceof EnumPatternNode enumeration
        ? enumeration.hasBindings()
        : pattern instanceof VariableReferenceNode;
  }

  /** True when {@code node} is a plain read of the variable or field path {@code target}. */
  public static boolean reads(final ASTNode node, final List<String> target) {
    return node instanceof VariableReferenceNode reference
        && !reference.hasPrefix()
        && reference.parts().equals(target);
  }

  /** True when {@code name} means something else inside the arms of {@code node}. */
  public static boolean shadows(final ASTNode node, final String name) {
    return switch (node) {
      case DoExpressionNode block ->
          block.statements().stream()
              .anyMatch(
                  statement ->
                      statement instanceof VariableDeclarationNode variable
                              && variable.name().equals(name)
                          || statement instanceof DestructureNode destructure
                              && destructure.names().contains(name));
      case CaseExpressionNode cases ->
          cases.branches().stream()
              .anyMatch(
                  branch ->
                      switch (branch.pattern()) {
                        case EnumPatternNode pattern -> pattern.bindings().contains(name);
                        case VariableReferenceNode pattern -> pattern.parts().equals(List.of(name));
                        case null, default -> false;
                      });
      default -> false;
    };
  }

  /** How often {@code node} reads, writes or calls the variable {@code name}. */
  public static int mentions(final ASTNode node, final String name) {
    final var count = new int[1];
    node.accept(
        new TraversingASTVisitor<Void>() {
          @Override
          public Void visitVariableReference(final VariableReferenceNode reference) {
            if (reference.parts().getFirst().equals(name)) count[0]++;
            return super.visitVariableReference(reference);
          }

          @Override
          public Void visitAssignment(final AssignmentNode assignment) {
            if (assignment.parts().getFirst().equals(name)) count[0]++;
            return super.visitAssignment(assignment);
          }

          @Override
          public Void visitFunctionCall(final FunctionCallNode call) {
            if (call.name().equals(name)) count[0]++;
            return super.visitFunctionCall(call);
          }
        });
    return count[0];
  }
}
