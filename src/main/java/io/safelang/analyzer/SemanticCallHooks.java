package io.safelang.analyzer;

import io.safelang.ast.ASTNode;
import io.safelang.ast.FunctionDeclarationNode;

interface SemanticCallHooks {

  FunctionDeclarationNode current();

  void analyze(ASTNode node);

  void error(String message, ASTNode node);

  void use(String name);

  TypeEnvironment scope();

  boolean module();

  boolean strict();

  /** Reject the use of {@code function} if strict mode is on and it is nondeterministic. */
  void deterministic(FunctionDeclarationNode function, String module, ASTNode node);

  void open();

  void close();
}
