package io.safelang.compiler.wasm;

/**
 * How values and memory look on the WASM target. {@code safe_wasm_builtins.c} has the same rules.
 *
 * <p>A value is an i64. Its last four bits tell what it is:
 *
 * <ul>
 *   <li>0: an int of 60 bits, in the other bits
 *   <li>13: a uint of 60 bits
 *   <li>3, 4, 11 and 12: a float, whose bits are rotated left by four
 *   <li>1: the address of any other number, or {@link #VOID}
 *   <li>2: a boolean
 *   <li>the others: the address of a string, list, struct and so on
 * </ul>
 *
 * A number that fits into a value is never stored elsewhere, so ints with different bits are
 * different.
 */
public final class WasmRuntime {

  public static final int TAG_INT = 0;
  public static final int TAG_NUMBER = 1;
  public static final int TAG_BOOL = 2;

  /** Stands for all four tags of floats. */
  public static final int TAG_FLOAT = 3;

  public static final int TAG_LIST = 5;
  public static final int TAG_MAP = 6;
  public static final int TAG_SET = 7;
  public static final int TAG_STRING = 8;
  public static final int TAG_ENUM = 9;
  public static final int TAG_OBJECT = 10;
  public static final int TAG_UINT = 13;
  public static final int TAG_CLOSURE = 14;
  public static final int TAG_BYTES = 15;
  public static final int TAG_BITS = 4;
  public static final long TAG_MASK = 0xFL;

  public static final long VOID = TAG_NUMBER;
  public static final long FALSE = TAG_BOOL;
  public static final long TRUE = 1L << TAG_BITS | TAG_BOOL;

  /** Bit N is set if a value whose last bits are N refers to counted memory. */
  static final long COUNTED = 0xC7E2C7E2C7E2C7E2L;

  // The kinds of blocks, as in safe_refcount.h
  static final int KIND_OBJECT = 5;
  static final int KIND_ENUM = 6;
  static final int KIND_CLOSURE = 7;
  static final int KIND_STRING = 8;
  static final int KIND_INT = 11;
  static final int KIND_UINT = 12;
  static final int KIND_FLOAT = 13;

  // The memory that the compiled code shares with the runtime, which is SAFEShared there
  static final int DEPTH = 0x200000;
  static final int LIMIT = DEPTH + 4;

  /** Looks like an enum value of a type that no enum has. */
  static final int NONE = DEPTH + 8;

  private static final int NUMBERS = DEPTH + 16;

  /** Where the texts of the program start. */
  public static final int DATA_START = DEPTH + 256;

  static final long NAN = number(4);

  /** Offset of the fields of an enum value, after its type, variant and number of fields. */
  static final int VARIANT_FIELDS = 12;

  /** Offset of the fields of a struct, the captures of a closure and the elements of a list. */
  static final int FIELDS = 8;

  private WasmRuntime() {}

  /** The value of one of the numbers that always exist. */
  private static long number(final int index) {
    return address(NUMBERS + index * 16 + 8, TAG_NUMBER);
  }

  static long address(final int address, final int tag) {
    return (long) address << TAG_BITS | tag;
  }

  /** The tag of all values of a type, or -1 if its name does not decide that. */
  static int tag(final String type) {
    return switch (type) {
      case "int" -> TAG_INT;
      case "uint" -> TAG_UINT;
      case "float" -> TAG_FLOAT;
      case "boolean" -> TAG_BOOL;
      case "string" -> TAG_STRING;
      case "list", "tuple" -> TAG_LIST;
      case "map" -> TAG_MAP;
      case "set" -> TAG_SET;
      case "bytes" -> TAG_BYTES;
      default -> -1;
    };
  }

  /** The value of an int, or {@link #VOID} if it needs memory. */
  static long tagged(final long value) {
    final var word = value << TAG_BITS;
    return word >> TAG_BITS == value ? word : VOID;
  }

  /** The value of a float, or {@link #VOID} if it needs memory. */
  static long tagged(final double value) {
    final var bits = Double.doubleToRawLongBits(value);
    final var word = Long.rotateLeft(bits, TAG_BITS);
    if ((word + 1 & 6) == 4) return word;
    if (value == 0) return number(bits == 0 ? 0 : 1);
    if (Double.isNaN(value)) return NAN;
    return Double.isInfinite(value) ? number(value > 0 ? 2 : 3) : VOID;
  }
}
