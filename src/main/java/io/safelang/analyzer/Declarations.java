package io.safelang.analyzer;

import io.safelang.ast.ASTNode;
import io.safelang.ast.DestructureNode;
import io.safelang.ast.EnumPatternNode;
import io.safelang.ast.ForStatementNode;
import io.safelang.ast.LambdaNode;
import io.safelang.ast.TraversingASTVisitor;
import io.safelang.ast.VariableDeclarationNode;
import java.util.ArrayList;
import java.util.List;

/** Finds the variables that code declares, in every nested scope. */
final class Declarations extends TraversingASTVisitor<Void> {

  private final List<String> names = new ArrayList<>();
  private final List<String> bindings = new ArrayList<>();

  private Declarations() {}

  /** Every declared name, once per declaration. */
  static List<String> of(final List<ASTNode> body) {
    final var visitor = visit(body);
    visitor.names.addAll(visitor.bindings);
    return visitor.names;
  }

  /** As {@link #of}, without the names that patterns bind. */
  static List<String> unbound(final List<ASTNode> body) {
    return visit(body).names;
  }

  private static Declarations visit(final List<ASTNode> body) {
    final var visitor = new Declarations();
    body.forEach(node -> node.accept(visitor));
    return visitor;
  }

  @Override
  public Void visitVariableDeclaration(final VariableDeclarationNode node) {
    names.add(node.name());
    return super.visitVariableDeclaration(node);
  }

  @Override
  public Void visitDestructure(final DestructureNode node) {
    names.addAll(node.names());
    return super.visitDestructure(node);
  }

  @Override
  public Void visitForStatement(final ForStatementNode node) {
    names.add(node.variable());
    return super.visitForStatement(node);
  }

  @Override
  public Void visitLambda(final LambdaNode node) {
    node.parameters().forEach(parameter -> names.add(parameter.name()));
    return super.visitLambda(node);
  }

  @Override
  public Void visitEnumPattern(final EnumPatternNode node) {
    bindings.addAll(node.bindings());
    return null;
  }
}
