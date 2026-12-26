package io.safelang.compiler.c;

import io.safelang.ast.ASTNode;
import io.safelang.ast.BinaryExpressionNode;
import io.safelang.ast.CaseExpressionNode;
import io.safelang.ast.DoExpressionNode;
import io.safelang.ast.FieldAccessNode;
import io.safelang.ast.FunctionCallNode;
import io.safelang.ast.IfExpressionNode;
import io.safelang.ast.IndexAccessNode;
import io.safelang.ast.LambdaNode;
import io.safelang.ast.ListLiteralNode;
import io.safelang.ast.LiteralNode;
import io.safelang.ast.MapLiteralNode;
import io.safelang.ast.ObjectCreationNode;
import io.safelang.ast.RangeNode;
import io.safelang.ast.SetLiteralNode;
import io.safelang.ast.StringInterpolationNode;
import io.safelang.ast.TraversingASTVisitor;
import io.safelang.ast.TupleLiteralNode;
import io.safelang.ast.UnaryExpressionNode;
import io.safelang.ast.VariableReferenceNode;
import io.safelang.ast.Writes;
import io.safelang.compiler.CompilerException;
import io.safelang.compiler.Handover;
import io.safelang.runtime.BuiltinRegistry;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * Decides who holds each reference to a counted block in generated C.
 *
 * <p>Every place that keeps a value (a variable, field, element, argument, capture or result) holds
 * its own reference to each block the value names. {@link #own} emits an expression together with
 * such a reference. A block is therefore safe to write to exactly when its count is one, which is
 * what {@code safe_own} checks at run time.
 *
 * <p>Loop variables, pattern variables, lambda parameters and unpacked captures borrow instead.
 * Code that writes to one of them retains it first.
 */
final class COwnership {

  /** What the arms of a conditional produce: an owned value, or the next value of a target. */
  private record Arm(List<String> parts, String code, String type) {}

  private final COwnershipContext context;
  private final Map<ASTNode, Arm> arms = new IdentityHashMap<>();
  private final Set<ASTNode> moved = Collections.newSetFromMap(new IdentityHashMap<>());
  private int counter;

  COwnership(final COwnershipContext context) {
    this.context = context;
  }

  /** The C expressions of every counted reference inside a value of {@code type}. */
  List<String> references(final String value, final String type) {
    if (type == null) return List.of();
    if (CTypes.variable(type)) return List.of("safe_generic_block(" + value + ")");
    if (context.isHeap(type)) return List.of(value);
    final var result = new ArrayList<String>();
    final var struct = context.structs().get(type);
    if (struct != null) {
      for (final var field : struct.fields()) {
        result.addAll(
            references(value + "." + context.user(field.name()), CTypes.text(field.type())));
      }
    }
    final var elements = elements(type);
    for (int i = 0; i < elements.size(); i++) {
      if (isCounted(elements.get(i))) result.add(value + ".elements[" + i + "].ptr_val");
    }
    if (isEnum(type)) {
      for (final var variant : context.enumerations().get(type).variants()) {
        for (int i = 0; i < variant.fields().size(); i++) {
          final var field = value + ".data." + variant.name() + "._" + i;
          for (final var reference : references(field, CTypes.text(variant.fields().get(i)))) {
            result.add(
                "("
                    + value
                    + ".tag == "
                    + type
                    + "_"
                    + variant.name()
                    + " ? (void*)"
                    + reference
                    + " : NULL)");
          }
        }
      }
    }
    return result;
  }

  /** True for a value that a tuple stores as a pointer to a counted block. */
  private boolean isCounted(final String type) {
    return context.isHeap(type) || isBoxed(type);
  }

  /** True for an enum without a recursive variant, which is a C value and not a pointer. */
  boolean isEnum(final String type) {
    return context.enumerations().containsKey(type) && !context.isHeap(type);
  }

  /** True for types that C cannot compare or print directly. */
  boolean isCompound(final String type) {
    return type != null && !"string".equals(type) && (isBoxed(type) || context.isHeap(type));
  }

  /** True for collections that only the functions for generic values can read and write. */
  boolean isManaged(final String type) {
    return CTypes.open(type)
        || type != null
            && type.startsWith("set<")
            && isCompound(type.substring(4, type.length() - 1).trim());
  }

  /** The C variable or scalar expression {@code code} as a borrowed generic value. */
  String view(final String code, final String type) {
    return context.view(code, type);
  }

  /** The C condition that the generic value {@code code} has the type {@code type}. */
  String has(final String code, final String type) {
    return code + ".type == " + context.describe(type);
  }

  /** The value of {@code node}, which must be a scalar or string of type {@code type}. */
  String value(final ASTNode node, final String type) {
    final var code = context.emit(node);
    if (!CTypes.variable(context.infer(node))) return code;
    return unpack("safe_generic_expect(" + code + ", " + context.describe(type) + ")", type);
  }

  /** Statements that add a reference to every block {@code value} names. */
  String retain(final String value, final String type) {
    return each("safe_retain", value, type);
  }

  /** Statements that drop the references {@code value} holds. */
  String release(final String value, final String type) {
    return each("safe_release", value, type);
  }

  private String each(final String function, final String value, final String type) {
    if (CTypes.variable(type)) {
      return function.replace("safe_", "safe_generic_") + "(" + value + "); ";
    }
    final var builder = new StringBuilder();
    for (final var reference : references(value, type)) {
      builder.append(function).append("(").append(reference).append("); ");
    }
    return builder.toString();
  }

  /** The value of {@code node}, with a reference that the receiver takes over. */
  String own(final ASTNode node) {
    return own(node, context.infer(node));
  }

  String own(final ASTNode node, final String type) {
    if (node instanceof LambdaNode lambda) context.expect(lambda, type);
    final var empty = isEmptyLiteral(node) ? context.empty(type) : null;
    if (empty == null && CTypes.differ(context.infer(node), type)) {
      if (branches(node)) return through(node, new Arm(null, null, type));
      final var from = context.infer(node);
      if (from == null) {
        throw new CompilerException(
            "The C backend cannot determine the type of a generic value",
            node.line(),
            node.column());
      }
      return context.convert(own(node, from), from, type);
    }
    if (empty != null) return empty;
    if (references("", type).isEmpty() || node instanceof LiteralNode) return context.emit(node);
    if (branches(node)) return through(node, new Arm(null, null, type));
    final var code = context.emit(node);
    return fresh(node) ? code : retained(code, type);
  }

  /** {@code code}, a borrowed value, with a reference of its own. */
  String retained(final String code, final String type) {
    if (context.isHeap(type)) return "((" + context.translate(type) + ")safe_retain(" + code + "))";
    final var retains = retain("__own__", type);
    if (retains.isEmpty()) return code;
    return "({ " + context.translate(type) + " __own__ = " + code + "; " + retains + "__own__; })";
  }

  /**
   * True for a value that no variable, field or element holds. Code that only reads it has to
   * release it afterwards.
   */
  boolean isTemporary(final ASTNode node) {
    return !references("", context.infer(node)).isEmpty() && (fresh(node) || branches(node));
  }

  /** True when {@link #arm} gives the parts of {@code node} references of their own. */
  boolean isOwned(final ASTNode node) {
    return arms.containsKey(node);
  }

  /**
   * Read a part of {@code source}. The part of a temporary, or of a variable that the index writes
   * to, gets references of its own before the whole is released.
   */
  String part(final ASTNode source, final ASTNode node, final UnaryOperator<String> read) {
    if (!detached(source, node)) return read.apply(context.emit(source));
    final var type = context.infer(source);
    final var name = "__whole" + counter++ + "__";
    return "({ "
        + context.translate(type)
        + " "
        + name
        + " = "
        + own(source, type)
        + "; __auto_type __part__ = "
        + read.apply(name)
        + "; "
        + (isCreated(node) ? "" : retain("__part__", context.infer(node)))
        + release(name, type)
        + "__part__; })";
  }

  private boolean detached(final ASTNode source, final ASTNode node) {
    return context.infer(node) != null
        && (isTemporary(source)
            || node instanceof IndexAccessNode access
                && Writes.change(source, List.of(access.index())));
  }

  /**
   * Emit {@code body}, which reads the values of {@code nodes}. A value that nothing else holds is
   * released afterwards. The same applies to one that is read before a later node could change it.
   */
  String reading(final List<ASTNode> nodes, final Supplier<String> body, final boolean result) {
    final var builder = new StringBuilder("({ ");
    final var releases = new StringBuilder();
    final var bound = new ArrayList<ASTNode>();
    for (int i = 0; i < nodes.size(); i++) {
      final var node = nodes.get(i);
      if (context.isBound(node) || !isKept(nodes, i)) continue;
      final var type = context.infer(node);
      final var name = "__read" + counter++ + "__";
      builder.append(type == null ? "__auto_type" : context.translate(type));
      builder.append(" ").append(name).append(" = ").append(own(node, type)).append("; ");
      releases.append(release(name, type));
      context.bind(node, name);
      bound.add(node);
    }
    final String code;
    try {
      code = body.get();
    } finally {
      bound.forEach(node -> context.bind(node, null));
    }
    if (bound.isEmpty() || code == null) return code;
    if (releases.isEmpty()) return builder.append(code).append("; })").toString();
    if (!result) return builder.append(code).append("; ").append(releases).append("})").toString();
    return builder
        .append("__auto_type __seen__ = ")
        .append(code)
        .append("; ")
        .append(releases)
        .append("__seen__; })")
        .toString();
  }

  /**
   * True if the value of a node has to be kept while the values of {@code nodes} are read. C does
   * not say which operand is evaluated first, so one that acts must be done before the next.
   */
  private boolean isKept(final List<ASTNode> nodes, final int index) {
    final var node = nodes.get(index);
    final var later = nodes.subList(index + 1, nodes.size());
    return isTemporary(node)
        || !(node instanceof LiteralNode)
            && !later.isEmpty()
            && (acts(node) || later.stream().anyMatch(this::acts));
  }

  /**
   * Emit {@code body} with the {@code values} of {@code nodes}, which it takes over. If one of the
   * nodes acts, the values are calculated from left to right first.
   */
  String ordered(
      final List<ASTNode> nodes,
      final List<String> values,
      final Function<List<String>, String> body) {
    if (nodes.size() < 2 || nodes.stream().noneMatch(this::acts)) return body.apply(values);
    final var builder = new StringBuilder("({ ");
    final var names = new ArrayList<String>();
    for (final var value : values) {
      names.add("__part" + counter++ + "__");
      builder.append("__auto_type ").append(names.getLast()).append(" = ").append(value);
      builder.append("; ");
    }
    return builder.append(body.apply(names)).append("; })").toString();
  }

  /** True if evaluating {@code node} can write to a variable or do something visible. */
  boolean acts(final ASTNode node) {
    final var found = new boolean[1];
    node.accept(
        new TraversingASTVisitor<Void>() {
          @Override
          public Void visitFunctionCall(final FunctionCallNode call) {
            if (context.closure(call)
                || context.callee(call) != null
                || BuiltinRegistry.isBuiltin(call.name()) && !BuiltinRegistry.isPure(call.name())) {
              found[0] = true;
            }
            return super.visitFunctionCall(call);
          }

          @Override
          public Void visitDoExpression(final DoExpressionNode block) {
            found[0] = true;
            return null;
          }
        });
    return found[0];
  }

  /** Evaluate {@code node} for its effects only. */
  String discard(final ASTNode node) {
    if (node instanceof IfExpressionNode choice && !choice.hasOtherwise()) {
      return "if (" + value(choice.condition(), "boolean") + ") { " + discard(choice.then()) + " }";
    }
    if (!isTemporary(node)) return context.emit(node) + ";";
    final var type = context.infer(node);
    return "{ "
        + context.translate(type)
        + " __unused__ = "
        + own(node, type)
        + "; "
        + release("__unused__", type)
        + "}";
  }

  /** An argument of a call: owned, unless the caller's variable is handed over. */
  String argument(final FunctionCallNode call, final int index) {
    final var node = call.arguments().get(index);
    final var callee = context.callee(call);
    if (callee != null && index < callee.parameters().size()) {
      final var type = CTypes.text(callee.parameters().get(index).type());
      return moved.contains(node)
          ? context.convert(context.emit(node), context.infer(node), type)
          : own(node, type);
    }
    final var payload = context.payload(call, index);
    return payload != null ? own(node, payload) : own(node);
  }

  /** The result of one arm of {@code parent}, in the form the surrounding code asked for. */
  String arm(final ASTNode parent, final ASTNode child) {
    final var arm = arms.get(parent);
    if (arm == null) {
      final var type = context.infer(parent);
      return CTypes.differ(context.infer(child), type) ? own(child, type) : context.emit(child);
    }
    return arm.parts == null ? own(child, arm.type) : replace(child, arm);
  }

  /**
   * The next value of a variable or field, consuming the reference it holds now. A target that is
   * only passed on, as in {@code x = append(x, v)} or {@code x = f(x)}, is handed over without a
   * second reference, so the callee can write to it in place.
   */
  String replace(
      final ASTNode node, final List<String> parts, final String code, final String type) {
    return replace(node, new Arm(parts, code, type));
  }

  private String replace(final ASTNode node, final Arm target) {
    if (same(node, target)) return target.code;
    if (branches(node) && !Handover.shadows(node, target.parts.getFirst()))
      return through(node, target);
    if (extendsTarget(node, target)) {
      final var call = (FunctionCallNode) node;
      final var arguments = call.arguments();
      return extend(
          replace(arguments.getFirst(), target), arguments.get(1), target.type, call.hasPrefix());
    }
    if (joinsTarget(node, target)) {
      final var added = new ArrayList<ASTNode>();
      var text = node;
      while (text instanceof BinaryExpressionNode sum) {
        added.addFirst(sum.right());
        text = sum.left();
      }
      return reading(
          added.stream().anyMatch(this::acts) ? added : List.of(),
          () ->
              added.stream()
                  .map(context::render)
                  .reduce(
                      target.code, (all, part) -> "safe_string_take(" + all + ", " + part + ")"),
          true);
    }
    if (node instanceof FunctionCallNode call && context.callee(call) != null) {
      for (final var argument : call.arguments()) {
        if (same(argument, target)
            && !context.isConverted(argument)
            && Handover.mentions(node, target.parts.getFirst()) == 1) {
          moved.add(argument);
          try {
            return context.convert(context.emit(node), context.infer(node), target.type);
          } finally {
            moved.remove(argument);
          }
        }
      }
    }
    return "({ "
        + context.translate(target.type)
        + " __next__ = "
        + own(node, target.type)
        + "; "
        + release(target.code, target.type)
        + "__next__; })";
  }

  /** The builtin {@code append(list, value)}. */
  String append(final List<ASTNode> arguments) {
    final var list = arguments.getFirst();
    final var type = CTypes.variable(context.infer(list)) ? "list<?>" : context.infer(list);
    return extend(own(list, type), arguments.get(1), type, false);
  }

  private String extend(
      final String list, final ASTNode value, final String type, final boolean checked) {
    if (!acts(value)) return add(list, value, type, checked);
    final var name = "__list" + counter++ + "__";
    return "({ SAFEList* " + name + " = " + list + "; " + add(name, value, type, checked) + "; })";
  }

  private String add(
      final String list, final ASTNode value, final String type, final boolean checked) {
    final var element = type != null && type.startsWith("list<") ? context.inner(type) : null;
    if (CTypes.open(element)) {
      return "safe_list_add(" + list + ", " + element(value, "?", checked) + ")";
    }
    final var stored = element == null || "null".equals(element) ? context.infer(value) : element;
    return "safe_list_extend("
        + list
        + ", "
        + pack(element(value, stored, checked), stored)
        + ", "
        + kind(stored)
        + ")";
  }

  /** A value to append, owned. A call through the module does not take NaN. */
  private String element(final ASTNode value, final String type, final boolean checked) {
    final var code = own(value, type);
    if (checked && "float".equals(type))
      return "safe_float_accept(" + code + ", \"collections:append\")";
    if (checked && CTypes.variable(type))
      return "safe_generic_accept(" + code + ", \"collections:append\")";
    return code;
  }

  private String through(final ASTNode node, final Arm arm) {
    arms.put(node, arm);
    try {
      return context.emit(node);
    } finally {
      arms.remove(node);
    }
  }

  /** True for expressions whose value is that of one of several, or one of their own, parts. */
  boolean branches(final ASTNode node) {
    if (context.isBound(node)) return false;
    return node instanceof IfExpressionNode choice && choice.hasOtherwise()
        || node instanceof DoExpressionNode
        || node instanceof CaseExpressionNode;
  }

  /** True when the expression already yields a reference for its receiver. */
  private boolean fresh(final ASTNode node) {
    if (context.isBound(node)) return false;
    return node instanceof FunctionCallNode
        || node instanceof ObjectCreationNode
        || node instanceof ListLiteralNode
        || node instanceof MapLiteralNode
        || node instanceof SetLiteralNode
        || node instanceof TupleLiteralNode
        || node instanceof LambdaNode
        || node instanceof RangeNode
        || node instanceof StringInterpolationNode
        || node instanceof BinaryExpressionNode
        || node instanceof UnaryExpressionNode
        || isCreated(node)
        || node instanceof IndexAccessNode index && detached(index.container(), index)
        || node instanceof FieldAccessNode field && detached(field.receiver(), field)
        || node instanceof VariableReferenceNode reference && context.isConstructor(reference);
  }

  static boolean isEmptyLiteral(final ASTNode node) {
    return node instanceof ListLiteralNode list && list.elements().isEmpty()
        || node instanceof MapLiteralNode map && map.entries().isEmpty()
        || node instanceof SetLiteralNode set && set.elements().isEmpty();
  }

  private static boolean same(final ASTNode node, final Arm target) {
    return Handover.reads(node, target.parts);
  }

  /**
   * True for {@code s + a + b} if {@code s} is the target, a string that the other operands do not
   * mention. It is then extended in place, unless something else refers to it.
   */
  private static boolean joinsTarget(final ASTNode node, final Arm target) {
    return "string".equals(target.type)
        && node instanceof BinaryExpressionNode sum
        && "+".equals(sum.operator())
        && Handover.mentions(sum.right(), target.parts.getFirst()) == 0
        && (same(sum.left(), target) || joinsTarget(sum.left(), target));
  }

  private boolean extendsTarget(final ASTNode node, final Arm target) {
    if (!(node instanceof FunctionCallNode call)
        || !"append".equals(call.name())
        || context.closure(call)
        || context.callee(call) != null
        || call.arguments().size() != 2
        || CTypes.variable(target.type)
        || call.hasPrefix() && !call.prefix().equals(BuiltinRegistry.module("append"))) {
      return false;
    }
    // The value is calculated while the list is already in use.
    final var name = target.parts.getFirst();
    final var value = call.arguments().getLast();
    if (Writes.of(value).contains(name)) return false;
    final var list = call.arguments().getFirst();
    // An inner append has already changed the list when the outer value is calculated.
    return same(list, target) || Handover.mentions(value, name) == 0 && extendsTarget(list, target);
  }

  /** True for C values that are too large for a slot and are stored behind a pointer. */
  boolean isBoxed(final String type) {
    return type != null
        && (CTypes.variable(type)
            || type.startsWith("tuple<")
            || "tuple".equals(type)
            || context.structs().containsKey(type)
            || isEnum(type));
  }

  /**
   * The SAFE_KIND_* constant of the blocks that hold elements of {@code type}, or "0" for scalars,
   * which have nothing to count.
   */
  String kind(final String type) {
    if (type == null) return context.kind(null);
    if (CTypes.variable(type) || context.structs().containsKey(type)) return "SAFE_KIND_OBJECT";
    return isEnum(type) ? "SAFE_KIND_ENUM" : context.kind(type);
  }

  /** Convert an owned value to a container slot. */
  String pack(final String code, final String type) {
    if ("float".equals(type)) return "safe_float_slot(" + code + ")";
    if (CTypes.variable(type)) return "safe_generic_box(" + code + ")";
    if (!isBoxed(type)) return "(void*)(" + code + ")";
    final var name = context.translate(type);
    final var struct = context.structs().containsKey(type);
    final var tagged = (struct || isEnum(type)) && !references("", type).isEmpty();
    return "({ "
        + name
        + "* __box__ = ("
        + name
        + "*)safe_alloc(sizeof("
        + name
        + "), "
        + (struct
            ? "SAFE_KIND_OBJECT"
            : type.startsWith("tuple") ? "SAFE_KIND_TUPLE" : "SAFE_KIND_ENUM")
        + ", "
        + (bitmap(type) & 0xFFFF)
        + "); "
        + (tagged ? "safe_header(__box__)->meta = (uint16_t)" + name + "_type_id; " : "")
        + "*__box__ = "
        + code
        + "; "
        + (elements(type).size() > 16 ? "__box__->counted = " + bitmap(type) + "ULL; " : "")
        + "(void*)__box__; })";
  }

  /** Read a container slot as a borrowed value. */
  String unpack(final String slot, final String type) {
    if ("float".equals(type)) return "safe_slot_float(" + slot + ")";
    if ("boolean".equals(type)) return "((" + slot + ") != NULL)";
    if ("uint".equals(type)) return "((uint64_t)" + slot + ")";
    if (isBoxed(type)) return "(*(" + context.translate(type) + "*)" + slot + ")";
    if ("string".equals(type) || context.isHeap(type)) {
      return "((" + context.translate(type) + ")" + slot + ")";
    }
    return "((int64_t)" + slot + ")";
  }

  /**
   * The element that the C expression {@code code} of type {@code SAFEGeneric} refers to, as a
   * value of type {@code type}. It is borrowed, except for tuples and functions, which are
   * converted.
   */
  String read(final String code, final String type) {
    if (CTypes.variable(type)) return code;
    if (!CTypes.open(type)) {
      return unpack("safe_generic_expect(" + code + ", " + context.describe(type) + ")", type);
    }
    return context.convert(isRebuilt(type) ? "safe_generic_retain(" + code + ")" : code, "?", type);
  }

  /** True for types that {@link #read} cannot borrow. */
  static boolean isRebuilt(final String type) {
    return CTypes.open(type) && (type.startsWith("tuple<") || type.startsWith("fn<"));
  }

  /**
   * A field of the {@code declared} type, read as a value of type {@code type} that replaces its
   * type parameters. It is borrowed unless {@link #isConverted}.
   */
  String field(final String code, final String declared, final String type) {
    if (!CTypes.differ(declared, type) || CTypes.variable(type)) return code;
    return isConverted(declared, type)
        ? context.convert(retained(code, declared), declared, type)
        : read(code, type);
  }

  /** True for collections, tuples and functions, whose elements may need another type too. */
  static boolean isConverted(final String declared, final String type) {
    return CTypes.differ(declared, type)
        && !CTypes.variable(type)
        && type.matches("(list|map|set|tuple|fn)\\b.*");
  }

  /** True if reading the element that {@code node} names creates a new value. */
  private boolean isCreated(final ASTNode node) {
    if (context.isConverted(node)) return true;
    if (!(node instanceof IndexAccessNode access)) return false;
    final var container = context.infer(access.container());
    if ("string".equals(container) || CTypes.variable(container)) return true;
    return container != null
        && (container.startsWith("list<") || container.startsWith("map<"))
        && isRebuilt(context.infer(node));
  }

  /**
   * Emit code that reads the values of {@code nodes} as generic values and gives a result of its
   * own. Temporaries are released afterwards.
   */
  String inspect(final List<ASTNode> nodes, final Function<List<String>, String> body) {
    return inspect(nodes, body, true);
  }

  /** Like {@link #inspect}, for a {@code body} without a result. */
  String consume(final ASTNode node, final Function<String, String> body) {
    return inspect(List.of(node), views -> body.apply(views.getFirst()), false);
  }

  private String inspect(
      final List<ASTNode> nodes, final Function<List<String>, String> body, final boolean result) {
    final var builder = new StringBuilder("({ ");
    final var releases = new StringBuilder();
    final var views = new ArrayList<String>();
    for (final var node : nodes) {
      final var type = isEmptyLiteral(node) ? open(node) : context.infer(node);
      if (type == null) {
        throw new CompilerException(
            "The C backend cannot determine the type of a generic value",
            node.line(),
            node.column());
      }
      final var name = "__view" + counter++ + "__";
      final var owned = isEmptyLiteral(node) || isKept(nodes, views.size());
      builder
          .append(context.translate(type))
          .append(" ")
          .append(name)
          .append(" = ")
          .append(owned ? own(node, type) : context.emit(node))
          .append("; ");
      if (owned) releases.append(release(name, type));
      views.add(context.view(name, type));
    }
    final var code = body.apply(views);
    if (releases.isEmpty()) return builder.append(code).append("; })").toString();
    if (!result) return builder.append(code).append("; ").append(releases).append("})").toString();
    return builder
        .append("__auto_type __seen__ = ")
        .append(code)
        .append("; ")
        .append(releases)
        .append("__seen__; })")
        .toString();
  }

  private static String open(final ASTNode node) {
    if (node instanceof MapLiteralNode) return "map<?, ?>";
    return node instanceof SetLiteralNode ? "set<?>" : "list<?>";
  }

  private long bitmap(final String type) {
    final var elements = elements(type);
    long bits = 0;
    for (int i = 0; i < elements.size(); i++) if (isCounted(elements.get(i))) bits |= 1L << i;
    return bits;
  }

  /** The element types of a tuple, or none for other types. */
  private static List<String> elements(final String type) {
    if (!type.startsWith("tuple<") || !type.endsWith(">")) return List.of();
    final var result = new ArrayList<String>();
    final var inner = type.substring(6, type.length() - 1);
    int depth = 0;
    int start = 0;
    for (int i = 0; i < inner.length(); i++) {
      final var letter = inner.charAt(i);
      if (letter == '<') depth++;
      else if (letter == '>') depth--;
      else if (letter == ',' && depth == 0) {
        result.add(inner.substring(start, i).trim());
        start = i + 1;
      }
    }
    result.add(inner.substring(start).trim());
    return result;
  }
}
