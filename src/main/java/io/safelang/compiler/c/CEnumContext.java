package io.safelang.compiler.c;

import java.util.Set;

/**
 * Minimal context exposed to {@link CEnumGenerator} so it can read the recursive-enum set and
 * translate field types via {@link CTypeMapper}.
 */
interface CEnumContext {

  /** The enums that are pointers, see {@link CLayout}. */
  Set<String> recursive();

  /** Translate a SAFE type string to its C type. */
  String translate(String type);

  /**
   * True when the type is a heap-RC kind (list/map/set/bytes/recursive enum). Used by the enum
   * dispose generator to decide which fields of each variant need a safe_release at teardown.
   */
  boolean isHeapRc(String type);
}
