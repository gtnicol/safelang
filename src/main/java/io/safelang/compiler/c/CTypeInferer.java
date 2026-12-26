package io.safelang.compiler.c;

import io.safelang.ast.*;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Recursive SAFE type inference for the C backend.
 *
 * <p>Pure read-only walker over an {@link ASTNode} that returns the approximate SAFE type string of
 * the node's value (e.g. {@code "int"}, {@code "list<string>"}, {@code "map<int, Point>"}, or
 * {@code null} when the type cannot be determined). Used by the C code generator to drive
 * type-aware code emission (collection element boxing, format specifiers, checked arithmetic
 * dispatch).
 *
 * <p>Stateless — depends only on the {@link CInferContext} passed in at construction.
 */
final class CTypeInferer {

  private static final Pattern VARIABLE = Pattern.compile("\\?\\w+");

  private final CInferContext context;

  CTypeInferer(final CInferContext context) {
    this.context = context;
  }

  /** Best-effort SAFE type of {@code node}, or {@code null} if unknown. */
  String infer(final ASTNode node) {
    if (node == null) return null;
    return switch (node) {
      case LiteralNode lit ->
          switch (lit) {
            case LiteralNode.IntLiteral ignored -> "int";
            case LiteralNode.UintLiteral ignored -> "uint";
            case LiteralNode.FloatLiteral ignored -> "float";
            case LiteralNode.StringLiteral ignored -> "string";
            case LiteralNode.BoolLiteral ignored -> "boolean";
          };
      case VariableReferenceNode ref -> {
        final var read = read(ref);
        if (read != null) yield read;
        // Check module variable via dot syntax
        final var parts = ref.parts();
        final var qualified = context.registry() != null && context.registry().isQualified(ref);
        if (qualified) {
          final var mangled = context.mangle(parts.getFirst(), parts.get(1));
          final var type = context.variables().get(mangled);
          if (type != null) yield field(type, parts.subList(2, parts.size()));
        }
        if (parts.size() == 1) {
          final var type = context.variables().get(parts.getFirst());
          if (type != null) yield type;
          final var constant =
              context.currentModule() != null
                  ? context
                      .variables()
                      .get(context.mangle(context.currentModule(), parts.getFirst()))
                  : null;
          if (constant != null) yield constant;
        }
        // Struct field access: p.data where p is a struct type
        if (parts.size() >= 2 && !qualified) {
          final var type =
              field(context.variables().get(parts.getFirst()), parts.subList(1, parts.size()));
          if (type != null) yield type;
        }
        if (ref.hasPrefix() && context.modules().contains(ref.prefix())) {
          final var mangled = context.mangle(ref.prefix(), parts.getFirst());
          final var type = context.variables().get(mangled);
          if (type != null) yield field(type, parts.subList(1, parts.size()));
          final var owner = context.registry().variant(ref.prefix(), parts.getFirst());
          if (owner != null) yield owner.name();
        }
        final var known = context.registry() != null ? context.registry().owner(ref) : null;
        if (known != null) yield known.name();
        // Check if identifier is a bare enum variant (no args, like Null, Empty)
        if (parts.size() == 1) {
          for (final var entry : context.enumerations().entrySet()) {
            for (final var variant : entry.getValue().variants()) {
              if (variant.name().equals(parts.getFirst()) && variant.fields().isEmpty()) {
                yield entry.getKey();
              }
            }
          }
          final var function = function(ref);
          if (function != null) yield signature(function);
        }
        yield null;
      }
      case FunctionCallNode call -> {
        if (context.closure(call)) {
          final var type = infer(call.reference()); // null for a pattern variable not yet in scope
          yield type != null ? context.params(type).getLast() : null;
        }
        final var derived = derived(call);
        if (derived != null) yield derived;
        final var number = number(call);
        if (number != null) yield number;
        // Check if it's a module function with known return type
        if (call.hasPrefix() && context.registry() != null) {
          final var function = context.registry().function(call.prefix(), call.name());
          if (function != null) yield returns(function, call);
        }
        // Check intra-module function calls (no prefix, but inside a module)
        if (!call.hasPrefix() && context.currentModule() != null) {
          final var mangled = context.mangle(context.currentModule(), call.name());
          final var function = context.functions().get(mangled);
          if (function != null && function.returns() != null) yield returns(function, call);
        }
        // Check user-defined functions in the current compilation unit
        if (!call.hasPrefix()) {
          final var function = context.functions().get(call.name());
          if (function != null && function.returns() != null) yield returns(function, call);
        }
        // Check builtin return types
        final var fname = call.name();
        if ("str".equals(fname)
            || "substring".equals(fname)
            || "trim".equals(fname)
            || "upper".equals(fname)
            || "lower".equals(fname)
            || "replace".equals(fname)
            || "charAt".equals(fname)
            || "input".equals(fname)) yield "string";
        if ("len".equals(fname)
            || "int".equals(fname)
            || "integer".equals(fname)
            || "size".equals(fname)
            || "indexOf".equals(fname)) yield "int";
        if ("float".equals(fname)
            || "decimal".equals(fname)
            || "sqrt".equals(fname)
            || "pow".equals(fname)
            || "sin".equals(fname)
            || "cos".equals(fname)
            || "tan".equals(fname)
            || "asin".equals(fname)
            || "acos".equals(fname)
            || "atan".equals(fname)
            || "atan2".equals(fname)
            || "exp".equals(fname)
            || "log10".equals(fname)
            || "rand".equals(fname)
            || "log".equals(fname)) yield "float";
        if ("starts".equals(fname) || "ends".equals(fname)) yield "boolean";
        if ("range".equals(fname)) yield "list<int>";
        if ("chars".equals(fname)
            || "split".equals(fname)
            || "findall".equals(fname)
            || "listdir".equals(fname)) yield "list<string>";
        // Check if function name is an enum variant constructor
        final var owner = owner(call);
        if (owner != null) yield owner;
        // Calls in a module that was not analyzed are not recorded.
        final var held = context.variables().get(fname);
        if (!call.hasPrefix() && held != null && !context.params(held).isEmpty()) {
          yield context.params(held).getLast();
        }
        // Fallback: a builtin invoked directly (e.g. file:sopen -> StreamResult, with no SAFE
        // wrapper, or balloc inside a module) — resolve its declared return type so case/match
        // picks
        // the right enum. Placed after the precise inferences above (which carry generic element
        // types the
        // bare registry return name lacks, e.g. range -> list<int>).
        final var builtinReturn = io.safelang.runtime.BuiltinRegistry.returns(fname);
        yield "void".equals(builtinReturn) ? null : builtinReturn;
      }
      case IfExpressionNode conditional -> {
        if (conditional.hasOtherwise()) {
          yield join(infer(conditional.then()), infer(conditional.otherwise()));
        }
        yield "void";
      }
      case IndexAccessNode access -> {
        String type = read(access.container());
        if (type == null
            && access.container() instanceof VariableReferenceNode ref
            && ref.parts().size() == 1) {
          type = context.variables().get(ref.parts().getFirst());
        }
        if (type == null) {
          type = infer(access.container());
        }
        if (type != null) {
          if (CTypes.variable(type)) yield "?";
          if ("string".equals(type)) yield "string";
          if (type.startsWith("tuple<")) {
            yield context.tuple(type, access.index());
          }
          if (type.startsWith("list<")) {
            yield context.inner(type);
          }
          if (type.startsWith("map<")) {
            yield context.valued(type);
          }
        }
        yield null;
      }
      case ListLiteralNode list -> {
        if (!list.elements().isEmpty()) {
          yield "list<" + join(list.elements()) + ">";
        }
        yield "list";
      }
      case MapLiteralNode map -> {
        if (!map.entries().isEmpty()) {
          final var keys = map.entries().stream().map(MapEntryNode::key).toList();
          final var values = map.entries().stream().map(MapEntryNode::value).toList();
          yield CTypes.map(join(keys), join(values));
        }
        yield "map";
      }
      case SetLiteralNode set -> {
        if (!set.elements().isEmpty()) {
          yield "set<" + join(set.elements()) + ">";
        }
        yield "set";
      }
      case StringInterpolationNode ignored -> "string";
      case UnaryExpressionNode unary -> {
        if ("!".equals(unary.operator())) yield "boolean";
        yield infer(unary.operand());
      }
      case TupleLiteralNode tuple -> {
        final var types =
            tuple.elements().stream().map(this::infer).collect(Collectors.joining(", "));
        yield "tuple<" + types + ">";
      }
      case LambdaNode lambda -> {
        final var types = new StringBuilder("fn<");
        for (int i = 0; i < lambda.parameters().size(); i++) {
          if (i > 0) types.append(", ");
          final var param = lambda.parameters().get(i);
          types.append(parameter(param, "int"));
        }
        if (!lambda.parameters().isEmpty()) types.append(", ");
        final var result = result(lambda);
        types.append(result != null ? result : "void");
        types.append(">");
        yield types.toString();
      }
      case RangeNode ignored -> "list<int>";
      case CaseExpressionNode cases -> {
        if (!cases.branches().isEmpty()) {
          var type = result(cases, cases.branches().getFirst());
          for (final var branch : cases.branches()) type = join(type, result(cases, branch));
          yield cases.hasFallback() ? join(type, infer(cases.fallback())) : type;
        }
        yield null;
      }
      case DoExpressionNode block -> {
        final var locals = new HashMap<String, String>();
        for (final var statement : block.statements()) {
          if (statement instanceof VariableDeclarationNode local && local.type() != null) {
            locals.put(local.name(), CTypes.text(local.type()));
          }
        }
        yield within(locals, () -> infer(block.expression()));
      }
      case ObjectCreationNode creation -> creation.type();
      case FieldAccessNode access -> {
        final var read = read(access);
        if (read != null) yield read;
        final var receiver = infer(access.receiver());
        final var declaration = context.structs().get(receiver);
        if (declaration != null) {
          for (final var field : declaration.fields()) {
            if (field.name().equals(access.field())) {
              yield CTypes.text(field.type());
            }
          }
        }
        yield null;
      }
      case BinaryExpressionNode binary -> {
        final var op = binary.operator();
        if ("==".equals(op)
            || "!=".equals(op)
            || "<".equals(op)
            || ">".equals(op)
            || "<=".equals(op)
            || ">=".equals(op)
            || "&&".equals(op)
            || "||".equals(op)
            || "in".equals(op)) {
          yield "boolean";
        }
        if ("+".equals(op)) {
          if (isStringLike(binary.left()) || isStringLike(binary.right())) yield "string";
        }
        final var left = infer(binary.left());
        final var right = infer(binary.right());
        if (CTypes.variable(right)) yield "?";
        yield "int".equals(left) && ("float".equals(right) || "uint".equals(right)) ? right : left;
      }
      default -> null;
    };
  }

  /** The type of a read through a type parameter, or null for other nodes. */
  private String read(final ASTNode node) {
    final var types = context.registry() != null ? context.registry().read(node) : null;
    return types != null ? CTypes.text(types.getLast()) : null;
  }

  /** The type of the field at {@code path} below a value of {@code type}, or null. */
  private String field(final String type, final List<String> path) {
    var result = type;
    for (final var name : path) {
      final var struct = context.structs().get(result);
      if (struct == null) return null;
      result =
          struct.fields().stream()
              .filter(field -> field.name().equals(name))
              .map(field -> CTypes.text(field.type()))
              .findFirst()
              .orElse(null);
    }
    return result;
  }

  /** The function that {@code reference} uses as a value, or null. */
  private FunctionDeclarationNode function(final VariableReferenceNode reference) {
    final var name = reference.parts().getFirst();
    if (reference.hasPrefix()) {
      return context.registry() != null
          ? context.registry().function(reference.prefix(), name)
          : null;
    }
    if (context.variables().containsKey(name)) return null;
    final var own =
        context.currentModule() != null
            ? context.functions().get(context.mangle(context.currentModule(), name))
            : null;
    return own != null ? own : context.functions().get(name);
  }

  private static String signature(final FunctionDeclarationNode function) {
    return Stream.concat(
            function.parameters().stream().map(ParameterNode::type), Stream.of(function.returns()))
        .map(CTypes::text)
        .collect(Collectors.joining(", ", "fn<", ">"));
  }

  /** The type of a value that is one of several expressions. */
  private String join(final List<ASTNode> nodes) {
    return nodes.stream()
        .map(this::infer)
        .reduce(
            (first, second) ->
                first != null && second != null && CTypes.mixed(first, second)
                    ? "?"
                    : join(first, second))
        .orElse(null);
  }

  private String join(final String first, final String second) {
    if (first == null || "null".equals(first)) return CTypes.open(second) ? second : first;
    return CTypes.variable(second) && !"void".equals(first) ? second : first;
  }

  /** The type of a branch, whose pattern can hide variables. */
  private String result(final CaseExpressionNode cases, final CaseBranchNode branch) {
    if (!(branch.pattern() instanceof EnumPatternNode pattern)) return infer(branch.result());
    final var subject = infer(cases.subject());
    final var names = new HashMap<String, String>();
    for (final var entry : context.enumerations().entrySet()) {
      if (context.enumerations().containsKey(subject) && !entry.getKey().equals(subject)) continue;
      for (final var variant : entry.getValue().variants()) {
        if (!variant.name().equals(pattern.variant())) continue;
        final var count = Math.min(variant.fields().size(), pattern.bindings().size());
        for (int i = 0; i < count; i++) {
          names.putIfAbsent(pattern.bindings().get(i), CTypes.text(variant.fields().get(i)));
        }
      }
    }
    return within(names, () -> infer(branch.result()));
  }

  String parameter(final ParameterNode parameter, final String other) {
    return parameter.type() != null
        ? CTypes.text(parameter.type())
        : context.parameters().getOrDefault(parameter, other);
  }

  /** The result type of a lambda, whose parameters are only known inside it. */
  String result(final LambdaNode lambda) {
    final var types = new HashMap<String, String>();
    for (final var item : lambda.parameters()) types.put(item.name(), parameter(item, null));
    return within(types, () -> infer(lambda.body()));
  }

  /** Run {@code query} with other types for some variables. A null type hides the variable. */
  private String within(final Map<String, String> types, final Supplier<String> query) {
    final var variables = context.variables();
    final var saved = new HashMap<>(variables);
    types.forEach(
        (name, type) -> {
          if (type != null) variables.put(name, type);
          else variables.remove(name);
        });
    try {
      return query.get();
    } finally {
      variables.clear();
      variables.putAll(saved);
    }
  }

  /** The result type of a call, with the type variables that the arguments determine replaced. */
  private String returns(final FunctionDeclarationNode function, final FunctionCallNode call) {
    final var type = CTypes.text(function.returns());
    final var bindings = bindings(function, call);
    return CTypes.open(type) ? substitute(type, bindings) : type;
  }

  private static String substitute(final String type, final Map<String, String> bindings) {
    return VARIABLE
        .matcher(type)
        .replaceAll(
            match -> Matcher.quoteReplacement(bindings.getOrDefault(match.group(), match.group())));
  }

  /**
   * What the arguments of a call say about the type variables of {@code function}. Lambdas come
   * last, because the other arguments determine the types of their parameters.
   */
  private Map<String, String> bindings(
      final FunctionDeclarationNode function, final FunctionCallNode call) {
    final var bindings = new HashMap<String, String>();
    final var count = Math.min(function.parameters().size(), call.arguments().size());
    for (int i = 0; i < count; i++) {
      final var type = function.parameters().get(i).type();
      if (!(call.arguments().get(i) instanceof LambdaNode) && CTypes.open(CTypes.text(type))) {
        bind(type, infer(call.arguments().get(i)), bindings);
      }
    }
    for (int i = 0; i < count; i++) {
      final var type = function.parameters().get(i).type();
      if (call.arguments().get(i) instanceof LambdaNode lambda) {
        final var text = CTypes.text(type);
        expect(lambda, substitute(text, bindings));
        if (!CTypes.open(text)) continue;
        bind(type, infer(lambda), bindings);
        // The result of the lambda can show that a variable stands for several types.
        expect(lambda, substitute(text, bindings));
        bind(type, infer(lambda), bindings);
      }
    }
    return bindings;
  }

  /** Give the parameters of a lambda without types those of the function type {@code type}. */
  void expect(final LambdaNode lambda, final String type) {
    final var types = context.params(type);
    for (int i = 0; i < lambda.parameters().size() && i < types.size() - 1; i++) {
      final var parameter = lambda.parameters().get(i);
      if (parameter.type() == null) context.parameters().put(parameter, types.get(i));
    }
  }

  private void bind(
      final TypeNode expected, final String actual, final Map<String, String> bindings) {
    if (expected == null || actual == null) return;
    if (expected.isVariable()) {
      if (!CTypes.unknown(actual)) {
        // Arguments of different types leave the variable open.
        bindings.merge(CTypes.text(expected), actual, (one, two) -> one.equals(two) ? one : "?");
      }
      return;
    }
    if (expected.isFunction() && !context.params(actual).isEmpty()) {
      final var parts = context.params(actual);
      final var count = Math.min(parts.size(), expected.parameters().size());
      for (int i = 0; i < count; i++) bind(expected.parameters().get(i), parts.get(i), bindings);
      return;
    }
    if (!actual.startsWith(expected.name() + "<")) return;
    final var parts =
        context.split(actual.substring(expected.name().length() + 1, actual.length() - 1));
    final var count = Math.min(parts.size(), expected.parameters().size());
    for (int i = 0; i < count; i++) bind(expected.parameters().get(i), parts.get(i), bindings);
  }

  /** The type of {@code abs}, {@code min} or {@code max}, or null for another function. */
  private String number(final FunctionCallNode call) {
    if (!List.of("abs", "min", "max").contains(call.name())
        || (call.hasPrefix()
            ? !"math".equals(call.prefix())
            : context.functions().containsKey(call.name()))) {
      return null;
    }
    final var types = call.arguments().stream().map(this::infer).toList();
    if (types.stream().anyMatch(CTypes::open)) return "?";
    return types.stream().allMatch("int"::equals) ? "int" : "float";
  }

  /**
   * The enum whose value {@code call} creates, or null for other calls. C has one name space for
   * all modules, so an enum of the current module comes before others with the same variant.
   */
  String owner(final FunctionCallNode call) {
    final var known = context.registry() != null ? context.registry().owner(call) : null;
    if (known != null) return known.name();
    final var qualified = call.hasPrefix() && context.registry() != null;
    final var candidates =
        qualified ? context.registry().enums(call.prefix()) : context.enumerations();
    String owner = null;
    for (final var entry : candidates.entrySet()) {
      final var declaration = entry.getValue();
      if (qualified && !declaration.isPublic()
          || declaration.variants().stream()
              .noneMatch(variant -> variant.name().equals(call.name()))) {
        continue;
      }
      final var local =
          context.currentModule() != null && context.imported().contains(entry.getKey());
      if (owner == null || local) owner = entry.getKey();
    }
    return owner;
  }

  /**
   * Type of a collection builtin whose result type follows from its argument, or {@code null}. The
   * SAFE wrappers in {@code collections} declare generic types such as {@code list<?T>}, which
   * would hide the element type.
   */
  private String derived(final FunctionCallNode call) {
    if (call.arguments().isEmpty()
        || (call.hasPrefix()
            ? !"collections".equals(call.prefix())
            : context.functions().containsKey(call.name()))) {
      return null;
    }
    return switch (call.name()) {
      case "append", "sort", "slice", "reverse", "unique" -> {
        final var type = infer(call.arguments().getFirst());
        yield type != null && type.startsWith("list<") ? type : null;
      }
      case "add", "union", "intersect", "difference", "remove" -> {
        final var type = infer(call.arguments().getFirst());
        yield CTypes.open(type) ? type : null;
      }
      case "keys" -> {
        final var type = infer(call.arguments().getFirst());
        yield type != null && type.startsWith("map<") ? "list<" + context.keyed(type) + ">" : null;
      }
      case "values" -> {
        final var type = infer(call.arguments().getFirst());
        yield type != null && type.startsWith("map<") ? "list<" + context.valued(type) + ">" : null;
      }
      default -> null;
    };
  }

  /** True when {@code node} is statically known to evaluate to a string. */
  boolean isStringLike(final ASTNode node) {
    if (node instanceof IndexAccessNode) return "string".equals(infer(node));
    if (node instanceof LiteralNode.StringLiteral) {
      return true;
    }
    if (node instanceof StringInterpolationNode) {
      return true;
    }
    if (node instanceof FunctionCallNode call) {
      if (context.closure(call)) return "string".equals(infer(call));
      final var name = call.name();
      if ("str".equals(name)
          || "substring".equals(name)
          || "trim".equals(name)
          || "upper".equals(name)
          || "lower".equals(name)
          || "replace".equals(name)
          || "charAt".equals(name)) {
        return true;
      }
    }
    if (node instanceof VariableReferenceNode) return "string".equals(infer(node));
    if (node instanceof BinaryExpressionNode bin && "+".equals(bin.operator())) {
      return isStringLike(bin.left()) || isStringLike(bin.right());
    }
    return node instanceof FunctionCallNode && "string".equals(infer(node));
  }
}
