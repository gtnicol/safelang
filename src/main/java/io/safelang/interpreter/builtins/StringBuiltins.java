package io.safelang.interpreter.builtins;

import io.safelang.interpreter.InterpreterException;
import io.safelang.runtime.BuiltinExecutors;
import io.safelang.runtime.PersistentList;
import io.safelang.runtime.Regex;
import io.safelang.runtime.SAFEValue;
import io.safelang.runtime.Size;
import io.safelang.runtime.Text;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

public final class StringBuiltins {

  // Compiled patterns are reused across calls (they were recompiled every invocation before).
  private static final Map<String, Regex> PATTERNS =
      Collections.synchronizedMap(
          new LinkedHashMap<>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(final Map.Entry<String, Regex> eldest) {
              return size() > 256;
            }
          });

  private StringBuiltins() {}

  /** The pattern in the second argument. */
  private static Regex pattern(final List<SAFEValue> args) {
    return PATTERNS.computeIfAbsent(args.get(1).asString(), Regex::new);
  }

  public static void register(final BuiltinExecutors executors) {
    executors.register(
        "substring",
        args -> {
          final var source = SAFEValue.text(args.getFirst());
          final var start = args.get(1).asInt();
          final var end = args.get(2).asInt();
          if (start < 0 || end < start || end > source.size()) {
            throw new InterpreterException(
                "substring: index out of bounds (start="
                    + start
                    + ", end="
                    + end
                    + ", length="
                    + source.size()
                    + ")");
          }
          return source.part((int) start, (int) end);
        });

    executors.register(
        "indexOf",
        args -> {
          final var source = SAFEValue.text(args.getFirst());
          return SAFEValue.ofInt(source.find(args.get(1).asString()));
        });

    executors.register(
        "charAt",
        args -> {
          final var source = SAFEValue.text(args.getFirst());
          final var position = args.get(1).asInt();
          if (position < 0 || position >= source.size()) {
            throw new InterpreterException(
                "charAt: index out of bounds (" + position + ", length=" + source.size() + ")");
          }
          return source.part((int) position, (int) position + 1);
        });

    executors.register(
        "split",
        args -> {
          final var source = args.getFirst().asString();
          final var delimiter = args.get(1).asString();
          if (delimiter.isEmpty()) {
            // Every character, and the empty text after the last one.
            final var characters = SAFEValue.text(args.getFirst()).characters();
            characters.add(SAFEValue.ofString(""));
            return SAFEValue.ofList(characters);
          }
          final var parts = source.split(Pattern.quote(delimiter), -1);
          final List<SAFEValue> result = new ArrayList<>();
          for (final var part : parts) {
            result.add(SAFEValue.ofString(part));
          }
          return SAFEValue.ofList(result);
        });

    executors.register("trim", args -> SAFEValue.ofString(args.getFirst().asString().trim()));

    executors.register(
        "upper", args -> SAFEValue.ofString(args.getFirst().asString().toUpperCase(Locale.ROOT)));

    // Each character by itself: Java has a special rule for a sigma at the end of a word.
    executors.register(
        "lower",
        args ->
            SAFEValue.ofString(
                args.getFirst().asString().replace('\u03A3', '\u03C3').toLowerCase(Locale.ROOT)));

    executors.register(
        "replace",
        args -> {
          final var source = args.getFirst().asString();
          final var target = args.get(1).asString();
          final var replacement = args.get(2).asString();
          return SAFEValue.ofString(replace(source, target, replacement));
        });

    executors.register(
        "starts",
        args -> SAFEValue.ofBoolean(args.getFirst().asString().startsWith(args.get(1).asString())));

    executors.register(
        "ends",
        args -> SAFEValue.ofBoolean(args.getFirst().asString().endsWith(args.get(1).asString())));

    executors.register(
        "join",
        args -> {
          final var list = args.getFirst().asList();
          final var delimiter = args.get(1).asString();
          final var builder = new Text();
          for (int i = 0; i < list.size(); i++) {
            if (i > 0) builder.append(delimiter);
            builder.append(list.get(i).asString());
          }
          return SAFEValue.ofString(builder.toString());
        });

    executors.register(
        "chars",
        args -> {
          return SAFEValue.ofList(SAFEValue.text(args.getFirst()).characters());
        });

    // B4 — Regex
    executors.register(
        "matches",
        args -> {
          final var search = pattern(args).new Search(args.getFirst().asString(), false);
          return SAFEValue.ofBoolean(search.find(0) != null);
        });

    executors.register(
        "findall",
        args -> {
          final var text = args.getFirst().asString();
          final var search = pattern(args).new Search(text, false);
          PersistentList<SAFEValue> results = PersistentList.empty(); // it checks the limit
          for (var match = search.step(); match != null; match = search.step()) {
            results = results.append(SAFEValue.ofString(text.substring(match[0], match[1])));
          }
          return SAFEValue.ofList(results);
        });

    executors.register(
        "replaceall",
        args -> {
          final var text = args.getFirst().asString();
          final var builder = new Text();
          var end = 0;
          final var search = pattern(args).new Search(text, true);
          for (var match = search.step(); match != null; match = search.step()) {
            builder.append(text.substring(end, match[0]));
            expand(builder, args.get(2).asString(), text, match);
            end = match[1];
          }
          return SAFEValue.ofString(builder.append(text.substring(end)).toString());
        });
  }

  /**
   * Adds the replacement of one match: $1 is the first group, and a backslash makes the next
   * character plain.
   */
  private static void expand(
      final Text builder, final String replacement, final String text, final int[] match) {
    final var groups = match.length / 2 - 1;
    for (int i = 0; i < replacement.length(); i++) {
      final var letter = replacement.charAt(i);
      if (letter == '\\') {
        if (++i == replacement.length()) {
          throw new InterpreterException("character to be escaped is missing");
        }
        builder.append(replacement.substring(i, i + 1));
      } else if (letter == '$') {
        if (++i == replacement.length()) {
          throw new InterpreterException("Illegal group reference: group index is missing");
        }
        var group = digit(replacement, i);
        if (group < 0) throw new InterpreterException("Illegal group reference");
        if (group > groups) throw new InterpreterException("No group " + group);
        // More digits belong to the number as long as there is such a group.
        while (digit(replacement, i + 1) >= 0 && group * 10 + digit(replacement, i + 1) <= groups) {
          group = group * 10 + digit(replacement, ++i);
        }
        if (match[2 * group] >= 0) {
          builder.append(text.substring(match[2 * group], match[2 * group + 1]));
        }
      } else {
        builder.append(replacement.substring(i, i + 1));
      }
    }
  }

  private static int digit(final String text, final int index) {
    final var letter = index < text.length() ? text.charAt(index) : ' ';
    return letter >= '0' && letter <= '9' ? letter - '0' : -1;
  }

  /** Calculates the size first, since the result can be far too long. */
  private static String replace(
      final String source, final String target, final String replacement) {
    final var growth = (long) replacement.length() - target.length();
    if (growth > 0) {
      var count = target.isEmpty() ? source.codePointCount(0, source.length()) + 1L : 0;
      if (!target.isEmpty()) {
        for (int i = source.indexOf(target); i >= 0; i = source.indexOf(target, i)) {
          count++;
          i += target.length();
        }
      }
      Size.check("string", source.length() + count * growth);
    }
    if (target.isEmpty()) {
      // Before every character and at the end. Java would also take emojis apart.
      final var builder = new StringBuilder(replacement);
      source.codePoints().forEach(point -> builder.appendCodePoint(point).append(replacement));
      return builder.toString();
    }
    return source.replace(target, replacement);
  }
}
