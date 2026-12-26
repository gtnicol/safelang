package io.safelang;

import static org.junit.jupiter.api.Assertions.assertTrue;

import io.safelang.analyzer.SemanticAnalyzer;
import io.safelang.analyzer.SemanticException;
import io.safelang.interpreter.Interpreter;
import io.safelang.parser.SAFEParser;
import io.safelang.runtime.HostPolicy;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/**
 * Builds small recursive functions from parts that are right and wrong, and runs every function
 * that the compiler accepts without a {@code decreases} clause. None may reach the call limit.
 */
class TerminationGeneratedTests {

  private static final long SEED = 20261224;

  private final Random random = new Random(SEED);
  private int accepted;
  private int endless;

  private String pick(final String... options) {
    return options[random.nextInt(options.length)];
  }

  private static SemanticException analyze(final String source) {
    try {
      new SemanticAnalyzer().analyze(SAFEParser.parse(source));
      return null;
    } catch (final SemanticException exception) {
      return exception;
    }
  }

  /** True when the program reaches the call limit. Other run-time errors also end a program. */
  private static boolean endless(final String source) {
    final var program = SAFEParser.parse(source);
    final var registry = new ModuleRegistry();
    try {
      new SemanticAnalyzer(registry).analyze(program);
    } catch (final SemanticException rejected) {
      // Some rejected functions run too, to show that the generator builds functions without end.
    }
    final var interpreter = new Interpreter(List.of(), HostPolicy.sandbox());
    interpreter.setRegistry(registry);
    try {
      interpreter.interpret(program);
      return false;
    } catch (final SAFEException exception) {
      return exception.getMessage().contains("call depth");
    } catch (final StackOverflowError error) {
      // Large frames can fill the stack before the call limit is reached.
      return true;
    }
  }

  /** Runs {@code function} with each of {@code calls} if it is accepted, and some if it is not. */
  private void check(final String function, final List<String> calls) {
    final var error = analyze("program p;\n" + function);
    if (error == null) {
      accepted++;
      for (final var call : calls) {
        final var source = "program p;\n" + function + "\nint r = " + call + ";";
        assertTrue(!endless(source), () -> "Accepted, but does not end:\n" + source);
      }
    } else if (random.nextInt(10) == 0) {
      final var call = calls.get(random.nextInt(calls.size()));
      if (endless("program p;\n" + function + "\nint r = " + call + ";")) endless++;
    }
  }

  private String test(final String suffix) {
    final var limit = pick("0", "1", "3", "c", "K", "0", "m", suffix.isEmpty() ? "-1" : "0");
    final var number = limit.matches("-?\\d") ? limit + suffix : limit;
    final var measure = pick("n", "n", "n", "m");
    final var operator = pick("<=", "<", "==", ">", ">=", "!=");
    final var simple =
        random.nextInt(4) == 0
            ? number + " " + operator + " " + measure
            : measure + " " + operator + " " + number;
    return switch (random.nextInt(6)) {
      case 0 -> "!(" + simple + ")";
      case 1 -> simple + pick(" && ", " || ") + "m " + pick("<=", ">") + " 0" + suffix;
      default -> simple;
    };
  }

  private String step(final String name, final String suffix) {
    final var one = "1" + suffix;
    final var two = "2" + suffix;
    return switch (random.nextInt(10)) {
      case 0 -> name + " / " + two;
      case 1 -> name + " >> " + "1";
      case 2 -> "(" + name + " - " + one + ") % 5" + suffix;
      case 3 -> name + " / " + two + " - " + one;
      case 4 -> name + " - " + two;
      case 5 -> pick(name, name + " + " + one);
      case 6 -> "if (m > c) then " + name + " - " + one + " else " + name + " / " + two;
      default -> name + " - " + one;
    };
  }

  private String call(final String suffix) {
    return "f("
        + step("n", suffix)
        + ", "
        + pick("m", "m", step("m", suffix))
        + ", "
        + pick("c", "c", "c", "c - 1" + suffix, "n")
        + ")";
  }

  /** A last parameter whose default value may write to a parameter, hide it or call f. */
  private String initial(final String type, final String suffix, final boolean calls) {
    if (!calls && random.nextInt(4) != 0) return "";
    return ", int d = do { " + outside(type, suffix, calls) + " }";
  }

  /** A clause that always holds and may hide a parameter or call f. */
  private String clause(final String type, final String suffix, final boolean calls) {
    if (!calls && random.nextInt(4) != 0) return "";
    return " requires((do { " + outside(type, suffix, calls) + " }) > -1)";
  }

  private String outside(final String type, final String suffix, final boolean calls) {
    final var hidden = pick("n", "m", "k", "K");
    final var first =
        pick(
            "",
            type + " " + hidden + " = 3" + suffix + "; ",
            pick("n", "m") + " = " + pick("n", "m") + " + 2" + suffix + "; ");
    return first + (calls ? "if (" + test(suffix) + ") then 0 else " + call(suffix) : "0");
  }

  private String numeric(final String type) {
    final var suffix = "uint".equals(type) ? "u" : "";
    final var before =
        pick(
            "",
            "",
            "",
            "",
            "",
            "n = n + 2" + suffix + "; ",
            "c = c + 1" + suffix + "; ",
            type + " k = n; ",
            "int x = " + call(suffix) + "; ",
            "const " + type + " K = 1" + suffix + "; ");
    final var call = call(suffix);
    final var body =
        switch (random.nextInt(6)) {
          case 0 -> "case true of { _ if " + test(suffix) + ": 0; _: " + call + "; }";
          case 1 -> "case n of { " + pick("0", "2") + suffix + ": 0; _: " + call + "; }";
          case 2 ->
              "if ("
                  + test(suffix)
                  + ") then "
                  + call(suffix)
                  + " else if ("
                  + test(suffix)
                  + ") then 0 else "
                  + call;
          case 3 ->
              "do { "
                  + pick("", type + " n = 4" + suffix + "; ")
                  + "if ("
                  + test(suffix)
                  + ") then 1 else "
                  + call
                  + " }";
          case 4 -> "if (" + test(suffix) + ") then " + call + " else 0";
          default -> "if (" + test(suffix) + ") then 0 else " + call;
        };
    // Only one place calls f, because the number of calls would double at every level otherwise.
    final var place = pick("default", "clause", "body", "body", "body", "late");
    final var ending =
        switch (place) {
          case "body" -> before + "return " + body;
          case "late" -> "int y = " + body + "; const " + type + " K = 1" + suffix + "; return y";
          default -> "return 0";
        };
    return "const "
        + type
        + " K = "
        + pick("0", "2", suffix.isEmpty() ? "-1" : "0")
        + suffix
        + ";\nint f("
        + type
        + " n, "
        + type
        + " m, "
        + type
        + " c"
        + initial(type, suffix, "default".equals(place))
        + ")"
        + clause(type, suffix, "clause".equals(place))
        + " { "
        + ending
        + "; }";
  }

  @Test
  void testAcceptedNumericFunctionsEnd() {
    for (int round = 0; round < 6000; round++) {
      final var type = pick("int", "uint");
      final var signed = "int".equals(type);
      final var suffix = signed ? "" : "u";
      final var m = random.nextInt(8) + suffix;
      final var c = random.nextInt(signed ? -3 : 0, 4) + suffix;
      final var calls =
          IntStream.rangeClosed(signed ? -50 : 0, 50)
              .mapToObj(n -> "f(" + n + suffix + ", " + m + ", " + c + ")")
              .toList();
      check(numeric(type), calls);
    }
    measured();
  }

  private String argument(final List<String> names) {
    final var name = names.get(random.nextInt(names.size()));
    return random.nextInt(12) == 0 ? "Pair(" + name + ", Leaf)" : name;
  }

  private String match(final List<String> names, final int depth) {
    if (depth == 0 || random.nextInt(4) == 0) {
      final var call = pick("f", "f", "g") + "(" + argument(names) + ", " + argument(names) + ")";
      return random.nextInt(8) == 0
          ? "do { " + pick("a", "l") + " = Pair(a, b); " + call + " }"
          : call;
    }
    final var left = pick("l", "p", "a");
    final var right = pick("r", "q");
    final var inner = new ArrayList<>(names);
    inner.add(left);
    inner.add(right);
    return "case "
        + names.get(random.nextInt(names.size()))
        + " of { Leaf: 0; Pair("
        + left
        + ", "
        + right
        + "): "
        + match(inner, depth - 1)
        + "; }";
  }

  @Test
  void testAcceptedStructuralFunctionsEnd() {
    final var trees =
        List.of("Leaf", "Pair(Leaf, Leaf)", "Pair(Pair(Leaf, Leaf), Pair(Leaf, Pair(Leaf, Leaf)))");
    final var calls = new ArrayList<String>();
    for (final var left : trees) {
      for (final var right : trees) calls.add("f(" + left + ", " + right + ")");
    }
    for (int round = 0; round < 6000; round++) {
      final var names = List.of("a", "b");
      check(
          "enum Tree { Leaf, Pair(Tree, Tree) }\nint f(Tree a, Tree b) { return "
              + match(names, 3)
              + "; }\nint g(Tree a, Tree b) { return "
              + match(names, 2)
              + "; }",
          calls);
    }
    measured();
  }

  /** Fails if the generated functions are too one-sided to show anything. */
  private void measured() {
    assertTrue(accepted >= 200, () -> "Only " + accepted + " functions were accepted");
    assertTrue(endless >= 50, () -> "Only " + endless + " rejected functions did not end");
  }
}
