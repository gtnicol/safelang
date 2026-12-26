package io.safelang.compiler.c;

import io.safelang.ast.ASTNode;
import io.safelang.ast.DestructureNode;
import io.safelang.ast.ForStatementNode;
import io.safelang.ast.ListLiteralNode;
import io.safelang.ast.SetLiteralNode;
import io.safelang.ast.VariableDeclarationNode;
import io.safelang.ast.Writes;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/**
 * Emits C code for a SAFE {@code for ... in ...} loop.
 *
 * <p>The loop is type-aware: strings, sets, maps and lists each lower to a different fragment
 * because the underlying runtime exposes them as different C structures. The loop variable is
 * allocated as the appropriate C type for the inferred element type and bound into the surrounding
 * scope's variable map so subsequent statements in the body can reference it.
 *
 * <p>Stateless apart from the injected {@link CForContext}.
 */
final class CForCompiler {

  private final CForContext context;
  private final COwnership ownership;
  private int counter;

  CForCompiler(final CForContext context, final COwnership ownership) {
    this.context = context;
    this.ownership = ownership;
  }

  /**
   * Emit the statements of a loop body, then release what its variables hold at the end of each
   * iteration.
   */
  private void emitBody(final ForStatementNode node, final StringBuilder builder) {
    // Release heap-typed locals introduced by the body at the end
    // of each iteration. We only release variables that are top-level
    // declarations of the body — case bindings and
    // GCC-statement-expression locals live inside nested expressions and
    // are either already scoped by `({ ... })` braces or borrow from an
    // outer ref.
    final var bodyDecls = new ArrayList<String>();
    for (final ASTNode statement : node.body()) {
      if (statement instanceof VariableDeclarationNode decl) {
        bodyDecls.add(decl.name());
      } else if (statement instanceof DestructureNode tuple) {
        bodyDecls.addAll(tuple.names());
      }
    }
    final var snapshot = new HashMap<>(context.variables());
    // C does not let a variable of the body hide the loop variable without a block of its own.
    final var hides = bodyDecls.contains(node.variable());
    if (hides) line(builder, "{");
    for (final ASTNode statement : node.body()) {
      final var code = context.emit(statement);
      if (!code.trim().isEmpty()) {
        context.indent(builder);
        builder.append(code).append("\n");
      }
    }
    final var live = context.variables();
    for (final String name : bodyDecls) {
      final String type = live.get(name);
      if (type == null) continue;
      line(builder, ownership.release(context.user(name), type));
    }
    if (hides) line(builder, "}");
    live.keySet().removeIf(k -> !snapshot.containsKey(k) && !k.equals(node.variable()));
    live.putAll(snapshot); // a name of the body can hide one with another type
  }

  private void line(final StringBuilder builder, final String code) {
    if (code.isEmpty()) return;
    context.indent(builder);
    builder.append(code).append("\n");
  }

  String compile(final ForStatementNode node) {
    final var hidden = context.variables().get(node.variable());
    final var code = loop(node);
    if (hidden != null) context.variables().put(node.variable(), hidden);
    return code;
  }

  private String loop(final ForStatementNode node) {
    final var held = "__source" + counter++ + "__";
    final var builder = new StringBuilder();
    // The loop holds its own reference, so a write to the variable it iterates over makes a copy
    // and the loop keeps reading the starting value.
    final var source = ownership.own(node.iterable());

    // Detect string iteration
    if (isStringIterable(node.iterable())) {
      builder.append("{\n");
      context.indentInc();
      line(builder, "char* " + held + " = " + source + ";");
      line(
          builder,
          "for (int64_t __i__ = 0, __n__; __i__ < safe_string_len("
              + held
              + "); __i__ += __n__) {");
      context.indentInc();
      line(builder, "__n__ = safe_utf8_size(" + held + "[__i__]);");
      line(
          builder,
          "char* "
              + context.user(node.variable())
              + " = safe_string_part("
              + held
              + " + __i__, (size_t)__n__);");
      context.variables().put(node.variable(), "string");
      hold(node, builder, true);
      context.indentDec();
      line(builder, "}");
      line(builder, "safe_release(" + held + ");");
      context.indentDec();
      context.indent(builder);
      builder.append("}");
      return builder.toString();
    }

    // Detect set iteration
    if (isSetIterable(node.iterable())) {
      builder.append("{\n");
      context.indentInc();
      context.indent(builder);
      builder.append("SAFESet* ").append(held).append(" = ").append(source).append(";\n");
      context.indent(builder);
      builder
          .append("for (int64_t __i__ = 0; __i__ < ")
          .append(held)
          .append("->length; __i__++) {\n");
      context.indentInc();
      final var element = setElement(node.iterable());
      final var managed = ownership.isManaged(context.infer(node.iterable()));
      if (managed) {
        line(builder, declare(node, element, "safe_set_get(" + held + ", __i__)"));
      } else {
        context.indent(builder);
      }
      switch (managed ? "" : element) {
        case "":
          break;
        case "float":
          builder
              .append("double ")
              .append(context.user(node.variable()))
              .append(" = " + held + "->data[__i__].float_val;\n");
          break;
        case "string":
          builder
              .append("char* ")
              .append(context.user(node.variable()))
              .append(" = " + held + "->data[__i__].string_val;\n");
          break;
        default:
          builder
              .append("int64_t ")
              .append(context.user(node.variable()))
              .append(" = " + held + "->data[__i__].int_val;\n");
          break;
      }
      context.variables().put(node.variable(), element);
      hold(node, builder, COwnership.isRebuilt(context.variables().get(node.variable())));
      context.indentDec();
      context.indent(builder);
      builder.append("}\n");
      line(builder, "safe_release(" + held + ");");
      context.indentDec();
      context.indent(builder);
      builder.append("}");
      return builder.toString();
    }

    // Detect map iteration (iterates over keys)
    if (isMapIterable(node.iterable())) {
      builder.append("{\n");
      context.indentInc();
      context.indent(builder);
      final var key = context.keyed(context.infer(node.iterable()));
      builder.append("SAFEMap* __map__ = ").append(source).append(";\n");
      line(
          builder,
          "SAFEList* "
              + held
              + (CTypes.open(context.infer(node.iterable()))
                  ? " = safe_map_list(__map__, true);"
                  : " = safe_map_keys(__map__);"));
      line(builder, "safe_release(__map__);");
      context.indent(builder);
      builder
          .append("for (int64_t __i__ = 0; __i__ < ")
          .append(held)
          .append("->length; __i__++) {\n");
      context.indentInc();
      bind(builder, node, held, key);
      context.variables().put(node.variable(), key);
      hold(node, builder, COwnership.isRebuilt(context.variables().get(node.variable())));
      context.indentDec();
      context.indent(builder);
      builder.append("}\n");
      line(builder, "safe_release(" + held + ");");
      context.indentDec();
      context.indent(builder);
      builder.append("}");
      return builder.toString();
    }

    // List iteration
    builder.append("{\n");
    context.indentInc();

    context.indent(builder);
    builder.append("SAFEList* ").append(held).append(" = ").append(source).append(";\n");

    context.indent(builder);
    builder
        .append("for (int64_t __i__ = 0; __i__ < ")
        .append(held)
        .append("->length; __i__++) {\n");

    context.indentInc();
    final var element = listElement(node.iterable());
    bind(builder, node, held, element);
    context.variables().put(node.variable(), element);

    hold(node, builder, COwnership.isRebuilt(context.variables().get(node.variable())));

    context.indentDec();
    context.indent(builder);
    builder.append("}\n");
    line(builder, "safe_release(" + held + ");");

    context.indentDec();
    context.indent(builder);
    builder.append("}");

    return builder.toString();
  }

  /** Declare the loop variable as the current element of the list {@code held}. */
  private void bind(
      final StringBuilder builder,
      final ForStatementNode node,
      final String held,
      final String element) {
    if (CTypes.open(element)) {
      line(builder, declare(node, element, "safe_list_get(" + held + ", __i__)"));
      return;
    }
    line(
        builder,
        context.translate(element)
            + " "
            + context.user(node.variable())
            + " = "
            + ownership.unpack("((void**)" + held + "->data)[__i__]", element)
            + ";");
  }

  /** The declaration of a loop variable that is read from the generic value {@code code}. */
  private String declare(final ForStatementNode node, final String element, final String code) {
    return context.translate(element)
        + " "
        + context.user(node.variable())
        + " = "
        + ownership.read(code, element)
        + ";";
  }

  /**
   * Emit the body. The loop variable borrows its element unless {@code owned} is set, so it takes
   * references of its own when the body writes to it.
   */
  private void hold(final ForStatementNode node, final StringBuilder builder, final boolean owned) {
    final var variable = context.user(node.variable());
    final var element = context.variables().get(node.variable());
    final var written = Writes.of(node.body()).contains(node.variable());
    final var parts =
        owned || written ? ownership.references(variable, element) : List.<String>of();
    if (!owned && written) line(builder, ownership.retain(variable, element));
    emitBody(node, builder);
    if (!parts.isEmpty()) line(builder, ownership.release(variable, element));
  }

  private boolean isStringIterable(final ASTNode node) {
    return "string".equals(context.infer(node));
  }

  private boolean isSetIterable(final ASTNode node) {
    final var type = context.infer(node);
    return type != null && (type.startsWith("set<") || "set".equals(type));
  }

  private boolean isMapIterable(final ASTNode node) {
    final var type = context.infer(node);
    return type != null && (type.startsWith("map<") || "map".equals(type));
  }

  private String setElement(final ASTNode node) {
    final var type = context.infer(node);
    if (type != null && type.startsWith("set<") && type.endsWith(">")) {
      return type.substring(4, type.length() - 1).trim();
    }
    if (node instanceof SetLiteralNode set && !set.elements().isEmpty()) {
      final var element = context.infer(set.elements().getFirst());
      if (element != null) {
        return element;
      }
    }
    return "int";
  }

  private String listElement(final ASTNode node) {
    final var type = context.infer(node);
    if (type != null && type.startsWith("list<") && type.endsWith(">")) {
      return type.substring(5, type.length() - 1).trim();
    }
    if (node instanceof ListLiteralNode list && !list.elements().isEmpty()) {
      final var element = context.infer(list.elements().getFirst());
      if (element != null) {
        return element;
      }
    }
    return "int";
  }
}
