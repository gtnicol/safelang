package io.safelang.compiler.wasm;

/**
 * A value in a local.
 *
 * @param kind its type, or null if that is not known
 * @param owned true if the value has a reference that must be released after its use
 */
record WasmOperand(int slot, String kind, boolean owned) {

  boolean is(final String type) {
    return type.equals(kind);
  }

  /** True if the value never refers to memory. */
  static boolean isPlain(final String kind) {
    return "boolean".equals(kind) || "void".equals(kind);
  }

  static boolean isNumber(final String kind) {
    return "int".equals(kind) || "uint".equals(kind) || "float".equals(kind);
  }
}
