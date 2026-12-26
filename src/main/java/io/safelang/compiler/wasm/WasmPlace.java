package io.safelang.compiler.wasm;

/** A struct field that code may write: a local with the struct's address, and an offset into it. */
record WasmPlace(int pointer, int offset, SymbolKey type) {}
