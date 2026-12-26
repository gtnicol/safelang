package io.safelang.compiler.c;

import io.safelang.ast.*;
import io.safelang.compiler.CompilerException;
import io.safelang.runtime.SAFEValue;
import java.util.ArrayList;
import java.util.StringJoiner;

/**
 * Emits the C code for SAFE collection literals: tuples, sets, lists, and maps. All four
 * constructions wrap GCC statement expressions ({@code ({ ... })}) around the runtime constructor
 * calls and per-element insertions, with type-aware boxing for the underlying {@code SAFEList*} /
 * {@code SAFEMap*} / {@code SAFESet*} / {@code SAFETuple} types.
 *
 * <p>Stateless apart from the injected {@link CCollectionContext}.
 */
final class CCollectionEmitter {

  private final CCollectionContext context;
  private final COwnership ownership;

  CCollectionEmitter(final CCollectionContext context, final COwnership ownership) {
    this.context = context;
    this.ownership = ownership;
  }

  String tuple(final TupleLiteralNode node) {
    if (node.elements().size() > SAFEValue.MAX_TUPLE_SIZE) {
      throw new CompilerException(
          "Tuple size "
              + node.elements().size()
              + " exceeds maximum of "
              + SAFEValue.MAX_TUPLE_SIZE,
          node.line(),
          node.column());
    }
    final var elements = node.elements();
    final var head =
        "(SAFETuple){.count="
            + elements.size()
            + (elements.size() > 16 ? ", .counted=0" : "")
            + ", .elements={";
    final var types = elements.stream().map(context::infer).toList();
    final var values = new ArrayList<String>();
    for (int i = 0; i < elements.size(); i++) {
      values.add(ownership.own(elements.get(i), types.get(i)));
    }
    return ownership.ordered(
        elements,
        values,
        parts -> {
          final var slots = new StringJoiner(", ", head, "}}");
          for (int i = 0; i < parts.size(); i++) {
            slots.add(context.wrap(parts.get(i), types.get(i)));
          }
          return slots.toString();
        });
  }

  String set(final SetLiteralNode node) {
    final var elements = node.elements();
    final var builder = new StringBuilder("({\n");
    context.indentInc();
    if (ownership.isManaged(context.infer(node))) {
      context.indent(builder);
      builder.append("SAFESet* __set__ = safe_set_new();\n");
      for (final var element : elements) {
        context.indent(builder);
        builder
            .append("safe_set_include(__set__, ")
            .append(ownership.own(element, "?"))
            .append(");\n");
      }
      context.indent(builder);
      builder.append("__set__;\n");
      context.indentDec();
      context.indent(builder);
      return builder.append("})").toString();
    }
    context.indent(builder);
    final var elementKind =
        elements.isEmpty() ? "0" : context.safeKindOf(context.infer(elements.getFirst()));
    if ("0".equals(elementKind)) {
      builder.append("SAFESet* __set__ = safe_set_new();\n");
    } else {
      builder.append("SAFESet* __set__ = safe_set_new_typed(").append(elementKind).append(");\n");
    }
    final var tagValue = elements.isEmpty() ? 0 : tag(context.infer(elements.getFirst()));
    context.indent(builder);
    builder.append("__set__->tag = ").append(tagValue).append(";\n");
    for (final var element : elements) {
      context.indent(builder);
      final var type = context.infer(element);
      final var code = ownership.own(element, type);
      builder.append("safe_set_add_mut(__set__, ").append(context.wrap(code, type)).append(");\n");
    }
    context.indent(builder);
    builder.append("__set__;\n");
    context.indentDec();
    context.indent(builder);
    builder.append("})");
    return builder.toString();
  }

  String list(final ListLiteralNode node) {
    final var builder = new StringBuilder();
    builder.append("({\n");

    context.indentInc();
    context.indent(builder);
    if (CTypes.open(context.infer(node))) {
      builder.append("SAFEList* __list__ = safe_list_new();\n");
      for (final var element : node.elements()) {
        context.indent(builder);
        builder
            .append("__list__ = safe_list_add(__list__, ")
            .append(ownership.own(element, "?"))
            .append(");\n");
      }
      context.indent(builder);
      builder.append("__list__;\n");
      context.indentDec();
      context.indent(builder);
      return builder.append("})").toString();
    }
    final var kind =
        node.elements().isEmpty() ? "0" : ownership.kind(context.infer(node.elements().getFirst()));
    if ("0".equals(kind)) {
      builder.append("SAFEList* __list__ = safe_list_new();\n");
    } else {
      builder.append("SAFEList* __list__ = safe_list_new_typed(").append(kind).append(");\n");
    }

    for (final var element : node.elements()) {
      final var type = context.infer(element);
      context.indent(builder);
      builder
          .append("safe_list_push(__list__, ")
          .append(ownership.pack(ownership.own(element, type), type))
          .append(");\n");
    }

    context.indent(builder);
    builder.append("__list__;\n");

    context.indentDec();
    context.indent(builder);
    builder.append("})");

    return builder.toString();
  }

  String map(final MapLiteralNode node) {
    final var builder = new StringBuilder();
    builder.append("({\n");

    context.indentInc();
    context.indent(builder);

    if (CTypes.open(context.infer(node))) {
      builder.append("SAFEMap* __map__ = safe_map_new();\n");
      for (final var entry : node.entries()) {
        context.indent(builder);
        builder
            .append("{ SAFEGeneric __key__ = ")
            .append(ownership.own(entry.key(), "?"))
            .append("; safe_map_put(__map__, __key__, ")
            .append(ownership.own(entry.value(), "?"))
            .append("); }\n");
      }
      context.indent(builder);
      builder.append("__map__;\n");
      context.indentDec();
      context.indent(builder);
      return builder.append("})").toString();
    }

    // Detect key + value kinds from the first entry so a typed map emits —
    // enabling retain-on-insert and dispose-with-children. Empty literals
    // fall through to the untyped constructor.
    var detectedKey = "string";
    String keyKind = "0";
    String valueKind = "0";
    if (!node.entries().isEmpty()) {
      final var sample = node.entries().getFirst().key();
      if (sample instanceof LiteralNode literal) {
        detectedKey =
            switch (literal) {
              case LiteralNode.IntLiteral ignored -> "int";
              case LiteralNode.UintLiteral ignored -> "int";
              case LiteralNode.BoolLiteral ignored -> "int";
              case LiteralNode.FloatLiteral ignored -> "float";
              case LiteralNode.StringLiteral ignored -> "string";
            };
      } else {
        detectedKey = context.infer(sample);
      }
      keyKind = context.safeKindOf(detectedKey);
      valueKind = ownership.kind(context.infer(node.entries().getFirst().value()));
    }
    if ("0".equals(keyKind) && "0".equals(valueKind)) {
      builder.append("SAFEMap* __map__ = safe_map_new();\n");
    } else {
      builder
          .append("SAFEMap* __map__ = safe_map_new_typed(")
          .append(keyKind)
          .append(", ")
          .append(valueKind)
          .append(");\n");
    }
    final var prefix = context.putter(detectedKey);

    for (final MapEntryNode entry : node.entries()) {
      final var type = context.infer(entry.value());
      final var kind = ownership.kind(type);
      final var counted = !"0".equals(kind) || ownership.isBoxed(type);
      final var suffix =
          counted
              ? "ptr"
              : switch (type) {
                case "float" -> "float";
                case "boolean" -> "bool";
                default -> "int";
              };
      final var value = ownership.own(entry.value(), type);
      context.indent(builder);
      builder.append("{ __auto_type __key__ = ").append(ownership.own(entry.key())).append("; ");
      builder.append(prefix).append(suffix).append("(__map__, __key__, ");
      builder.append(counted ? ownership.pack(value, type) + ", " + kind : value).append("); ");
      builder.append(ownership.release("__key__", context.infer(entry.key()))).append("}\n");
    }

    context.indent(builder);
    builder.append("__map__;\n");

    context.indentDec();
    context.indent(builder);
    builder.append("})");

    return builder.toString();
  }

  /** Set element-tag value used by the runtime to dispatch insertion. */
  static int tag(final String type) {
    return switch (type) {
      case "float" -> 1;
      case "string" -> 2;
      case "boolean" -> 3;
      default -> 0;
    };
  }
}
