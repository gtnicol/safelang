package io.safelang.compiler.c;

import io.safelang.ast.ASTNode;
import io.safelang.ast.FunctionCallNode;
import io.safelang.ast.FunctionDeclarationNode;
import java.util.Map;

interface CFormatContext {

  String infer(ASTNode node);

  /** True when {@code call} runs the function held by a variable. */
  boolean closure(FunctionCallNode call);

  boolean stringlike(ASTNode node);

  Map<String, String> variables();

  FunctionDeclarationNode function(String name);
}
