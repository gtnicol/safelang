package io.safelang.compiler.wasm;

import io.safelang.ast.ASTNode;

/** What {@link WasmBinaryEmitter} needs from {@link WasmCompiler}. */
interface WasmBinaryContext {

  /** The function that gets the instructions. */
  WasmFunction current();

  /** Evaluate {@code node} into a local. */
  WasmOperand operand(ASTNode node, ASTNode... later);

  /** Release an operand after its use. */
  void discard(WasmOperand operand);

  /** Leave the value of {@code node} on the stack, with a reference for the code that uses it. */
  void own(ASTNode node);

  /** Leave 1 on the stack if the condition {@code node} holds, otherwise 0. */
  void test(ASTNode node);

  /** The type of {@code node}, or null if it is not known. */
  String kind(ASTNode node);
}
