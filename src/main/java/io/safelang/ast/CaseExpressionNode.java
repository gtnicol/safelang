package io.safelang.ast;

import java.util.ArrayList;
import java.util.List;

/** Represents a case expression. */
public record CaseExpressionNode(
    int line, int column, ASTNode subject, List<CaseBranchNode> branches, ASTNode fallback)
    implements ASTNode {

  /** The error of a case whose value is needed, but that has no branch for its subject. */
  public static final String UNMATCHED = "No branch of the case matches";

  public CaseExpressionNode {
    branches = branches != null ? List.copyOf(branches) : List.of();
  }

  public boolean hasFallback() {
    return fallback != null;
  }

  /** The code that can run after the subject is evaluated. */
  public List<ASTNode> arms() {
    final var arms = new ArrayList<ASTNode>(branches);
    if (hasFallback()) arms.add(fallback);
    return arms;
  }

  @Override
  public <T> T accept(final ASTVisitor<T> visitor) {
    return visitor.visitCaseExpression(this);
  }
}
