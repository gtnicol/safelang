package io.safelang.ast;

import java.util.*;

/**
 * Represents a lambda expression: fn(x, y) -> x + y Parameters may have optional type annotations.
 *
 * @param isReference true for a lambda of {@link #of}, whose call does not count toward the depth
 *     limit, because the call of the function inside does
 */
public record LambdaNode(
    int line, int column, List<ParameterNode> parameters, ASTNode body, boolean isReference)
    implements ASTNode {

  public LambdaNode {
    parameters = parameters != null ? List.copyOf(parameters) : List.of();
  }

  public LambdaNode(
      final int line, final int column, final List<ParameterNode> parameters, final ASTNode body) {
    this(line, column, parameters, body, false);
  }

  /**
   * A lambda that calls {@code function}, for targets that use the function as a value.
   *
   * @param prefix the module to call it through, or null for a function of the current module
   */
  public static LambdaNode of(final String prefix, final FunctionDeclarationNode function) {
    final var line = function.line();
    final var column = function.column();
    final var parameters = new ArrayList<ParameterNode>();
    final var arguments = new ArrayList<ASTNode>();
    for (final var parameter : function.parameters()) {
      // A name that no program can use, so it hides nothing.
      final var name = "$" + parameters.size();
      parameters.add(new ParameterNode(line, column, parameter.type(), name));
      arguments.add(new VariableReferenceNode(line, column, List.of(name)));
    }
    final var call = new FunctionCallNode(line, column, prefix, function.name(), arguments);
    return new LambdaNode(line, column, parameters, call, true);
  }

  @Override
  public <T> T accept(final ASTVisitor<T> visitor) {
    return visitor.visitLambda(this);
  }
}
