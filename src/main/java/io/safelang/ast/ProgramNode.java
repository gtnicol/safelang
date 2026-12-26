package io.safelang.ast;

import java.util.*;

/**
 * A program or module. {@code types} are the types that its text names and that are neither
 * declared in it nor replaced by the parser, as they are written.
 */
public record ProgramNode(
    int line,
    int column,
    String header,
    String name,
    List<ImportNode> imports,
    List<ASTNode> declarations,
    List<ASTNode> statements,
    List<TypeNode> types)
    implements ASTNode {

  public ProgramNode {
    imports = imports != null ? List.copyOf(imports) : List.of();
    declarations = declarations != null ? List.copyOf(declarations) : List.of();
    statements = statements != null ? List.copyOf(statements) : List.of();
    types = types != null ? List.copyOf(types) : List.of();
  }

  public ProgramNode(
      final int line,
      final int column,
      final String header,
      final String name,
      final List<ImportNode> imports,
      final List<ASTNode> declarations,
      final List<ASTNode> statements) {
    this(line, column, header, name, imports, declarations, statements, List.of());
  }

  @Override
  public <T> T accept(final ASTVisitor<T> visitor) {
    return visitor.visitProgram(this);
  }
}
