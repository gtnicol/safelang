package io.safelang.compiler.c;

import io.safelang.ast.ASTNode;
import io.safelang.ast.EnumDeclarationNode;
import io.safelang.ast.FieldDeclarationNode;
import io.safelang.ast.TypeDeclarationNode;
import io.safelang.ast.TypeNode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The order in which C can declare the structs and enums of a program, and the enums that are
 * pointers. C needs the declaration of each type that another type holds as a value. An enum that
 * can contain itself, also through other types, is a pointer, so that every other type has such an
 * order.
 */
final class CLayout {

  private final Map<String, ASTNode> declarations = new LinkedHashMap<>();
  private final Set<String> recursive = new HashSet<>();
  private final List<ASTNode> order = new ArrayList<>();

  CLayout(final List<ASTNode> nodes) {
    for (final var node : nodes) {
      switch (node) {
        case TypeDeclarationNode struct -> declarations.put(struct.name(), struct);
        case EnumDeclarationNode enumeration -> declarations.put(enumeration.name(), enumeration);
        default -> {}
      }
    }
    declarations.forEach(
        (name, node) -> {
          if (node instanceof EnumDeclarationNode && reached(name).contains(name)) {
            recursive.add(name);
          }
        });
    final var placed = new HashSet<String>();
    for (final var name : declarations.keySet()) place(name, placed);
  }

  Set<String> recursive() {
    return recursive;
  }

  List<ASTNode> order() {
    return order;
  }

  private void place(final String name, final Set<String> placed) {
    if (!placed.add(name)) return;
    for (final var part : parts(name)) {
      if (!recursive.contains(part)) place(part, placed);
    }
    order.add(declarations.get(name));
  }

  /** The types that a value of {@code name} can contain directly or inside other types. */
  private Set<String> reached(final String name) {
    final var found = new HashSet<String>();
    final var pending = new ArrayList<>(parts(name));
    while (!pending.isEmpty()) {
      final var next = pending.removeLast();
      if (found.add(next)) pending.addAll(parts(next));
    }
    return found;
  }

  /** The structs and enums that {@code name} holds as values. Collections are pointers. */
  private List<String> parts(final String name) {
    final var types =
        switch (declarations.get(name)) {
          case TypeDeclarationNode struct ->
              struct.fields().stream().map(FieldDeclarationNode::type).toList();
          case EnumDeclarationNode enumeration ->
              enumeration.variants().stream()
                  .flatMap(variant -> variant.fields().stream())
                  .toList();
          default -> List.<TypeNode>of();
        };
    return types.stream().map(TypeNode::name).filter(declarations::containsKey).toList();
  }
}
