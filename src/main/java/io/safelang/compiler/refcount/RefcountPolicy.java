package io.safelang.compiler.refcount;

import java.util.Set;

/**
 * Decides which SAFE types the C backend counts references of, and which SAFE_KIND_* code goes into
 * the SAFEHeader of their values.
 */
public final class RefcountPolicy {

  /** SAFE_KIND_* constants as C expressions. */
  public static final String KIND_NONE = "0";

  public static final String KIND_LIST = "SAFE_KIND_LIST";
  public static final String KIND_MAP = "SAFE_KIND_MAP";
  public static final String KIND_BYTES = "SAFE_KIND_BYTES";
  public static final String KIND_TUPLE = "SAFE_KIND_TUPLE";
  public static final String KIND_OBJECT = "SAFE_KIND_OBJECT";
  public static final String KIND_ENUM = "SAFE_KIND_ENUM";
  public static final String KIND_CLOSURE = "SAFE_KIND_CLOSURE";
  public static final String KIND_STRING = "SAFE_KIND_STRING";
  public static final String KIND_SET = "SAFE_KIND_SET";

  private final Set<String> recursiveEnums;

  public RefcountPolicy(final Set<String> recursiveEnums) {
    this.recursiveEnums = recursiveEnums;
  }

  /**
   * True when a SAFE value of {@code type} lives on the refcounted heap — its storage is preceded
   * by a SAFEHeader and retain/release calls need to be emitted on assignment, scope exit, and
   * container insert/remove.
   */
  public boolean isHeap(final String type) {
    if (type == null) return false;
    if (type.startsWith("list<")
        || type.startsWith("map<")
        || type.startsWith("set<")
        || "bytes".equals(type)
        || "string".equals(type)
        // Closures are always boxed, so `fn<...>` values
        // are SAFEClosure* and need retain/release at scope/assignment.
        || type.startsWith("fn<")
        || "fn".equals(type)) {
      return true;
    }
    // Self-referencing enums are heap-boxed with SAFE_KIND_ENUM.
    return recursiveEnums.contains(type);
  }

  /**
   * Map a SAFE type name to the SAFE_KIND_* constant string used in SAFEHeader.kind. Returns {@link
   * #KIND_NONE} for scalar / value types.
   */
  public String kindOf(final String type) {
    if (type == null) return KIND_NONE;
    if (type.startsWith("list<")) return KIND_LIST;
    if (type.startsWith("map<")) return KIND_MAP;
    if (type.startsWith("set<")) return KIND_SET;
    if ("bytes".equals(type)) return KIND_BYTES;
    if ("string".equals(type)) return KIND_STRING;
    if (type.startsWith("tuple<")) return KIND_TUPLE;
    if (type.startsWith("fn<") || "fn".equals(type)) return KIND_CLOSURE;
    if (recursiveEnums.contains(type)) return KIND_ENUM;
    return KIND_NONE;
  }
}
