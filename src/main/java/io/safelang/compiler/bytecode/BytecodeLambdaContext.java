package io.safelang.compiler.bytecode;

import io.safelang.ast.ASTNode;
import io.safelang.ast.FunctionCallNode;
import io.safelang.bytecode.*;
import java.util.Map;

interface BytecodeLambdaContext {

  Map<String, Integer> slots();

  /** True when {@code call} runs the function held by a variable. */
  boolean closure(FunctionCallNode call);

  /** Slots needed by the function being compiled so far. */
  int locals();

  String next();

  int add(String name);

  /** The index of the name under which the VM keeps the global variable {@code name}. */
  int global(String name);

  int reserve();

  void register(String name, int position);

  void push();

  void pop();

  BytecodeChunk chunk();

  int allocate(String name);

  void compile(ASTNode node);

  void define(int position, FunctionDefinition definition);
}
