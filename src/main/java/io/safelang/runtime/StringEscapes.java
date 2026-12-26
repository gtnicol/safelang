package io.safelang.runtime;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * String escape/unescape helpers shared between the C backend and the bytecode {@code .safea} text
 * format. Each format covers a different vocabulary:
 *
 * <ul>
 *   <li>{@link #cString} escapes the eight characters that need quoting inside a C string literal.
 *   <li>{@link #assembly} escapes quotes, backslashes and control characters inside a {@code
 *       .safea} string literal.
 *   <li>{@link #unassembly} reverses {@link #assembly} for the bytecode assembler.
 * </ul>
 *
 * <p>The richer escape language used by SAFE source itself (octal, hex {@code \xHH}, 4- and 8-digit
 * unicode escapes, plus {@code \a}, {@code \b}, {@code \f}, {@code \v}, {@code \?}, etc.) lives in
 * {@code parser/ASTBuilder.unescape} where it is entangled with string interpolation parsing — that
 * one is intentionally not consolidated here.
 */
public final class StringEscapes {

  private static final Pattern ESCAPE = Pattern.compile("\\\\([nt\"\\\\]|u[0-9a-fA-F]{4})");

  private StringEscapes() {}

  /** Escape a string for emission inside a C double-quoted literal. */
  public static String cString(final String value) {
    return value
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", "\\n")
        .replace("\r", "\\r")
        .replace("\t", "\\t")
        .replace("\0", "\\000")
        .replace("\b", "\\b")
        .replace("\f", "\\f");
  }

  /**
   * Escape a string for emission inside a {@code .safea} double-quoted literal. The text format is
   * read line by line, so every control character and line separator is escaped.
   */
  public static String assembly(final String value) {
    final var builder = new StringBuilder();
    for (int i = 0; i < value.length(); i++) {
      final var character = value.charAt(i);
      switch (character) {
        case '\\' -> builder.append("\\\\");
        case '"' -> builder.append("\\\"");
        case '\n' -> builder.append("\\n");
        case '\t' -> builder.append("\\t");
        default -> {
          final var line = character == 0x2028 || character == 0x2029;
          if (line || Character.isISOControl(character)) {
            builder.append(String.format("\\u%04x", (int) character));
          } else {
            builder.append(character);
          }
        }
      }
    }
    return builder.toString();
  }

  /**
   * Reverse {@link #assembly}: strip surrounding quotes if present and decode the escape sequences.
   * A backslash before any other character stays as it is.
   */
  public static String unassembly(final String value) {
    var stripped = value;
    if (stripped.length() > 1 && stripped.startsWith("\"") && stripped.endsWith("\"")) {
      stripped = stripped.substring(1, stripped.length() - 1);
    }
    return ESCAPE
        .matcher(stripped)
        .replaceAll(
            match ->
                Matcher.quoteReplacement(
                    switch (match.group(1).charAt(0)) {
                      case 'n' -> "\n";
                      case 't' -> "\t";
                      case 'u' ->
                          String.valueOf((char) Integer.parseInt(match.group(1).substring(1), 16));
                      default -> match.group(1);
                    }));
  }
}
