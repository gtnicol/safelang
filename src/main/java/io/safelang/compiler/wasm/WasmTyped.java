package io.safelang.compiler.wasm;

import io.safelang.ast.TypeNode;

/** A type as written in {@code module}, which decides what its names refer to. */
record WasmTyped(String module, TypeNode type) {

  /** The type of element {@code position} of a list, set, map or tuple type, or null. */
  WasmTyped parameter(final int position) {
    return position < type.parameters().size()
        ? new WasmTyped(module, type.parameters().get(position))
        : null;
  }
}
