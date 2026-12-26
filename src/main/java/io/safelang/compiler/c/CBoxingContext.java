package io.safelang.compiler.c;

/**
 * Read-only state {@link CBoxing} needs to translate a SAFE type name into the matching field of
 * the C {@code SAFEValue} tagged union.
 */
interface CBoxingContext {

  /** Map a SAFE type name (e.g. {@code "list<int>"}) to its concrete C type. */
  String translate(String type);

  /** True for values that are pointers to a counted block. */
  boolean isHeap(String type);
}
