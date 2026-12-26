package io.safelang.runtime;

import java.lang.Character.UnicodeScript;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntConsumer;
import java.util.function.IntPredicate;

/**
 * The Unicode categories, scripts and other cases of characters, for {@link Regex}. {@code
 * scripts/UnicodeTables.java} writes the same for C and Wasm to {@code safe_unicode.h}.
 */
public final class Alphabet {

  /** The names of the types of {@link Character#getType}, by number. */
  private static final List<String> CATEGORIES =
      List.of(
          "Cn", "Lu", "Ll", "Lt", "Lm", "Lo", "Mn", "Me", "Mc", "Nd", "Nl", "No", "Zs", "Zl", "Zp",
          "Cc", "Cf", "", "Co", "Cs", "Pd", "Ps", "Pe", "Pc", "Po", "Sm", "Sc", "Sk", "So", "Pi",
          "Pf");

  private static final Map<String, int[]> KNOWN = new ConcurrentHashMap<>();

  private Alphabet() {}

  /** The name of a category, such as {@code Lu}. */
  public static String category(final int point) {
    return CATEGORIES.get(Character.getType(point));
  }

  /** The name of a script as in Unicode, such as {@code Old_Italic}. */
  public static String script(final int point) {
    return name(UnicodeScript.of(point));
  }

  private static String name(final UnicodeScript script) {
    if (script == UnicodeScript.SIGNWRITING) return "SignWriting";
    final var name = new StringBuilder(script.name());
    for (int i = 1; i < name.length(); i++) {
      if (name.charAt(i - 1) != '_') name.setCharAt(i, Character.toLowerCase(name.charAt(i)));
    }
    return name.toString();
  }

  /**
   * The first and last characters of the ranges of a category (such as L or Lu), a script, or Any.
   * Returns null for another name.
   */
  static int[] spans(final String name) {
    final var known = KNOWN.get(name);
    if (known != null) return known;
    final IntPredicate test;
    if (name.equals("Any")) {
      test = point -> true;
    } else if (!name.equals("Cn")
        && !name.isEmpty()
        && CATEGORIES.stream().anyMatch(category -> category.startsWith(name))) {
      test = point -> !category(point).equals("Cn") && category(point).startsWith(name);
    } else {
      UnicodeScript found = null;
      for (final var script : UnicodeScript.values()) {
        if (script != UnicodeScript.UNKNOWN && name(script).equals(name)) found = script;
      }
      if (found == null) return null;
      final var script = found;
      test = point -> UnicodeScript.of(point) == script;
    }
    final var result = new ArrayList<Integer>();
    for (int point = 0; point <= Character.MAX_CODE_POINT; point++) {
      if (!test.test(point)) continue;
      if (!result.isEmpty() && result.getLast() == point - 1) result.set(result.size() - 1, point);
      else result.addAll(List.of(point, point));
    }
    final var spans = result.stream().mapToInt(Integer::intValue).toArray();
    KNOWN.put(name, spans);
    return spans;
  }

  /**
   * For each character that has other cases, the next one: following them leads back to the start.
   */
  public static Map<Integer, Integer> cases() {
    final var groups = new HashMap<Integer, ArrayList<Integer>>();
    for (int point = 0; point < 0x20000; point++) {
      if (point == 0x130 || point == 0x131) continue; // only in Turkish
      final var key = Character.toLowerCase(Character.toUpperCase(point));
      groups.computeIfAbsent(key, ignored -> new ArrayList<>()).add(point);
    }
    final var result = new HashMap<Integer, Integer>();
    for (final var group : groups.values()) {
      for (int i = 0; group.size() > 1 && i < group.size(); i++) {
        result.put(group.get(i), group.get((i + 1) % group.size()));
      }
    }
    return result;
  }

  private static final class Cases {
    static final Map<Integer, Integer> NEXT = cases();
    static final int[] POINTS = NEXT.keySet().stream().mapToInt(Integer::intValue).toArray();
  }

  /** Gives {@code target} the other cases of the characters from {@code low} to {@code high}. */
  static void folds(final int low, final int high, final IntConsumer target) {
    if (low == high) {
      follow(low, target);
      return;
    }
    for (final var point : Cases.POINTS) if (point >= low && point <= high) follow(point, target);
  }

  private static void follow(final int start, final IntConsumer target) {
    for (var point = Cases.NEXT.get(start);
        point != null && point != start;
        point = Cases.NEXT.get(point)) {
      target.accept(point);
    }
  }
}
