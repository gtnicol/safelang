package io.safelang.analyzer;

import io.safelang.ast.*;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class SemanticAssignmentChecker {

  private static final Set<String> FIXED =
      Set.of("tuple", "set", "string", "bytes", "int", "uint", "float", "boolean", "void");

  private final TypeResolver resolver;
  private final Map<String, TypeDeclarationNode> types;
  private final Map<String, String> typeModule;
  private final Set<String> external;
  private final SemanticAssignmentHooks hooks;

  SemanticAssignmentChecker(
      final TypeResolver resolver,
      final Map<String, TypeDeclarationNode> types,
      final Map<String, String> typeModule,
      final Set<String> external,
      final SemanticAssignmentHooks hooks) {
    this.resolver = resolver;
    this.types = types;
    this.typeModule = typeModule;
    this.external = external;
    this.hooks = hooks;
  }

  void check(final AssignmentNode node) {
    final var parts = node.parts();
    final var name = parts.get(0);
    final var target = resolver.resolveField(parts);
    resolver.expect(
        target != null ? target.type() : parts.size() == 1 ? hooks.scope().variable(name) : null,
        node.value());
    hooks.analyze(node.value());

    if (parts.size() == 1) {
      if (!defined(name, node)) {
        return;
      }
      if (hooks.scope().isConst(name)) {
        hooks.error("Cannot reassign const variable: " + name, node);
      }
      final var declared = hooks.scope().variable(name);
      if (declared != null) {
        final var resolved = resolver.resolve(node.value());
        if (!resolver.accepts(declared, resolved, node.value(), node)) {
          hooks.error(
              "Type mismatch: cannot assign "
                  + resolved.fullName()
                  + " to variable '"
                  + name
                  + "' of type "
                  + declared.fullName(),
              node);
        }
      }
      return;
    }

    if (!defined(name, node)) {
      return;
    }
    if (hooks.scope().isConst(name)) {
      hooks.error("Cannot reassign const variable: " + name, node);
    }
    constant(parts.subList(0, parts.size() - 1), node);
    open(parts, node);
    final var field = resolver.resolveField(parts);
    if (field != null) {
      checkField(parts, name, field, node);
      return;
    }
    checkMissingField(parts, name, node);
  }

  void check(final IndexAssignmentNode node) {
    hooks.analyze(node.container());
    for (final var index : node.indices()) {
      hooks.analyze(index);
    }

    if (node.container() instanceof VariableReferenceNode reference) {
      final var name = reference.parts().get(0);
      if (hooks.scope().isConst(name)) {
        hooks.error("Cannot modify const variable: " + name, node);
      }
      constant(reference.parts(), node);
      open(reference.parts(), node);
    }

    var type = resolver.resolveAlias(resolver.resolve(node.container()));
    for (var index = 0; index < node.indices().size() && type != null; index++) {
      if ("map".equals(type.name()) && !type.parameters().isEmpty()) {
        final var expected = type.parameters().get(0);
        final var actual = resolver.resolve(node.indices().get(index));
        if (actual != null && !resolver.matches(expected, actual)) {
          hooks.error(
              "Map key type mismatch: expected "
                  + expected.fullName()
                  + " but got "
                  + actual.fullName(),
              node);
        }
      }
      if ("list".equals(type.name()) && !type.parameters().isEmpty()) {
        type = resolver.resolveAlias(type.parameters().get(0));
      } else if ("map".equals(type.name()) && type.parameters().size() >= 2) {
        type = resolver.resolveAlias(type.parameters().get(1));
      } else {
        if (fixed(type)) {
          hooks.error("Cannot assign to an element of type " + type.fullName(), node);
        }
        type = null;
      }
    }

    resolver.expect(type, node.value());
    hooks.analyze(node.value());
    final var assigned = resolver.resolve(node.value());
    if (!resolver.accepts(type, assigned, node.value(), node)) {
      hooks.error(
          "Index assignment type mismatch: expected "
              + type.fullName()
              + " but got "
              + assigned.fullName(),
          node);
    }
  }

  /** Rejects a write to a field of a value whose type is a type parameter. */
  private void open(final List<String> parts, final ASTNode node) {
    if (!resolver.crosses(parts)) return;
    hooks.error(
        "Cannot assign to field '"
            + parts.getLast()
            + "' of a value whose type is a type parameter. Copy the value, change the copy and"
            + " assign the whole",
        node);
  }

  /** Rejects a write below a const field. {@code parts} is the path that contains the target. */
  private void constant(final List<String> parts, final ASTNode node) {
    for (var size = 2; size <= parts.size(); size++) {
      final var field = resolver.resolveField(parts.subList(0, size));
      if (field != null && field.isConst()) {
        hooks.error("Cannot modify const field: " + parts.get(size - 1), node);
      }
    }
  }

  /** True for a known type whose elements cannot be written in place. */
  private boolean fixed(final TypeNode type) {
    return FIXED.contains(type.name())
        || types.containsKey(type.name())
        || resolver.isEnumName(type.name());
  }

  private boolean defined(final String name, final ASTNode node) {
    if (!hooks.scope().has(name) && !external.contains(name)) {
      hooks.error("Undefined variable: " + name, node);
      return false;
    }
    return true;
  }

  private void checkField(
      final List<String> parts,
      final String name,
      final FieldDeclarationNode field,
      final AssignmentNode node) {
    if (field.isConst()) {
      hooks.error("Cannot reassign const field: " + parts.get(parts.size() - 1), node);
    }
    if (!field.isPublic() && !hooks.module()) {
      final var root = hooks.scope().variable(name);
      if (root != null && typeModule.containsKey(root.name())) {
        hooks.error(
            "Cannot assign to private field '"
                + parts.get(parts.size() - 1)
                + "' of type '"
                + root.name()
                + "'",
            node);
      }
    }
    final var resolved = resolver.resolve(node.value());
    if (!resolver.accepts(field.type(), resolved, node.value(), node)) {
      hooks.error(
          "Field '"
              + parts.get(parts.size() - 1)
              + "': expected "
              + field.type().fullName()
              + " but got "
              + resolved.fullName(),
          node);
    }
  }

  private void checkMissingField(
      final List<String> parts, final String name, final AssignmentNode node) {
    final var root = hooks.scope().variable(name);
    if (root == null) {
      return;
    }
    var type = types.get(root.name());
    for (var index = 1; index < parts.size(); index++) {
      if (type == null) {
        break;
      }
      final var field = resolver.findField(type, parts.get(index));
      if (field == null) {
        hooks.error("Unknown field '" + parts.get(index) + "' in type '" + type.name() + "'", node);
        break;
      }
      if (index < parts.size() - 1) {
        type = types.get(field.type().name());
      }
    }
  }
}
