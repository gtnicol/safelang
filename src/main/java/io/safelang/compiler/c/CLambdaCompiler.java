package io.safelang.compiler.c;

import io.safelang.ast.*;
import java.util.Comparator;

final class CLambdaCompiler {

  private final CLambdaContext context;
  private final COwnership ownership;

  CLambdaCompiler(final CLambdaContext context, final COwnership ownership) {
    this.context = context;
    this.ownership = ownership;
  }

  String closure(final LambdaNode node) {
    if (!context.has(node)) {
      lambda(node);
    }
    final var name = context.name(node);
    final var captures = context.captures(node);

    if (captures.isEmpty()) {
      // Always boxed: unboxed SAFEClosure values leak their
      // captures array. For no-capture closures the box carries an empty
      // context but still participates in dispose-on-release uniformly.
      return "safe_closure_box(safe_closure_new((void*)"
          + name
          + ", NULL, "
          + node.parameters().size()
          + "))";
    }

    final var counted = captures.stream().filter(this::isCounted).count();
    final var builder = new StringBuilder("({\n");
    context.indent(builder);
    // The captures array is safe_alloc'd (KIND_RAW), so dispose_closure
    // can safe_release it after dropping each heap capture's refcount.
    builder
        .append("void** __captures__ = (void**)safe_alloc(")
        .append(captures.size())
        .append(" * sizeof(void*), SAFE_KIND_RAW, 0);\n");
    for (var index = 0; index < captures.size(); index++) {
      final var capture = captures.get(index);
      final var type = context.variables().get(capture);
      context.indent(builder);
      builder
          .append("__captures__[")
          .append(index)
          .append("] = ")
          .append(ownership.pack(ownership.retained(context.user(capture), type), type))
          .append(";\n");
    }
    context.indent(builder);
    // Always box: an unboxed SAFEClosure value has no
    // SAFEHeader of its own, so dispose_closure never runs and the
    // captures block + retained heap captures leak. safe_closure_box
    // propagates the number of counted captures into the boxed SAFEHeader so
    // dispose_closure can walk them at refs=0.
    builder
        .append("safe_closure_box(safe_closure_new_meta((void*)")
        .append(name)
        .append(", (void*)__captures__, ")
        .append(node.parameters().size())
        .append(", ")
        .append(counted)
        .append("));\n");
    context.pad(builder);
    builder.append("})");
    return builder.toString();
  }

  /** True if a closure holds a reference to the variable {@code name}. */
  private boolean isCounted(final String name) {
    final var type = context.variables().get(name);
    return type != null && (context.isHeapRc(type) || ownership.isBoxed(type));
  }

  private void lambda(final LambdaNode node) {
    final var name = context.next();
    context.name(node, name);

    // Counted captures come first, so that the runtime only needs their number.
    final var captures =
        FreeVariables.of(node, context.variables()::containsKey, context::closure).stream()
            .sorted(Comparator.comparing(this::isCounted).reversed())
            .toList();
    context.captures(node, captures);

    final var returns = context.result(node);
    final var type = context.translate(returns != null ? returns : "int");

    final var builder = new StringBuilder();
    builder.append("static ").append(type).append(" ").append(name).append("(");
    for (var index = 0; index < node.parameters().size(); index++) {
      if (index > 0) {
        builder.append(", ");
      }
      final var param = node.parameters().get(index);
      final var mapped = context.translate(context.type(param));
      builder.append(mapped).append(" ").append(context.user(param.name()));
    }
    if (!node.parameters().isEmpty()) {
      builder.append(", ");
    }
    builder.append("void* __ctx) {\n    safe_check_recursion(\"lambda\");\n");

    for (final var param : node.parameters()) {
      final var declared = context.type(param);
      if (!"float".equals(declared) && !CTypes.variable(declared)) continue;
      builder.append(
          "float".equals(declared) ? "    safe_float_accept(" : "    safe_generic_reject(");
      builder.append(context.user(param.name())).append(", \"lambda\");\n");
    }

    // Captures and parameters are borrowed. One that the body writes to gets references of its own,
    // so the write is gone when the call ends.
    final var written = Writes.of(node.body());
    final var retains = new StringBuilder();
    final var releases = new StringBuilder();
    if (!captures.isEmpty()) {
      builder.append("    void** __captures__ = (void**)__ctx;\n");
      for (var index = 0; index < captures.size(); index++) {
        final var capture = captures.get(index);
        final var mangled = context.user(capture);
        final var captured = context.variables().get(capture);
        builder
            .append("    ")
            .append(captured != null ? context.translate(captured) : "int64_t")
            .append(" ")
            .append(mangled)
            .append(" = ")
            .append(ownership.unpack("__captures__[" + index + "]", captured))
            .append(";\n");
        if (written.contains(capture)) {
          retains.append(ownership.retain(mangled, captured));
          releases.append(ownership.release(mangled, captured));
        }
      }
    }
    for (final var param : node.parameters()) {
      if (!written.contains(param.name())) continue;
      final var declared = context.type(param);
      retains.append(ownership.retain(context.user(param.name()), declared));
      releases.append(ownership.release(context.user(param.name()), declared));
    }

    final var body = context.body(node);
    builder.append("    ").append(retains).append("\n    ");
    if (!"void".equals(type)) builder.append(type).append(" __value__ = ");
    builder.append(body).append(";\n    ").append(releases).append("\n");
    builder.append("    __safe_recursion_depth--;\n");
    if (!"void".equals(type)) builder.append("    return __value__;\n");
    builder.append("}");
    context.define(builder.toString());
  }
}
