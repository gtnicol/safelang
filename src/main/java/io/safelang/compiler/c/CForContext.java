package io.safelang.compiler.c;

import io.safelang.ast.ASTNode;
import java.util.Map;

/**
 * Context exposed to {@link CForCompiler} so it can compile the iterable expression and the loop
 * body, query SAFE type information, and bind the loop variable into the surrounding scope's
 * variable map.
 */
interface CForContext {

  /** Recursively compile an AST node back through the top-level visitor. */
  String emit(ASTNode node);

  /** Mangle a user-supplied identifier to avoid collision with C reserved words. */
  String user(String name);

  /** Best-effort SAFE type inference. */
  String infer(ASTNode node);

  /** Translate a SAFE type to its C type (delegates to {@link CTypeMapper}). */
  String translate(String type);

  /** {@code map<K, V>} → key type {@code K}. */
  String keyed(String type);

  /**
   * Local variable type map for the current frame. The for-compiler binds the loop variable here so
   * subsequent statements in the body can resolve it.
   */
  Map<String, String> variables();

  /** Append the current indent prefix to {@code builder}. */
  void indent(StringBuilder builder);

  /** Increment the visitor's indent level (for nested blocks). */
  void indentInc();

  /** Decrement the visitor's indent level. */
  void indentDec();
}
