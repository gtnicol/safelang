package io.safelang.compiler.bytecode;

import io.safelang.ast.ASTNode;
import io.safelang.ast.CaseExpressionNode;
import io.safelang.ast.EnumPatternNode;
import io.safelang.bytecode.*;
import java.util.Map;

interface BytecodeCaseContext {

  BytecodeChunk chunk();

  Map<String, Integer> slots();

  BytecodeModule module();

  int allocate(String name);

  /** True if the program must stop when no branch matches. */
  boolean isPartial(CaseExpressionNode node);

  /** The enum of a pattern, or null if there is none. */
  EnumInfo owner(EnumPatternNode pattern);

  void compile(ASTNode node);
}
