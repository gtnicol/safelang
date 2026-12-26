package io.safelang.analyzer;

import io.safelang.ast.ASTNode;
import io.safelang.ast.BinaryExpressionNode;
import io.safelang.ast.CaseExpressionNode;
import io.safelang.ast.FunctionCallNode;
import io.safelang.ast.FunctionDeclarationNode;
import io.safelang.ast.IfExpressionNode;
import io.safelang.ast.LiteralNode;
import io.safelang.ast.ParameterNode;
import io.safelang.ast.TraversingASTVisitor;
import io.safelang.ast.TypeNode;
import io.safelang.ast.UnaryExpressionNode;
import io.safelang.ast.VariableReferenceNode;
import io.safelang.ast.Writes;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Proves that a function that calls itself ends. The {@code int} and {@code uint} parameters that
 * shrink are its measures. Three facts make the proof:
 *
 * <ul>
 *   <li>every recursive call passes a smaller value for every measure;
 *   <li>every recursive call runs only after a test has failed that holds once the measures are at
 *       or below fixed limits;
 *   <li>nothing in the function changes or hides a measure or its limit.
 * </ul>
 *
 * <p>Only known shapes are accepted. Everything else is an error that names the problem.
 */
final class NumericRecursion {

  private static final String CLAUSE = ", or add a decreases clause.";

  private final FunctionDeclarationNode function;
  private final List<FunctionCallNode> calls;
  private final Map<String, ASTNode> constants;
  private final Collection<String> declared;
  private final Set<String> written;

  /**
   * @param calls every call of {@code function} to itself, by identity
   * @param constants literal values of the constants that the function can see
   */
  NumericRecursion(
      final FunctionDeclarationNode function,
      final List<FunctionCallNode> calls,
      final Map<String, ASTNode> constants) {
    this.function = function;
    this.calls = calls;
    this.constants = constants;
    this.declared = Declarations.of(function.code());
    this.written = Writes.of(function.code());
  }

  /** Throws a {@link SemanticException} unless the recursion is proven to end. */
  void check() {
    final var numeric = function.parameters().stream().filter(this::numeric).toList();
    if (numeric.isEmpty()) {
      throw error(
          "has no parameter of a decreasing type (int/uint or recursive enum)."
              + " Consider adding a decreases clause.",
          function);
    }
    final var shrinking = numeric.stream().filter(this::shrinks).toList();
    if (shrinking.isEmpty()) {
      throw error(
          "has no parameter that strictly decreases on every recursive call (checked: "
              + numeric.stream().map(ParameterNode::name).toList()
              + "). Add a decreases clause if termination relies on another measure.",
          function);
    }
    final var measures = shrinking.stream().filter(this::steady).toList();
    if (measures.isEmpty()) {
      final var name = shrinking.getFirst().name();
      throw error(
          (written.contains(name) ? "changes" : "hides")
              + " its parameter '"
              + name
              + "', so it cannot be proven to decrease. Use another variable"
              + CLAUSE,
          function);
    }
    new Proof(measures).run();
  }

  private SemanticException error(final String message, final ASTNode node) {
    final var name = "Self-recursive function '" + function.name() + "'";
    return new SemanticException(name + " " + message, node.line(), node.column());
  }

  private boolean numeric(final ParameterNode parameter) {
    return "int".equals(parameter.type().name()) || "uint".equals(parameter.type().name());
  }

  private boolean shrinks(final ParameterNode parameter) {
    final var index = function.parameters().indexOf(parameter);
    return calls.stream()
        .allMatch(
            call ->
                index < call.arguments().size()
                    && decreases(call.arguments().get(index), parameter.name()));
  }

  /** True when {@code parameter} keeps its value and its name in the whole function. */
  private boolean steady(final ParameterNode parameter) {
    return !written.contains(parameter.name()) && !declared.contains(parameter.name());
  }

  /** True when {@code step} is smaller than {@code measure}, if that is above the limit. */
  private static boolean decreases(final ASTNode step, final String measure) {
    if (step instanceof BinaryExpressionNode binary) {
      final var direct = measure.equals(name(binary.left()));
      return switch (binary.operator()) {
        case "-" -> (direct || decreases(binary.left(), measure)) && above(binary.right(), 0);
        case "/" -> direct && above(binary.right(), 1);
        case ">>" -> direct && above(binary.right(), 0);
          // The remainder of a value that is already smaller is not larger than that value.
        case "%" -> decreases(binary.left(), measure) && above(binary.right(), 0);
        default -> false;
      };
    }
    return step instanceof IfExpressionNode conditional
        && conditional.hasOtherwise()
        && decreases(conditional.then(), measure)
        && decreases(conditional.otherwise(), measure);
  }

  /** True when {@code step} contains an operation that stops at 0 instead of going below it. */
  private static boolean settles(final ASTNode step) {
    if (step instanceof BinaryExpressionNode binary) {
      return !"-".equals(binary.operator()) || settles(binary.left());
    }
    return step instanceof IfExpressionNode conditional
        && (settles(conditional.then()) || settles(conditional.otherwise()));
  }

  private static boolean above(final ASTNode node, final long limit) {
    return switch (node) {
      case LiteralNode.IntLiteral literal -> literal.value() > limit;
      case LiteralNode.UintLiteral literal -> literal.value() > limit;
      default -> false;
    };
  }

  private static String name(final ASTNode node) {
    return node instanceof VariableReferenceNode reference
            && !reference.hasPrefix()
            && reference.parts().size() == 1
        ? reference.parts().getFirst()
        : null;
  }

  private static String text(final ASTNode node) {
    return switch (node) {
      case VariableReferenceNode reference -> String.join(".", reference.parts());
      case LiteralNode.IntLiteral literal -> String.valueOf(literal.value());
      case LiteralNode.UintLiteral literal -> Long.toUnsignedString(literal.value()) + "u";
      case LiteralNode.FloatLiteral literal -> String.valueOf(literal.value());
      case UnaryExpressionNode unary -> unary.operator() + text(unary.operand());
      case BinaryExpressionNode binary ->
          text(binary.left()) + " " + binary.operator() + " " + text(binary.right());
      default -> "...";
    };
  }

  /** Walks the body in evaluation order and remembers whether the test has failed on this path. */
  private final class Proof extends TraversingASTVisitor<Void> {

    private final Map<String, Measure> measures = new LinkedHashMap<>();
    private final Set<FunctionCallNode> recursive =
        Collections.newSetFromMap(new IdentityHashMap<>());
    private boolean tested;
    private String reason;

    Proof(final List<ParameterNode> parameters) {
      for (final var parameter : parameters) {
        final var index = function.parameters().indexOf(parameter);
        final var zero = calls.stream().anyMatch(call -> settles(call.arguments().get(index)));
        measures.put(parameter.name(), new Measure(parameter.name(), parameter.type(), zero));
      }
      recursive.addAll(calls);
    }

    void run() {
      reason =
          "calls itself in a default value or contract, before its base case is tested."
              + " Move the call into the body"
              + CLAUSE;
      function.outside().forEach(node -> node.accept(this));
      reason = null;
      function.body().forEach(node -> node.accept(this));
    }

    @Override
    public Void visitFunctionCall(final FunctionCallNode call) {
      super.visitFunctionCall(call);
      if (!recursive.contains(call) || tested) return null;
      final var name = measures.keySet().iterator().next();
      throw error(
          reason != null
              ? reason
              : "calls itself before '"
                  + name
                  + "' is tested. Test '"
                  + name
                  + " <= 0' first"
                  + CLAUSE,
          call);
    }

    @Override
    public Void visitIfExpression(final IfExpressionNode node) {
      node.condition().accept(this);
      after(node.condition(), false, node.then());
      if (node.hasOtherwise()) after(node.condition(), true, node.otherwise());
      return null;
    }

    @Override
    public Void visitBinaryExpression(final BinaryExpressionNode node) {
      node.left().accept(this);
      switch (node.operator()) {
        case "&&" -> after(node.left(), false, node.right());
        case "||" -> after(node.left(), true, node.right());
        default -> node.right().accept(this);
      }
      return null;
    }

    @Override
    public Void visitCaseExpression(final CaseExpressionNode node) {
      node.subject().accept(this);
      final var before = tested;
      final var outer = reason;
      final var measure = measures.get(name(node.subject()));
      if (measure != null && reason == null) {
        reason =
            "calls itself, but '"
                + measure.name()
                + "' is not tested for a lower limit. Add '_ if "
                + measure.name()
                + " <= 0' as the first branch"
                + CLAUSE;
      }
      for (final var branch : node.branches()) {
        if (branch.hasGuard()) {
          branch.guard().accept(this);
          after(branch.guard(), false, branch.result());
          if (branch.isWildcard()) learn(branch.guard(), true);
        } else {
          branch.result().accept(this);
          // A uint that does not match 0 is above 0.
          if (measure != null && measure.unsigned() && nought(branch.pattern())) tested = true;
        }
      }
      if (node.hasFallback()) node.fallback().accept(this);
      tested = before;
      reason = outer;
      return null;
    }

    /** Visits code that runs only when {@code condition} is not {@code base}. */
    private void after(final ASTNode condition, final boolean base, final ASTNode node) {
      final var before = tested;
      final var outer = reason;
      learn(condition, base);
      node.accept(this);
      tested = before;
      reason = outer;
    }

    private void learn(final ASTNode condition, final boolean base) {
      if (tested) return;
      tested = stops(condition, base);
      if (!tested && reason == null) reason = problem(condition, base);
    }

    /** True when {@code condition} is {@code base} once all measures are small enough. */
    private boolean stops(final ASTNode condition, final boolean base) {
      if (condition instanceof UnaryExpressionNode unary && "!".equals(unary.operator())) {
        return stops(unary.operand(), !base);
      }
      if (!(condition instanceof BinaryExpressionNode binary)) return false;
      return switch (binary.operator()) {
        case "&&" ->
            base
                ? stops(binary.left(), true) && stops(binary.right(), true)
                : stops(binary.left(), false) || stops(binary.right(), false);
        case "||" ->
            base
                ? stops(binary.left(), true) || stops(binary.right(), true)
                : stops(binary.left(), false) && stops(binary.right(), false);
        default -> {
          final var test = test(binary, base);
          yield test != null && bounded(test);
        }
      };
    }

    private boolean bounded(final Test test) {
      final var measure = test.measure();
      final var value = value(test.limit(), measure);
      return switch (test.operator()) {
        case "<=" -> measure.zero() ? value != null && value >= 0 : fixed(test.limit(), measure);
        case "<" -> measure.zero() ? value != null && value > 0 : fixed(test.limit(), measure);
        case "==" -> measure.unsigned() && nought(test.limit());
        default -> false;
      };
    }

    /** The comparison with a measure on the left that holds when {@code node} is {@code base}. */
    private Test test(final BinaryExpressionNode node, final boolean base) {
      final var left = measures.get(name(node.left()));
      final var measure = left != null ? left : measures.get(name(node.right()));
      if (measure == null) return null;
      final var operator = left != null ? node.operator() : flip(node.operator());
      final var limit = left != null ? node.right() : node.left();
      return new Test(measure, base ? operator : negate(operator), limit, node);
    }

    private String flip(final String operator) {
      return switch (operator) {
        case "<" -> ">";
        case ">" -> "<";
        case "<=" -> ">=";
        case ">=" -> "<=";
        default -> operator;
      };
    }

    private String negate(final String operator) {
      return switch (operator) {
        case "<" -> ">=";
        case ">" -> "<=";
        case "<=" -> ">";
        case ">=" -> "<";
        case "==" -> "!=";
        case "!=" -> "==";
        default -> operator;
      };
    }

    private boolean nought(final ASTNode node) {
      return switch (node) {
        case LiteralNode.IntLiteral literal -> literal.value() == 0;
        case LiteralNode.UintLiteral literal -> literal.value() == 0;
        case VariableReferenceNode reference -> {
          final var constant = constant(name(reference));
          yield constant != null && nought(constant);
        }
        case null, default -> false;
      };
    }

    /** The value of a literal or constant of the measure's type, or null. */
    private Long value(final ASTNode node, final Measure measure) {
      return switch (node) {
        case LiteralNode.IntLiteral literal -> literal.value();
        case LiteralNode.UintLiteral literal -> measure.unsigned() ? literal.value() : null;
        case UnaryExpressionNode unary when "-".equals(unary.operator())
                && unary.operand() instanceof LiteralNode.IntLiteral literal ->
            -literal.value();
        case VariableReferenceNode reference -> {
          final var constant = constant(name(reference));
          yield constant != null ? value(constant, measure) : null;
        }
        case null, default -> null;
      };
    }

    private ASTNode constant(final String name) {
      if (name == null || parameter(name) != null) return null;
      return constants.get(name);
    }

    /** True when {@code limit} has the same value in every call of the recursion. */
    private boolean fixed(final ASTNode limit, final Measure measure) {
      if (value(limit, measure) != null) return true;
      final var name = name(limit);
      final var other = name != null ? parameter(name) : null;
      if (other == null || !other.type().name().equals(measure.type().name()) || !steady(other))
        return false;
      final var index = function.parameters().indexOf(other);
      return calls.stream()
          .allMatch(
              call ->
                  index < call.arguments().size()
                      && name.equals(name(call.arguments().get(index))));
    }

    private ParameterNode parameter(final String name) {
      return function.parameters().stream()
          .filter(other -> other.name().equals(name))
          .findFirst()
          .orElse(null);
    }

    /** Explains why {@code condition} proves nothing, or null if it does not test the measure. */
    private String problem(final ASTNode condition, final boolean base) {
      if (condition instanceof UnaryExpressionNode unary && "!".equals(unary.operator())) {
        return problem(unary.operand(), !base);
      }
      if (!(condition instanceof BinaryExpressionNode binary)) return null;
      if ("&&".equals(binary.operator()) || "||".equals(binary.operator())) {
        final var left = stops(binary.left(), base) ? null : problem(binary.left(), base);
        if (left != null || stops(binary.right(), base)) return left;
        return problem(binary.right(), base);
      }
      final var test = test(binary, base);
      return test == null ? null : "cannot be proven to end: " + problem(test) + CLAUSE;
    }

    private String problem(final Test test) {
      final var measure = test.measure().name();
      final var quoted = "'" + text(test.source()) + "'";
      final var limit = text(test.limit());
      final var fix = " Test '" + measure + " <= " + limit + "' instead";
      if ("==".equals(test.operator())) {
        final var side = nought(test.limit()) ? "negative" : "less than " + limit;
        return "the base case "
            + quoted
            + " is never reached when "
            + measure
            + " is "
            + side
            + "."
            + fix;
      }
      if (!test.operator().startsWith("<")) {
        return "the test "
            + quoted
            + " does not stop small values of '"
            + measure
            + "'."
            + " Test a lower limit such as '"
            + measure
            + " <= 0'";
      }
      if (!fixed(test.limit(), test.measure())) {
        return "the limit in "
            + quoted
            + " may differ from call to call. Use a literal, a constant,"
            + " or a parameter of the same type that every call passes on unchanged";
      }
      final var advice =
          " because division, shifts and '%' stop at 0. Test '" + measure + " <= 0' instead";
      return value(test.limit(), test.measure()) == null
          ? "the limit in " + quoted + " must be a literal of 0 or more," + advice
          : "the test " + quoted + " must hold at 0," + advice;
    }
  }

  /**
   * A parameter that shrinks on every recursive call.
   *
   * @param zero whether a step uses an operation that stops at 0, so that tests must hold there
   */
  private record Measure(String name, TypeNode type, boolean zero) {

    boolean unsigned() {
      return "uint".equals(type.name());
    }
  }

  /** A comparison with {@code measure} on the left and {@code limit} on the right. */
  private record Test(Measure measure, String operator, ASTNode limit, ASTNode source) {}
}
