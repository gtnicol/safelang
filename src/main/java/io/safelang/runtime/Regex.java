package io.safelang.runtime;

import io.safelang.interpreter.InterpreterException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Regular expressions with the syntax and the rules of RE2: the leftmost match, the first
 * alternative that fits, and a time that grows with the text only. {@code safe_regex.h} is the same
 * program in C, so a change here needs one there. {@code RegexTests} compares them.
 *
 * <p>The parser writes steps with relative jumps, so that a repeated part is copied as it is. All
 * threads of a search move through the text together, in the order of their priority.
 */
public final class Regex {

  private static final int FOLD = 1;
  private static final int LINES = 2;
  private static final int DOT = 4;
  private static final int UNGREEDY = 8;

  private static final int REPEATS = 1000;
  private static final int DEPTH = 200;
  private static final int SIZE = 20_000;
  private static final int SPANS = 100_000;
  private static final int PLACES = 4_000_000;

  /** What a step does. SPLIT and JUMP have relative targets. */
  private enum Kind {
    RANGE,
    CLASS,
    SPLIT,
    JUMP,
    SAVE,
    TEXT_START,
    TEXT_END,
    LINE_START,
    LINE_END,
    WORD,
    NO_WORD,
    MATCH
  }

  private record Step(Kind kind, int first, int second) {}

  /** The characters from {@code low} to {@code high}. */
  private record Span(int low, int high) {}

  /** What the parser knows about a part: can it be empty, and how often is its inside repeated? */
  private record Part(boolean empty, int load) {}

  private static final Part NOTHING = new Part(true, 1);
  private static final Part CHARACTER = new Part(false, 1);

  private final String pattern;
  private final ArrayList<Step> steps = new ArrayList<>();
  private final ArrayList<Span> spans = new ArrayList<>();
  private int position;
  private int flags;
  private int groups;
  private int depth;

  public Regex(final String pattern) {
    this.pattern = pattern;
    alternatives();
    if (position < pattern.length()) throw invalid("unexpected )", pattern);
    add(Kind.MATCH, 0, 0);
    if ((long) steps.size() * (groups + 1) > PLACES) throw invalid("pattern too large", pattern);
  }

  private static InterpreterException invalid(final String problem, final String part) {
    return new InterpreterException("Invalid regex pattern: " + problem + ": " + part);
  }

  // ---- Parser ----

  private boolean more() {
    return position < pattern.length();
  }

  private boolean at(final String text) {
    return pattern.startsWith(text, position);
  }

  private boolean take(final String text) {
    if (!at(text)) return false;
    position += text.length();
    return true;
  }

  private int next() {
    final var point = pattern.codePointAt(position);
    position += Character.charCount(point);
    return point;
  }

  private String since(final int start) {
    return pattern.substring(start, position);
  }

  private void check(final int size) {
    if (size > SIZE) throw invalid("pattern too large", pattern);
  }

  private void add(final Kind kind, final int first, final int second) {
    check(steps.size() + 1);
    steps.add(new Step(kind, first, second));
  }

  private void insert(final int place, final Kind kind, final int first, final int second) {
    check(steps.size() + 1);
    steps.add(place, new Step(kind, first, second));
  }

  private Part alternatives() {
    final var jumps = new ArrayList<Integer>();
    var empty = false;
    var load = 1;
    while (true) {
      final var start = steps.size();
      final var part = sequence();
      empty |= part.empty();
      load = Math.max(load, part.load());
      if (!take("|")) break;
      insert(start, Kind.SPLIT, 1, steps.size() + 2 - start);
      jumps.add(steps.size());
      add(Kind.JUMP, 0, 0);
    }
    for (final var jump : jumps) {
      steps.set(jump, new Step(Kind.JUMP, steps.size() - jump, 0));
    }
    return new Part(empty, load);
  }

  private Part sequence() {
    var empty = true; // of everything before the last part
    var load = 1;
    var last = NOTHING;
    var start = -1; // of the last part, which a repetition applies to
    var repetition = -1; // where the last one is in the pattern, if nothing follows it
    var quoted = false;
    while (more()) {
      final var begin = position;
      if (quoted) {
        if (take("\\E")) {
          quoted = false;
          continue;
        }
      } else {
        if (at("|") || at(")")) break;
        if (take("\\Q")) {
          quoted = true;
          repetition = -1;
          continue;
        }
        final var range = repeat();
        if (range != null) {
          final var greedy = !take("?");
          if (repetition >= 0) throw invalid("bad repetition operator", since(repetition));
          final var most = range.high();
          if (range.low() > REPEATS || most > REPEATS || (most >= 0 && most < range.low())) {
            throw invalid("invalid repetition size", since(begin));
          }
          if (start < 0) throw invalid("no argument for repetition operator", since(begin));
          last = repeat(start, last, range, greedy == ((flags & UNGREEDY) == 0), begin);
          repetition = begin;
          continue;
        }
        repetition = -1;
      }
      final var place = steps.size();
      final Part part;
      if (quoted) {
        literal(next());
        part = CHARACTER;
      } else {
        part = part();
        if (part == null) continue; // flags only
      }
      empty &= last.empty();
      load = Math.max(load, last.load());
      last = part;
      start = place;
    }
    return new Part(empty && last.empty(), Math.max(load, last.load()));
  }

  /** Reads a repetition: how often at least and at most, or -1 without a limit. */
  private Span repeat() {
    if (take("*")) return new Span(0, -1);
    if (take("+")) return new Span(1, -1);
    if (take("?")) return new Span(0, 1);
    final var start = position;
    if (take("{")) {
      final var low = number();
      if (low >= 0) {
        if (take("}")) return new Span(low, low);
        if (take(",")) {
          if (take("}")) return new Span(low, -1);
          final var high = number();
          if (high >= 0 && take("}")) return new Span(low, high);
        }
      }
    }
    position = start; // a brace without numbers is a character
    return null;
  }

  private int number() {
    final var start = position;
    var value = 0;
    while (more() && pattern.charAt(position) >= '0' && pattern.charAt(position) <= '9') {
      if (value >= 100_000_000) return -1;
      value = value * 10 + pattern.charAt(position++) - '0';
    }
    final var size = position - start;
    return size == 0 || (size > 1 && pattern.charAt(start) == '0') ? -1 : value;
  }

  /** Repeats the steps from {@code start}. */
  private Part repeat(
      final int start, final Part part, final Span range, final boolean greedy, final int begin) {
    final var least = range.low();
    final var most = range.high();
    // The operators *, + and ? do not count.
    final var counted = pattern.charAt(begin) == '{';
    final var factor = !counted ? 1 : most < 0 ? Math.max(least, 1) : most;
    if (most != 0 && part.load() * factor > REPEATS) {
      throw invalid("invalid repetition size", since(begin));
    }
    final var body = List.copyOf(steps.subList(start, steps.size()));
    final var size = body.size();
    steps.subList(start, steps.size()).clear();
    for (int i = 0; i < (most < 0 ? least - 1 : least); i++) copy(body);
    if (most < 0) {
      if (least == 0) {
        split(1, size + 2, greedy);
      }
      copy(body);
      // A body that can be empty needs (x+)?, or its empty match would come too early.
      if (least == 0 && !part.empty()) add(Kind.JUMP, -(size + 1), 0);
      else split(-size, 1, greedy);
    } else {
      for (int left = most - least; left > 0; left--) {
        split(1, left * (size + 1), greedy);
        copy(body);
      }
    }
    return new Part(part.empty() || least == 0, most == 0 ? 1 : part.load() * factor);
  }

  private void copy(final List<Step> body) {
    check(steps.size() + body.size());
    steps.addAll(body);
  }

  private void split(final int go, final int leave, final boolean greedy) {
    add(Kind.SPLIT, greedy ? go : leave, greedy ? leave : go);
  }

  /** One part of a sequence, or null if it only sets flags. */
  private Part part() {
    final var start = position;
    final var point = next();
    switch (point) {
      case '(' -> {
        return group(start);
      }
      case '[' -> characters(start);
      case '.' -> {
        if ((flags & DOT) != 0) add(Kind.RANGE, 0, Character.MAX_CODE_POINT);
        else add(List.of(new Span('\n', '\n')), true);
      }
      case '^' -> {
        add((flags & LINES) != 0 ? Kind.LINE_START : Kind.TEXT_START, 0, 0);
        return NOTHING;
      }
      case '$' -> {
        add((flags & LINES) != 0 ? Kind.LINE_END : Kind.TEXT_END, 0, 0);
        return NOTHING;
      }
      case '\\' -> {
        final var kind =
            take("b")
                ? Kind.WORD
                : take("B")
                    ? Kind.NO_WORD
                    : take("A") ? Kind.TEXT_START : take("z") ? Kind.TEXT_END : null;
        if (kind != null) {
          add(kind, 0, 0);
          return NOTHING;
        }
        position = start;
        final var set = new ArrayList<Span>();
        if (named(set)) add(set, false);
        else literal(escape());
      }
      default -> literal(point);
    }
    return CHARACTER;
  }

  private Part group(final int start) {
    final var outer = flags;
    var number = 0;
    if (take("?")) {
      final var left = pattern.length() - position;
      if ((at("P<") && left > 2) || (at("<") && left > 1 && !at("<=") && !at("<!"))) {
        take("P");
        name(start);
        number = ++groups;
      } else if (take("<=") || take("<!")) {
        throw invalid("invalid perl operator", since(start));
      } else if (flags(start)) {
        return null;
      }
    } else {
      number = ++groups;
    }
    if (++depth > DEPTH) throw invalid("expression nests too deeply", pattern);
    if (number > 0) add(Kind.SAVE, 2 * number, 0);
    final var part = alternatives();
    if (!take(")")) throw invalid("missing )", pattern);
    if (number > 0) add(Kind.SAVE, 2 * number + 1, 0);
    depth--;
    flags = outer;
    return part;
  }

  /** Reads the name of a group, from its opening bracket. */
  private void name(final int start) {
    final var begin = ++position;
    while (more() && word(pattern.charAt(position))) position++;
    final var name = since(begin);
    if (name.isEmpty() || !take(">")) {
      final var end = pattern.indexOf('>', begin);
      position = end < 0 ? pattern.length() : end + 1;
      throw invalid("invalid named capture group", since(start));
    }
  }

  /** Reads flags. Returns true if they are for the rest of the group, and not for a part of it. */
  private boolean flags(final int start) {
    var result = flags;
    var remove = false;
    var some = false;
    while (more()) {
      final var letter = next();
      final var flag =
          switch (letter) {
            case 'i' -> FOLD;
            case 'm' -> LINES;
            case 's' -> DOT;
            case 'U' -> UNGREEDY;
            default -> 0;
          };
      if (flag != 0) {
        some = true;
        result = remove ? result & ~flag : result | flag;
      } else if (letter == '-' && !remove) {
        remove = true;
        some = false;
      } else if ((letter == ':' || letter == ')') && (some || !remove)) {
        flags = result;
        return letter == ')';
      } else {
        break;
      }
    }
    throw invalid("invalid perl operator", since(start));
  }

  /** Reads a character after a backslash. */
  private int escape() {
    final var start = position++;
    if (!more()) throw new InterpreterException("Invalid regex pattern: trailing \\");
    final var letter = next();
    switch (letter) {
      case 'a' -> {
        return 7;
      }
      case 'f' -> {
        return '\f';
      }
      case 'n' -> {
        return '\n';
      }
      case 'r' -> {
        return '\r';
      }
      case 't' -> {
        return '\t';
      }
      case 'v' -> {
        return 11;
      }
      case 'x' -> {
        if (take("{")) {
          var value = 0;
          for (int size = 0; more(); size++) {
            final var digit = hex(next());
            if (digit < 0) {
              if (size > 0 && pattern.charAt(position - 1) == '}') return value;
              break;
            }
            value = value * 16 + digit;
            if (value > Character.MAX_CODE_POINT) break;
          }
        } else if (more()) {
          final var high = hex(next());
          final var low = more() ? hex(next()) : -1;
          if (high >= 0 && low >= 0) return high * 16 + low;
        }
      }
      default -> {
        final var octal = letter >= '0' && letter <= '7';
        // A digit other than 0 by itself would refer to a group, which RE2 does not have.
        if (letter == '0' || (octal && more() && digit(pattern.charAt(position)))) {
          var value = letter - '0';
          for (int i = 0; i < 2 && more() && digit(pattern.charAt(position)); i++) {
            value = value * 8 + pattern.charAt(position++) - '0';
          }
          return value;
        }
        if (letter < 0x80 && (letter == '_' || !word((char) letter))) return letter;
      }
    }
    throw invalid("invalid escape sequence", since(start));
  }

  private static int hex(final int point) {
    return point < 0x80 ? Character.digit(point, 16) : -1;
  }

  private static boolean digit(final char letter) {
    return letter >= '0' && letter <= '7';
  }

  private static boolean word(final int point) {
    return (point >= 'a' && point <= 'z')
        || (point >= 'A' && point <= 'Z')
        || (point >= '0' && point <= '9')
        || point == '_';
  }

  // ---- Classes ----

  private static final List<Span> DIGIT = spans("09");
  private static final List<Span> BLANK = spans("\t\n\f\r  ");
  private static final List<Span> LETTER = spans("09AZ__az");

  private static final Map<String, List<Span>> CLASSES =
      Map.ofEntries(
          Map.entry("alnum", spans("09AZaz")),
          Map.entry("alpha", spans("AZaz")),
          Map.entry("ascii", spans("\0\177")),
          Map.entry("blank", spans("\t\t  ")),
          Map.entry("cntrl", spans("\0\037\177\177")),
          Map.entry("digit", DIGIT),
          Map.entry("graph", spans("!~")),
          Map.entry("lower", spans("az")),
          Map.entry("print", spans(" ~")),
          Map.entry("punct", spans("!/:@[`{~")),
          Map.entry("space", spans("\t\r  ")),
          Map.entry("upper", spans("AZ")),
          Map.entry("word", LETTER),
          Map.entry("xdigit", spans("09AFaf")));

  /** The spans whose first and last characters are in {@code pairs}. */
  private static List<Span> spans(final String pairs) {
    final var result = new ArrayList<Span>();
    for (int i = 0; i < pairs.length(); i += 2) {
      result.add(new Span(pairs.charAt(i), pairs.charAt(i + 1)));
    }
    return result;
  }

  /** Adds the class that is here, such as \d or \pL, to {@code set}. */
  private boolean named(final List<Span> set) {
    if (at("\\p") || at("\\P")) {
      final var start = position++;
      var negative = next() == 'P';
      if (!more()) throw invalid("invalid character class range", since(start));
      var name = Character.toString(next());
      if (name.equals("{")) {
        final var end = pattern.indexOf('}', position);
        if (end < 0) {
          position = pattern.length();
          throw invalid("invalid character class range", since(start));
        }
        name = pattern.substring(position, end);
        position = end + 1;
      }
      if (name.startsWith("^")) {
        negative = !negative;
        name = name.substring(1);
      }
      final var known = Alphabet.spans(name);
      if (known == null) throw invalid("invalid character class range", since(start));
      final var part = new ArrayList<Span>();
      for (int i = 0; i < known.length; i += 2) part.add(new Span(known[i], known[i + 1]));
      include(set, part, negative);
      return true;
    }
    if (!at("\\") || position + 1 == pattern.length()) return false;
    final var letter = pattern.charAt(position + 1);
    final var part =
        switch (letter) {
          case 'd', 'D' -> DIGIT;
          case 's', 'S' -> BLANK;
          case 'w', 'W' -> LETTER;
          default -> null;
        };
    if (part == null) return false;
    position += 2;
    include(set, part, letter < 'a');
    return true;
  }

  /** Reads a class in square brackets, after the first. */
  private void characters(final int start) {
    final var set = new ArrayList<Span>();
    final var negative = take("^");
    for (boolean first = true; first || !at("]"); first = false) {
      if (!more()) throw invalid("missing ]", since(start));
      final var begin = position;
      final var end = at("[:") ? pattern.indexOf(":]", position + 2) : -1;
      if (end >= 0) {
        position = end + 2;
        final var inverse = pattern.charAt(begin + 2) == '^';
        final var part = CLASSES.get(pattern.substring(begin + (inverse ? 3 : 2), end));
        if (part == null) throw invalid("invalid character class range", since(begin));
        include(set, part, inverse);
        continue;
      }
      if (named(set)) continue;
      final var low = at("\\") ? escape() : next();
      var high = low;
      if (at("-") && !at("-]") && position + 1 < pattern.length()) {
        position++;
        high = at("\\") ? escape() : next();
        if (high < low) throw invalid("invalid character class range", since(begin));
      }
      include(set, List.of(new Span(low, high)), false);
    }
    position++;
    add(set, negative);
  }

  /** Adds a part to a class, with the other cases of its characters if the flag is set. */
  private void include(final List<Span> set, final List<Span> part, final boolean negative) {
    final var target = negative ? new ArrayList<Span>() : set;
    target.addAll(part);
    if ((flags & FOLD) != 0) {
      for (final var span : part) {
        Alphabet.folds(span.low(), span.high(), point -> target.add(new Span(point, point)));
      }
    }
    if (negative) set.addAll(inverse(sorted(target)));
    if (set.size() > SPANS) throw invalid("pattern too large", pattern);
  }

  /** The same characters in order, without overlaps. */
  private static List<Span> sorted(final List<Span> set) {
    final var all = new ArrayList<>(set);
    all.sort((final Span left, final Span right) -> Integer.compare(left.low(), right.low()));
    final var result = new ArrayList<Span>();
    for (final var span : all) {
      final var last = result.isEmpty() ? null : result.getLast();
      if (last == null || span.low() > last.high() + 1) result.add(span);
      else if (span.high() > last.high()) {
        result.set(result.size() - 1, new Span(last.low(), span.high()));
      }
    }
    return result;
  }

  private static List<Span> inverse(final List<Span> set) {
    final var result = new ArrayList<Span>();
    var low = 0;
    for (final var span : set) {
      if (span.low() > low) result.add(new Span(low, span.low() - 1));
      low = span.high() + 1;
    }
    if (low <= Character.MAX_CODE_POINT) result.add(new Span(low, Character.MAX_CODE_POINT));
    return result;
  }

  private void add(final List<Span> set, final boolean negative) {
    final var result = negative ? inverse(sorted(set)) : sorted(set);
    if (spans.size() + result.size() > SPANS) throw invalid("pattern too large", pattern);
    add(Kind.CLASS, spans.size(), result.size());
    spans.addAll(result);
  }

  private void literal(final int point) {
    final var set = new ArrayList<Span>();
    if ((flags & FOLD) != 0) include(set, List.of(new Span(point, point)), false);
    if (set.size() > 1) add(set, false);
    else add(Kind.RANGE, point, point);
  }

  // ---- Search ----

  /** Searches in one text, whose steps together count against {@link Limits#steps}. */
  public final class Search {

    private final String text;
    private final long limit = Limits.current().steps();
    private final Step[] program = steps.toArray(new Step[0]);
    private final int slots;
    private long count;

    // The threads at one place of the text, in order: the step where each waits, and its borders.
    private int[] threads = new int[program.length];
    private int[][] borders;
    private int size;
    private int[] others = new int[program.length];
    private int[][] spare;

    private final int[] seen = new int[program.length]; // the last round that has reached a step
    private int round;
    private final int[] stack = new int[3 * program.length + 1];

    // Where the next search starts, and the end of the last match.
    private int from;
    private int end = -1;

    /** Only with {@code captures}, the result has the borders of the groups. */
    public Search(final String text, final boolean captures) {
      this.text = text;
      this.slots = captures ? 2 * groups + 2 : 2;
      this.borders = new int[program.length][slots];
      this.spare = new int[program.length][slots];
    }

    /**
     * Finds the first match that starts at {@code from} or later. Returns the start and the end of
     * the match and of each group, or null. A group that takes no part has -1.
     */
    public int[] find(final int from) {
      int[] found = null;
      final var fresh = new int[slots];
      size = 0;
      round++;
      for (int at = from; ; ) {
        if (found == null) {
          Arrays.fill(fresh, -1);
          fresh[0] = at;
          visit(0, fresh, at);
        }
        final var last = at == text.length();
        if (size == 0 && (found != null || last)) return found;
        final var point = last ? -1 : text.codePointAt(at);
        final var after = last ? at : at + Character.charCount(point);

        final var waiting = threads;
        final var places = borders;
        final var total = size;
        threads = others;
        borders = spare;
        others = waiting;
        spare = places;
        size = 0;
        round++;
        for (int i = 0; i < total; i++) {
          final var step = program[waiting[i]];
          if (step.kind() == Kind.MATCH) {
            found = places[i].clone();
            found[1] = at;
            break; // the other threads have a lower priority
          }
          if (accepts(step, point)) visit(waiting[i] + 1, places[i], after);
        }
        if (last) return found;
        at = after;
      }
    }

    private boolean accepts(final Step step, final int point) {
      if (step.kind() == Kind.RANGE) return point >= step.first() && point <= step.second();
      var low = step.first();
      var high = low + step.second();
      while (low < high) {
        final var middle = (low + high) / 2;
        final var span = spans.get(middle);
        if (point < span.low()) high = middle;
        else if (point > span.high()) low = middle + 1;
        else return true;
      }
      return false;
    }

    /** Follows a thread to all steps that wait for a character. Changes {@code places}. */
    private void visit(final int start, final int[] places, final int at) {
      var top = 0;
      stack[top++] = start;
      while (top > 0) {
        final var index = stack[--top];
        if (index < 0) { // the border of a group gets its old value
          places[~index] = stack[--top];
          continue;
        }
        if (seen[index] == round) continue;
        seen[index] = round;
        if (++count > limit) {
          throw new InterpreterException("Regex evaluation exceeded the " + limit + "-step budget");
        }
        final var step = program[index];
        switch (step.kind()) {
          case JUMP -> stack[top++] = index + step.first();
          case SPLIT -> {
            stack[top++] = index + step.second();
            stack[top++] = index + step.first();
          }
          case SAVE -> {
            if (step.first() < slots) {
              stack[top++] = places[step.first()];
              stack[top++] = ~step.first();
              places[step.first()] = at;
            }
            stack[top++] = index + 1;
          }
          case RANGE, CLASS, MATCH -> {
            threads[size] = index;
            System.arraycopy(places, 0, borders[size++], 0, slots);
          }
          default -> {
            if (holds(step.kind(), at)) stack[top++] = index + 1;
          }
        }
      }
    }

    private boolean holds(final Kind kind, final int at) {
      final var start = at == 0;
      final var end = at == text.length();
      return switch (kind) {
        case TEXT_START -> start;
        case TEXT_END -> end;
        case LINE_START -> start || text.charAt(at - 1) == '\n';
        case LINE_END -> end || text.charAt(at) == '\n';
        default -> {
          final var before = !start && word(text.charAt(at - 1));
          yield (before != (!end && word(text.charAt(at)))) == (kind == Kind.WORD);
        }
      };
    }

    /**
     * The next match from left to right, or null. An empty match directly after another match does
     * not count.
     */
    public int[] step() {
      while (true) {
        final var match = find(from);
        if (match == null) return null;
        if (match[0] == match[1] && match[0] == end) {
          if (end == text.length()) return null;
          from = end + Character.charCount(text.codePointAt(end));
          continue;
        }
        end = match[1];
        from = end;
        return match;
      }
    }
  }
}
