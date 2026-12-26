package io.safelang.compiler.wasm;

import io.safelang.ast.ASTNode;
import io.safelang.ast.FieldAccessNode;
import io.safelang.ast.TypeNode;
import java.util.List;

interface WasmObjectContext {

  /**
   * Compile the given node into the active WASM function and return the nominal type of the value
   * it left on the stack (or {@code null} if the value has no static nominal type — e.g. a
   * primitive int, list, or void).
   */
  SymbolKey compile(ASTNode node);

  /** Like {@link #compile}, but the value left on the stack is an owning reference. */
  SymbolKey own(ASTNode node);

  /** The type that the analyzer noted for a field behind a type parameter, or null. */
  List<TypeNode> read(FieldAccessNode node);

  int local(String name);

  SymbolKey value(String name);
}
