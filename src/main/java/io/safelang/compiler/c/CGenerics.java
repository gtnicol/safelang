package io.safelang.compiler.c;

import io.safelang.ast.ASTNode;
import io.safelang.compiler.CompilerException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Moves values between types with and without type variables. In C, a value of type {@code ?T} is a
 * {@code SAFEGeneric}: the description of its type and a slot, which is encoded like a list
 * element. This class writes the descriptions and is the only one that decides how a value is
 * converted.
 */
final class CGenerics {

  private final CGenericContext context;
  private final COwnership ownership;
  private final Map<String, String> descriptions = new HashMap<>();
  private final Map<String, String> adapters = new HashMap<>();

  CGenerics(final CGenericContext context, final COwnership ownership) {
    this.context = context;
    this.ownership = ownership;
  }

  /** The address of the description of {@code type}. */
  String describe(final String type) {
    if (CTypes.variable(type)) return "&safe_type_any";
    final var name = CTypes.canonical(type);
    switch (name) {
      case "int", "uint", "float", "string", "boolean", "bytes", "void":
        return "&safe_type_" + name;
      case "list", "set":
        return describe(name + "<?>");
      case "map":
        return describe("map<?,?>");
      default:
        break;
    }
    final var existing = descriptions.get(name);
    if (existing != null) return existing;
    final var id = "safe_type__" + descriptions.size();
    descriptions.put(name, "&" + id);
    context.define(
        "static const SAFEType " + id + ";",
        "static const SAFEType " + id + " = {" + members(name, id) + "};");
    return "&" + id;
  }

  private String members(final String name, final String id) {
    final var common = ", .open = " + CTypes.open(name) + ", .name = \"" + name + "\"";
    if (name.startsWith("list<")) {
      return ".tag = SAFE_TYPE_LIST, .kind = SAFE_KIND_LIST"
          + common
          + ", .element = "
          + describe(arguments(name).getFirst());
    }
    if (name.startsWith("set<")) {
      return ".tag = SAFE_TYPE_SET, .kind = SAFE_KIND_SET"
          + common
          + ", .element = "
          + describe(arguments(name).getFirst());
    }
    if (name.startsWith("map<")) {
      return ".tag = SAFE_TYPE_MAP, .kind = SAFE_KIND_MAP"
          + common
          + ", .key = "
          + describe(arguments(name).getFirst())
          + ", .element = "
          + describe(arguments(name).getLast());
    }
    if (name.startsWith("tuple<")) {
      final var fields = arguments(name);
      context.define(
          "",
          fields.stream()
              .map(this::describe)
              .collect(
                  Collectors.joining(
                      ", ", "static const SAFEType* const " + id + "_fields[] = {", "};")));
      return ".tag = SAFE_TYPE_TUPLE, .kind = SAFE_KIND_TUPLE"
          + common
          + ", .fields = "
          + id
          + "_fields, .count = "
          + fields.size();
    }
    if (name.startsWith("fn<") || "fn".equals(name)) {
      return ".tag = SAFE_TYPE_FUNCTION, .kind = SAFE_KIND_CLOSURE" + common;
    }
    final var struct = context.structs().containsKey(name);
    if (!struct && !context.enumerations().containsKey(name)) {
      throw new CompilerException("The C backend does not know the type '" + name + "'");
    }
    final var read = ownership.unpack("slot", name);
    context.define(
        "static char* " + id + "_text(void* slot);",
        "static char* "
            + id
            + "_text(void* slot) {\n    return "
            + context.stringify(read, name)
            + ";\n}");
    context.define("static bool " + id + "_equals(void* left, void* right);", equality(name, id));
    return (struct
            ? ".tag = SAFE_TYPE_OBJECT, .kind = SAFE_KIND_OBJECT"
            : ".tag = SAFE_TYPE_ENUM, .kind = SAFE_KIND_ENUM")
        + common
        + ", .text = "
        + id
        + "_text, .equals = "
        + id
        + "_equals";
  }

  private String equality(final String name, final String id) {
    final var type = context.translate(name).replace("*", "");
    final var body =
        new StringBuilder("static bool " + id + "_equals(void* left, void* right) {\n");
    body.append("    ").append(type).append("* a = (").append(type).append("*)left;\n");
    body.append("    ").append(type).append("* b = (").append(type).append("*)right;\n");
    final var struct = context.structs().get(name);
    if (struct != null) {
      for (final var field : struct.fields()) {
        compare(body, "->" + context.user(field.name()), CTypes.text(field.type()));
      }
      return body.append("    return true;\n}").toString();
    }
    body.append("    if (a == b) return true;\n");
    body.append("    if (!a || !b || a->tag != b->tag) return false;\n    switch (a->tag) {\n");
    for (final var variant : context.enumerations().get(name).variants()) {
      body.append("    case ").append(name).append("_").append(variant.name()).append(":\n");
      for (int i = 0; i < variant.fields().size(); i++) {
        compare(body, "->data." + variant.name() + "._" + i, CTypes.text(variant.fields().get(i)));
      }
      body.append("    break;\n");
    }
    return body.append("    }\n    return true;\n}").toString();
  }

  private void compare(final StringBuilder body, final String member, final String type) {
    body.append("    if (!safe_generic_equals(")
        .append(view("a" + member, type))
        .append(", ")
        .append(view("b" + member, type))
        .append(")) return false;\n");
  }

  /**
   * A generic value that borrows the value of the C variable, field or call {@code place}. It is
   * valid as long as that place or the block of the call exists.
   */
  String view(final String place, final String type) {
    if (CTypes.variable(type)) return place;
    return "safe_generic_of("
        + describe(type)
        + ", "
        + (ownership.isBoxed(type) ? address(place, type) : ownership.pack(place, type))
        + ")";
  }

  /** The address of {@code place}, or of a copy if it is the result of a call. */
  private String address(final String place, final String type) {
    return place.endsWith(")")
        ? "(void*)(" + context.translate(type) + "[]){" + place + "}"
        : "(void*)&" + place;
  }

  /** Convert an owned value. The result is owned. */
  String convert(final String code, final String from, final String to) {
    if (!CTypes.differ(from, to)) return code;
    if (from == null) {
      throw new CompilerException("The C backend cannot determine the type of a generic value");
    }
    if ("void".equals(from)) return "({ " + code + "; safe_generic_void(); })";
    if (from.startsWith("fn<") && to.startsWith("fn<")) return adapt(code, from, to);
    final var value =
        CTypes.variable(from)
            ? code
            : "safe_generic_of(" + describe(from) + ", " + ownership.pack(code, from) + ")";
    if (CTypes.variable(to)) return value;
    final var slot = "safe_generic_convert(" + value + ", " + describe(to) + ")";
    if (!ownership.isBoxed(to)) return ownership.unpack(slot, to);
    final var type = context.translate(to);
    return "({ "
        + type
        + "* __box__ = ("
        + type
        + "*)"
        + slot
        + "; "
        + type
        + " __value__ = *__box__; "
        + ownership.retain("__value__", to)
        + "safe_release(__box__); __value__; })";
  }

  /**
   * Wrap a function value whose C signature does not match. The wrapper converts the arguments and
   * the result.
   */
  private String adapt(final String code, final String from, final String to) {
    final var key = CTypes.canonical(from) + ">" + CTypes.canonical(to);
    var name = adapters.get(key);
    if (name == null) {
      name = "__adapter_" + adapters.size();
      adapters.put(key, name);
      adapter(name, context.params(from), context.params(to));
    }
    return "safe_closure_adapt((void*)" + name + ", " + code + ")";
  }

  private void adapter(final String name, final List<String> inner, final List<String> outer) {
    final var count = outer.size() - 1;
    if (inner.size() != outer.size()) {
      throw new CompilerException("A function value has the wrong number of parameters");
    }
    final var parameters = new ArrayList<String>();
    final var types = new ArrayList<String>();
    final var body = new StringBuilder("    SAFEClosure* __f__ = ((SAFEClosure**)__ctx)[0];\n");
    final var arguments = new StringBuilder();
    final var releases = new StringBuilder();
    for (int i = 0; i < count; i++) {
      final var type = context.translate(inner.get(i));
      parameters.add(context.translate(outer.get(i)) + " __p" + i + "__");
      types.add(type);
      body.append("    ").append(type).append(" __a").append(i).append("__ = ");
      body.append(
          convert(ownership.retained("__p" + i + "__", outer.get(i)), outer.get(i), inner.get(i)));
      body.append(";\n");
      arguments.append("__a").append(i).append("__, ");
      releases.append(ownership.release("__a" + i + "__", inner.get(i)));
    }
    parameters.add("void* __ctx");
    types.add("void*");
    final var given = context.translate(inner.getLast());
    final var wanted = context.translate(outer.getLast());
    final var call =
        "(("
            + given
            + "(*)("
            + String.join(", ", types)
            + "))__f__->fn)("
            + arguments
            + "__f__->context)";
    if ("void".equals(given)) {
      body.append("    ").append(call).append(";\n    ").append(releases).append("\n");
      if (!"void".equals(wanted)) body.append("    return safe_generic_void();\n");
    } else {
      body.append("    ").append(given).append(" __r__ = ").append(call).append(";\n    ");
      body.append(releases).append("\n");
      if ("void".equals(wanted)) {
        body.append("    ").append(ownership.release("__r__", inner.getLast())).append("\n");
      } else {
        body.append("    return ")
            .append(convert("__r__", inner.getLast(), outer.getLast()))
            .append(";\n");
      }
    }
    final var signature =
        "static " + wanted + " " + name + "(" + String.join(", ", parameters) + ")";
    context.define(signature + ";", signature + " {\n" + body + "}");
  }

  /**
   * A call of a builtin whose arguments contain type variables, the first of them of type {@code
   * type}, or null if the code for other types is right for them too.
   */
  String builtin(final String name, final List<ASTNode> arguments, final String type) {
    return switch (name) {
      case "println" ->
          ownership.consume(
              arguments.getFirst(),
              view -> "safe_print_take(safe_generic_text(" + view + "), \"\\n\")");
      case "print" ->
          ownership.consume(
              arguments.getFirst(),
              view -> "safe_print_take(safe_generic_text(" + view + "), \"\")");
      case "str" -> ownership.inspect(arguments, views -> call("safe_generic_text", views));
      case "typeof" -> ownership.inspect(arguments, views -> call("safe_generic_typeof", views));
      case "len", "size" ->
          CTypes.variable(type)
              ? ownership.inspect(arguments, views -> call("safe_generic_len", views))
              : null;
      case "contains" ->
          ownership.inspect(
              arguments,
              views -> call("safe_generic_in", List.of(views.getLast(), views.getFirst())));
      case "abs" -> ownership.inspect(arguments, views -> call("safe_generic_abs", views));
      case "min", "max" ->
          ownership.inspect(arguments, views -> call("safe_generic_" + name, views));
      case "sort" -> ownership.inspect(arguments, views -> call("safe_list_ordered", views));
      case "keys" ->
          ownership.inspect(arguments, views -> "safe_map_list(" + slot(views, 0) + ", true)");
      case "values" ->
          ownership.inspect(arguments, views -> "safe_map_list(" + slot(views, 0) + ", false)");
      case "add" ->
          ownership.inspect(
              arguments.subList(0, 1),
              views ->
                  "({ SAFESet* __set__ = safe_set_combine("
                      + slot(views, 0)
                      + ", NULL, 'u'); safe_set_include(__set__, "
                      + ownership.own(arguments.getLast(), "?")
                      + "); __set__; })");
      case "union", "intersect", "difference" ->
          ownership.inspect(
              arguments,
              views ->
                  "safe_set_combine("
                      + slot(views, 0)
                      + ", "
                      + slot(views, 1)
                      + ", '"
                      + name.charAt(0)
                      + "')");
      default -> null;
    };
  }

  private static String call(final String function, final List<String> arguments) {
    return function + "(" + String.join(", ", arguments) + ")";
  }

  private static String slot(final List<String> views, final int index) {
    return "(" + views.get(index) + ").slot";
  }

  private List<String> arguments(final String type) {
    return context.split(type.substring(type.indexOf('<') + 1, type.length() - 1));
  }
}
