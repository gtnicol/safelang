package io.safelang.compiler.c;

/**
 * Wraps and unwraps SAFE values for the C tagged-union {@code SAFEValue} representation. The
 * mapping from SAFE type to union field:
 *
 * <pre>
 *   int / boolean / unknown → .int_val
 *   uint                    → .uint_val
 *   float                   → .float_val
 *   string                  → .string_val
 *   bytes / list / map / set / struct → .ptr_val
 * </pre>
 *
 * <p>Structs, tuples, enums and generic values are stored behind a pointer to a counted block.
 * Lists/maps/sets are stored as opaque pointers; the unwrap cast reapplies the SAFE-to-C type
 * translation.
 */
final class CBoxing {

  private final CBoxingContext context;
  private final COwnership ownership;

  CBoxing(final CBoxingContext context, final COwnership ownership) {
    this.context = context;
    this.ownership = ownership;
  }

  /**
   * Build the {@code SAFEValue} initializer that boxes {@code code} interpreted as {@code type}.
   */
  String wrap(final String code, final String type) {
    if (type == null) return "(SAFEValue){.int_val = " + code + "}";
    return switch (type) {
      case "float" -> "(SAFEValue){.float_val = " + code + "}";
      case "string" -> "(SAFEValue){.string_val = " + code + "}";
      case "boolean" -> "(SAFEValue){.bool_val = " + code + "}";
      case "uint" -> "(SAFEValue){.uint_val = " + code + "}";
      case "bytes" -> "(SAFEValue){.ptr_val = " + code + "}";
      default -> wrapDefault(code, type);
    };
  }

  /** Inverse of {@link #wrap}: extract the typed value from the {@code SAFEValue} expression. */
  String unwrap(final String code, final String type) {
    if (type == null) return code + ".int_val";
    return switch (type) {
      case "float" -> code + ".float_val";
      case "string" -> code + ".string_val";
      case "boolean" -> code + ".bool_val";
      case "uint" -> code + ".uint_val";
      case "bytes" -> "(SAFEBytes*)" + code + ".ptr_val";
      default -> unwrapDefault(code, type);
    };
  }

  private String wrapDefault(final String code, final String type) {
    if (type.startsWith("list") || type.startsWith("map") || type.startsWith("set")) {
      return "(SAFEValue){.ptr_val = " + code + "}";
    }
    if (ownership.isBoxed(type) || context.isHeap(type)) {
      return "(SAFEValue){.ptr_val = " + ownership.pack(code, type) + "}";
    }
    return "(SAFEValue){.int_val = " + code + "}";
  }

  private String unwrapDefault(final String code, final String type) {
    if (type.startsWith("list") || type.startsWith("map") || type.startsWith("set")) {
      return "(" + context.translate(type) + ")" + code + ".ptr_val";
    }
    if (ownership.isBoxed(type) || context.isHeap(type)) {
      return ownership.unpack(code + ".ptr_val", type);
    }
    return code + ".int_val";
  }
}
