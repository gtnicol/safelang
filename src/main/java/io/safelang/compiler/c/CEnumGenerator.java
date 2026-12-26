package io.safelang.compiler.c;

import io.safelang.ast.EnumDeclarationNode;

/**
 * Emits the C code for a SAFE {@code enum} declaration.
 *
 * <p>Generates a tag enum, an optional union of variant payloads, and a {@code _new} constructor
 * function for each variant. Recursive enums (see {@link CLayout}) are allocated as counted blocks,
 * and the caller declares their structs before; non-recursive enums are emitted as plain inline
 * structs that pass by value.
 *
 * <p>Stateless apart from the injected {@link CEnumContext}.
 */
final class CEnumGenerator {

  private final CEnumContext context;
  private final COwnership ownership;

  CEnumGenerator(final CEnumContext context, final COwnership ownership) {
    this.context = context;
    this.ownership = ownership;
  }

  String generate(final EnumDeclarationNode node) {
    final var builder = new StringBuilder();
    final var name = node.name();

    final var selfref = context.recursive().contains(name);

    // Tag enum
    builder.append("typedef enum { ");
    for (int i = 0; i < node.variants().size(); i++) {
      if (i > 0) builder.append(", ");
      builder.append(name).append("_").append(node.variants().get(i).name());
    }
    builder.append(" } ").append(name).append("_Tag;\n");

    // Check if any variant has associated data
    var compound = false;
    for (final var variant : node.variants()) {
      if (variant.hasFields()) {
        compound = true;
        break;
      }
    }

    if (selfref) {
      builder.append("struct ").append(name).append("_s {\n");
    } else {
      builder.append("typedef struct {\n");
    }
    builder.append("    ").append(name).append("_Tag tag;\n");
    if (compound) {
      builder.append("    union {\n");
      for (final var variant : node.variants()) {
        if (variant.hasFields()) {
          builder.append("        struct { ");
          for (int i = 0; i < variant.fields().size(); i++) {
            final var field = variant.fields().get(i);
            builder
                .append(context.translate(CTypes.text(field)))
                .append(" _")
                .append(i)
                .append("; ");
          }
          builder.append("} ").append(variant.name()).append(";\n");
        }
      }
      builder.append("    } data;\n");
    }
    if (selfref) {
      builder.append("};\n");
    } else {
      builder.append("} ").append(name).append(";\n");
    }

    // Recursive enums register a dispose function that walks
    // the active variant and safe_release's each heap-RC field. The type
    // id returned by safe_register_enum is cached in a static and stamped
    // into header.meta at each variant construction so safe_dispose
    // can dispatch back here.
    if (selfref) {
      builder
          .append("static void ")
          .append(name)
          .append("_dispose(void* body, void (*visit)(void*)) {\n")
          .append("    ")
          .append(name)
          .append("* v = (")
          .append(name)
          .append("*)body;\n")
          .append("    switch (v->tag) {\n");
      for (final var variant : node.variants()) {
        builder
            .append("        case ")
            .append(name)
            .append("_")
            .append(variant.name())
            .append(":\n");
        if (variant.hasFields()) {
          for (int i = 0; i < variant.fields().size(); i++) {
            final var field = variant.fields().get(i);
            final var fieldType = CTypes.text(field);
            final var place = "v->data." + variant.name() + "._" + i;
            for (final var reference : ownership.references(place, fieldType)) {
              builder.append("            visit(").append(reference).append(");\n");
            }
          }
        }
        builder.append("            break;\n");
      }
      builder
          .append("    }\n")
          .append("}\n")
          .append("static int ")
          .append(name)
          .append("_type_id = 0;\n")
          .append("__attribute__((constructor))\n")
          .append("static void ")
          .append(name)
          .append("_register(void) {\n")
          .append("    ")
          .append(name)
          .append("_type_id = safe_register_enum(")
          .append(name)
          .append("_dispose);\n")
          .append("}\n");
    }

    if (!selfref && !ownership.references("", name).isEmpty()) {
      builder
          .append("static void ")
          .append(name)
          .append("_visit(void* body, void (*visit)(void*)) {\n");
      builder.append("    ").append(name).append("* v = (").append(name).append("*)body;\n");
      for (final var reference : ownership.references("(*v)", name)) {
        builder.append("    visit(").append(reference).append(");\n");
      }
      builder
          .append("}\nstatic int ")
          .append(name)
          .append("_type_id = 0;\n__attribute__((constructor))\nstatic void ")
          .append(name)
          .append("_register(void) { ")
          .append(name)
          .append("_type_id = safe_register_enum(")
          .append(name)
          .append("_visit); }\n");
    }

    // Constructor functions for each variant
    for (final var variant : node.variants()) {
      if (selfref) {
        // Return pointer for recursive enums
        builder
            .append("static inline ")
            .append(name)
            .append("* ")
            .append(name)
            .append("_")
            .append(variant.name())
            .append("_new(");
      } else {
        builder
            .append("static inline ")
            .append(name)
            .append(" ")
            .append(name)
            .append("_")
            .append(variant.name())
            .append("_new(");
      }
      if (variant.hasFields()) {
        for (int i = 0; i < variant.fields().size(); i++) {
          if (i > 0) builder.append(", ");
          final var field = variant.fields().get(i);
          builder.append(context.translate(CTypes.text(field))).append(" _").append(i);
        }
      }
      builder.append(") {\n");
      if (selfref) {
        builder
            .append("    ")
            .append(name)
            .append("* v = (")
            .append(name)
            .append("*)safe_alloc(sizeof(")
            .append(name)
            .append("), SAFE_KIND_ENUM, 0);\n")
            .append("    safe_header(v)->meta = (uint16_t)")
            .append(name)
            .append("_type_id;\n");
        builder
            .append("    v->tag = ")
            .append(name)
            .append("_")
            .append(variant.name())
            .append(";\n");
        if (variant.hasFields()) {
          for (int i = 0; i < variant.fields().size(); i++) {
            builder
                .append("    v->data.")
                .append(variant.name())
                .append("._")
                .append(i)
                .append(" = _")
                .append(i)
                .append(";\n");
          }
        }
        builder.append("    return v;\n");
      } else {
        builder.append("    ").append(name).append(" v;\n");
        builder
            .append("    v.tag = ")
            .append(name)
            .append("_")
            .append(variant.name())
            .append(";\n");
        if (variant.hasFields()) {
          for (int i = 0; i < variant.fields().size(); i++) {
            builder
                .append("    v.data.")
                .append(variant.name())
                .append("._")
                .append(i)
                .append(" = _")
                .append(i)
                .append(";\n");
          }
        }
        builder.append("    return v;\n");
      }
      builder.append("}\n");
    }

    return builder.toString();
  }
}
