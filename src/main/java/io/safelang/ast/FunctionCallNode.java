package io.safelang.ast;

import java.util.*;

/** Represents a function call. */
public record FunctionCallNode(
    int line, int column, String prefix, String name, List<ASTNode> arguments) implements ASTNode {

  public FunctionCallNode {
    arguments = arguments != null ? List.copyOf(arguments) : List.of();
  }

  public boolean hasPrefix() {
    return prefix != null && !prefix.isEmpty();
  }

  /** The called name read as a variable, for a call that runs the function held by a variable. */
  public VariableReferenceNode reference() {
    return new VariableReferenceNode(line, column, null, List.of(name));
  }

  @Override
  public <T> T accept(final ASTVisitor<T> visitor) {
    return visitor.visitFunctionCall(this);
  }
}
