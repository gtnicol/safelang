package io.safelang.analyzer;

import io.safelang.ModuleRegistry;
import io.safelang.ast.ASTNode;
import io.safelang.ast.EnumDeclarationNode;
import io.safelang.ast.EnumPatternNode;
import io.safelang.ast.FunctionCallNode;
import io.safelang.ast.FunctionDeclarationNode;
import io.safelang.ast.ImportNode;
import io.safelang.ast.ObjectCreationNode;
import io.safelang.ast.TraversingASTVisitor;
import io.safelang.ast.TypeDeclarationNode;
import io.safelang.ast.TypeNode;
import io.safelang.ast.VariableDeclarationNode;
import io.safelang.ast.VariableReferenceNode;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Folds a program's {@link ImportNode} list into a module → allowed-symbols map.
 *
 * <p>Semantics:
 *
 * <ul>
 *   <li>Any non-selective import of a module grants full access. Subsequent selective imports of
 *       the same module are absorbed into that full access.
 *   <li>Selective imports compose additively (union of symbol sets) only when no non-selective
 *       import of the same module has been seen.
 *   <li>A module absent from the returned map has either no imports or full access. Callers must
 *       track module presence separately if they need to distinguish the two.
 * </ul>
 *
 * <p>Replaces the overwrite-at-put pattern duplicated across {@code SemanticImportProcessor},
 * {@code Interpreter}, {@code BytecodeImportCompiler}, {@code CCodeGenerator}, and {@code
 * TypeRegistry}.
 */
public final class ImportResolver {

  private ImportResolver() {}

  public static Map<String, Set<String>> fold(final List<ImportNode> imports) {
    final var result = new HashMap<String, Set<String>>();
    final var full = new HashSet<String>();
    for (final var node : imports) {
      if (!node.isSelective()) {
        full.add(node.module());
        result.remove(node.module());
      } else if (!full.contains(node.module())) {
        result.computeIfAbsent(node.module(), k -> new HashSet<>()).addAll(node.symbols());
      }
    }
    return result;
  }

  /**
   * As {@link #fold}, with every declaration that the modules themselves use. A target that leaves
   * out what a program did not select must keep these.
   */
  public static Map<String, Set<String>> needed(
      final List<ImportNode> imports, final ModuleRegistry registry) {
    final var result = fold(imports);
    var changed = true;
    while (changed) {
      changed = false;
      for (final var module : registry.modules()) {
        final var selected = result.get(module);
        final var uses = new Uses(module);
        for (final var declaration : registry.program(module).declarations()) {
          if (selected == null || isNeeded(declaration, selected)) declaration.accept(uses);
        }
        for (final var entry : uses.names.entrySet()) {
          final var names = result.get(entry.getKey());
          if (names != null) changed |= names.addAll(entry.getValue());
        }
      }
    }
    return result;
  }

  private static boolean isNeeded(final ASTNode declaration, final Set<String> names) {
    return switch (declaration) {
      case FunctionDeclarationNode function ->
          !function.isPublic() || names.contains(function.name());
      case TypeDeclarationNode type -> names.contains(type.name());
      case EnumDeclarationNode enumeration -> names.contains(enumeration.name());
        // Every constant is calculated when the program starts.
      case VariableDeclarationNode ignored -> true;
      default -> false;
    };
  }

  /** Collects the names that the code of a module uses, by the module they belong to. */
  private static final class Uses extends TraversingASTVisitor<Void> {
    private final String module;
    private final Map<String, Set<String>> names = new HashMap<>();

    Uses(final String module) {
      this.module = module;
    }

    private void add(final String owner, final String name) {
      names.computeIfAbsent(owner, ignored -> new HashSet<>()).add(name);
    }

    @Override
    public Void visitFunctionCall(final FunctionCallNode node) {
      add(node.hasPrefix() ? node.prefix() : module, node.name());
      return super.visitFunctionCall(node);
    }

    @Override
    public Void visitVariableReference(final VariableReferenceNode node) {
      final var first = node.parts().getFirst();
      add(node.hasPrefix() ? node.prefix() : module, first);
      if (node.parts().size() > 1) add(first, node.parts().get(1));
      return super.visitVariableReference(node);
    }

    @Override
    public Void visitVariableDeclaration(final VariableDeclarationNode node) {
      add(module, node.name());
      return super.visitVariableDeclaration(node);
    }

    @Override
    public Void visitObjectCreation(final ObjectCreationNode node) {
      add(module, node.type());
      return super.visitObjectCreation(node);
    }

    @Override
    public Void visitEnumPattern(final EnumPatternNode node) {
      add(module, node.variant());
      return super.visitEnumPattern(node);
    }

    @Override
    public Void visitType(final TypeNode node) {
      add(module, node.name());
      return super.visitType(node);
    }
  }
}
