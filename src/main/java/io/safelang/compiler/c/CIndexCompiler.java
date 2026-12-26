package io.safelang.compiler.c;

import io.safelang.ast.ASTNode;
import io.safelang.ast.IndexAccessNode;
import io.safelang.ast.IndexAssignmentNode;
import io.safelang.ast.VariableReferenceNode;
import java.util.ArrayList;
import java.util.List;

/**
 * Emits C code for SAFE index access ({@code container[index]}) and index assignment ({@code
 * container[index] = value}).
 *
 * <p>Both operations are type-aware: the runtime function chosen depends on the element type of the
 * container (list, tuple, or map keyed by int / float / string). For maps the put/get prefix is
 * selected by the map's key type and the cast is selected by the value type.
 *
 * <p>Stateless apart from the injected {@link CIndexContext}.
 */
final class CIndexCompiler {

  private final CIndexContext context;
  private final COwnership ownership;

  CIndexCompiler(final CIndexContext context, final COwnership ownership) {
    this.context = context;
    this.ownership = ownership;
  }

  String access(final IndexAccessNode node) {
    return ownership.part(
        node.container(),
        node,
        container -> ownership.reading(List.of(node.index()), () -> read(node, container), true));
  }

  private String read(final IndexAccessNode node, final String container) {
    final var type = type(node.container());
    if (CTypes.variable(type)) {
      return "safe_generic_index(" + container + ", " + key(node.index()) + ")";
    }
    if (CTypes.open(type) && type.startsWith("map<")) {
      return ownership.read(
          "safe_map_get(" + container + ", " + key(node.index()) + ")", context.valued(type));
    }
    final var index =
        ownership.value(
            node.index(), type != null && type.startsWith("map<") ? context.keyed(type) : "int");
    if (CTypes.open(type) && type.startsWith("list<")) {
      return ownership.read("safe_list_get(" + container + ", " + index + ")", context.inner(type));
    }

    // String indexing: s[i] returns a single-character string
    if ("string".equals(type)) return "safe_string_at(" + container + ", " + index + ")";
    if (type != null && type.startsWith("tuple<")) {
      final var element = context.tuple(type, node.index());
      return context.unwrap(container + ".elements[" + index + "]", element);
    }
    if (type != null && type.startsWith("map<")) return mapAccess(container, index, type);
    return ownership.unpack(
        "*safe_list_slot(" + container + ", " + index + ")", context.inner(type));
  }

  /** A map key as a generic value. */
  private String key(final ASTNode node) {
    return ownership.view(context.emit(node), context.infer(node));
  }

  private String type(final ASTNode container) {
    if (container instanceof VariableReferenceNode reference
        && !reference.hasPrefix()
        && !context.isConverted(container)) {
      final var type = context.path(reference.parts());
      if (type != null && !CTypes.variable(type)) return type;
    }
    return context.infer(container);
  }

  /**
   * Emit {@code root.field[i][j] = value}. The indices are evaluated from left to right, then the
   * value, and the root is read last. Each list or map on the way down is copied first unless this
   * variable is its only owner.
   */
  String assignment(final IndexAssignmentNode node) {
    final var builder = new StringBuilder("{ ");
    final var types = new ArrayList<String>();
    var type = type(node.container());
    for (int i = 0; i < node.indices().size(); i++) {
      types.add(type);
      final var map = isMap(type);
      declare(
          builder,
          map ? context.translate(CTypes.open(type) ? "?" : context.keyed(type)) : "int64_t",
          "__index" + i + "__",
          CTypes.open(type) && map
              ? ownership.own(node.indices().get(i), "?")
              : map
                  ? ownership.own(node.indices().get(i), context.keyed(type))
                  : ownership.value(node.indices().get(i), "int"));
      type = map ? context.valued(type) : context.inner(type);
    }
    if (CTypes.open(types.getLast())) type = "?";
    declare(builder, context.translate(type), "__value__", ownership.own(node.value(), type));

    var owner = "__owner0__";
    final var kind = isMap(types.getFirst()) ? "SAFEMap*" : "SAFEList*";
    if (context.isConverted(node.container())) {
      // The field has the type of a type parameter: its value is taken out and put back.
      final var parts = ((VariableReferenceNode) node.container()).parts();
      final var root = context.place(parts);
      final var declared = context.path(parts);
      final var value = context.convert(root, declared, types.getFirst());
      declare(builder, kind, owner, "safe_own(" + value + ")");
      builder.append(root).append(" = ");
      builder.append(context.convert(owner, types.getFirst(), declared)).append("; ");
    } else {
      final var root = context.emit(node.container());
      declare(builder, kind, owner, root + " = safe_own(" + root + ")");
    }
    for (int i = 1; i < types.size(); i++) {
      final var parent = types.get(i - 1);
      final var index = "__index" + (i - 1) + "__";
      final var slot =
          CTypes.open(parent)
              ? null
              : isMap(parent)
                  ? "safe_map_slot(" + find(owner, index, parent) + ")"
                  : "safe_list_slot(" + owner + ", " + index + ")";
      final var child = "__owner" + i + "__";
      declare(
          builder,
          isMap(types.get(i)) ? "SAFEMap*" : "SAFEList*",
          child,
          CTypes.open(parent)
              ? (isMap(parent) ? "safe_map_inner(" : "safe_list_inner(")
                  + owner
                  + ", "
                  + index
                  + ")"
              : "safe_own_slot(" + owner + ", " + slot + ")");
      owner = child;
    }

    final var last = "__index" + (types.size() - 1) + "__";
    // A map with open types takes over its key.
    final var open = CTypes.open(types.getLast());
    final var releases = new StringBuilder();
    for (int i = 0; i < types.size() - (open ? 1 : 0); i++) {
      if (!isMap(types.get(i))) continue;
      final var key = CTypes.open(types.get(i)) ? "?" : context.keyed(types.get(i));
      releases.append(ownership.release("__index" + i + "__", key));
    }
    if (open) {
      return builder
          .append(isMap(types.getLast()) ? "safe_map_put(" : "safe_list_put(")
          .append(owner)
          .append(", ")
          .append(last)
          .append(", __value__); ")
          .append(releases)
          .append("}")
          .toString();
    }
    builder.append(
        isMap(types.getLast())
            ? put(owner, last, "__value__", types.getLast())
            : "safe_list_store("
                + owner
                + ", "
                + last
                + ", "
                + ownership.pack("__value__", type)
                + ");");
    return builder.append(" ").append(releases).append("}").toString();
  }

  private static void declare(
      final StringBuilder builder, final String type, final String name, final String value) {
    builder.append(type).append(" ").append(name).append(" = ").append(value).append("; ");
  }

  private static boolean isMap(final String type) {
    return type != null && type.startsWith("map<");
  }

  /** The entry for a key, or NULL. */
  private String find(final String map, final String key, final String type) {
    final var finder =
        switch (context.keyed(type)) {
          case "int", "uint", "boolean" -> "safe_map_find_ikey";
          case "float" -> "safe_map_find_fkey";
          default -> "safe_map_find";
        };
    return finder + "(" + map + ", " + key + ")";
  }

  /** Emit the statement that stores an owned value under a key. */
  String put(final String map, final String key, final String value, final String type) {
    final var stored = context.valued(type);
    final var prefix = context.putter(context.keyed(type));
    if (ownership.isBoxed(stored) || context.isHeapRc(stored)) {
      return prefix
          + "ptr("
          + map
          + ", "
          + key
          + ", "
          + ownership.pack(value, stored)
          + ", "
          + ownership.kind(stored)
          + ");";
    }
    final var suffix =
        switch (stored) {
          case "float" -> "float";
          case "boolean" -> "bool";
          default -> "int";
        };
    return prefix + suffix + "(" + map + ", " + key + ", " + value + ");";
  }

  /** Emit a {@code map[key]} read; covers all stored value types. */
  private String mapAccess(final String container, final String index, final String type) {
    final var stored = context.valued(type);
    final var key = context.keyed(type);
    final var prefix = context.getter(key);
    if (ownership.isBoxed(stored)) {
      return ownership.unpack("*safe_map_slot(" + find(container, index, type) + ")", stored);
    }
    if (context.isHeapRc(stored) && !"string".equals(stored)) {
      return ownership.unpack(prefix + "ptr(" + container + ", " + index + ")", stored);
    }
    return switch (stored) {
      case "float" -> prefix + "float(" + container + ", " + index + ")";
      case "string" -> prefix + "str(" + container + ", " + index + ")";
      case "boolean" -> prefix + "bool(" + container + ", " + index + ")";
      default -> prefix + "int(" + container + ", " + index + ")";
    };
  }
}
