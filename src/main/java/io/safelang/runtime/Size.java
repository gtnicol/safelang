package io.safelang.runtime;

import io.safelang.SAFEException;

/** Checks the size of a string (in UTF-8) or a bytes value against {@link Limits#size}. */
public final class Size {

  private Size() {}

  /** Refuses a size. For a string, a number of characters can be used, as each has a byte. */
  public static void check(final String kind, final long size) {
    if (size <= Limits.SMALL_SIZE) return;
    final var maximum = Limits.current().size();
    if (size > maximum) {
      throw new SAFEException(kind + " size exceeds maximum of " + maximum + " bytes");
    }
  }

  static void check(final String value) {
    // A character has at most three bytes, so only long strings are counted.
    if (value.length() <= Limits.SMALL_SIZE / 3) return;
    if (value.length() <= Limits.current().size() / 3) return;
    check("string", bytes(value));
  }

  /** The size of {@code value} in UTF-8. */
  public static long bytes(final CharSequence value) {
    long size = 0;
    for (int i = 0; i < value.length(); i++) {
      final var character = value.charAt(i);
      // The two halves of a character above U+FFFF have four bytes together.
      size += character < 0x80 ? 1 : character < 0x800 || Character.isSurrogate(character) ? 2 : 3;
    }
    return size;
  }
}
