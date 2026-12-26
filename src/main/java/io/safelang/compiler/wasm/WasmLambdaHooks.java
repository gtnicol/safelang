package io.safelang.compiler.wasm;

import io.safelang.ast.FunctionCallNode;
import io.safelang.ast.LambdaNode;

interface WasmLambdaHooks {

  int local(String name);

  boolean global(String name);

  /** True when {@code call} runs the function held by a variable. */
  boolean closure(FunctionCallNode call);

  SymbolKey value(String name);

  void schedule(String name, LambdaNode node, int index);
}
