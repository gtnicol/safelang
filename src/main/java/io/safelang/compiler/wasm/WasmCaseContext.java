package io.safelang.compiler.wasm;

import io.safelang.ast.ASTNode;
import io.safelang.ast.CaseExpressionNode;
import io.safelang.ast.EnumPatternNode;
import io.safelang.ast.LiteralNode;

/** What {@link WasmCaseCompiler} needs from {@link WasmCompiler}. */
interface WasmCaseContext {

  /** Leave 1 on the stack if the condition {@code node} holds, otherwise 0. */
  void test(ASTNode node);

  /** The value of a literal. */
  long literal(LiteralNode node);

  /** The variant that the analyzer found for a pattern, or null. */
  TypeRegistry.Variant variant(EnumPatternNode pattern);

  /** Emit what happens if no branch of {@code node} matches, which leaves a value. */
  void unmatched(CaseExpressionNode node);

  void push();

  void pop();

  /**
   * Bind {@code name} to the value on the stack, which stays with the case subject. When the arm
   * writes to the variable it gets a reference of its own until {@link #pop}.
   */
  void bind(String name, SymbolKey type, WasmTyped declared, boolean written);
}
