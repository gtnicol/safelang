package io.safelang.ast;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** Finds the variables that code writes to, as a whole or through a field or index. */
public final class Writes {

  private Writes() {}

  public static Set<String> of(final ASTNode... nodes) {
    return of(Arrays.asList(nodes));
  }

  /**
   * True when {@code node} reads a variable, or a part of one, that code in {@code later} writes
   * to. The value then needs a reference of its own until that code is done.
   */
  public static boolean change(final ASTNode node, final Iterable<? extends ASTNode> later) {
    return switch (node) {
      case VariableReferenceNode reference -> of(later).contains(reference.parts().getFirst());
      case FieldAccessNode access -> change(access.receiver(), later);
      case IndexAccessNode access -> change(access.container(), later);
      default -> false;
    };
  }

  /** Names assigned anywhere in {@code nodes}, which may contain nulls. */
  public static Set<String> of(final Iterable<? extends ASTNode> nodes) {
    final var names = new HashSet<String>();
    final var visitor =
        new TraversingASTVisitor<Void>() {
          @Override
          public Void visitAssignment(final AssignmentNode node) {
            names.add(node.parts().getFirst());
            return super.visitAssignment(node);
          }

          @Override
          public Void visitIndexAssignment(final IndexAssignmentNode node) {
            if (node.container() instanceof VariableReferenceNode root) {
              names.add(root.parts().getFirst());
            }
            return super.visitIndexAssignment(node);
          }
        };
    for (final var node : nodes) if (node != null) node.accept(visitor);
    return names;
  }
}
