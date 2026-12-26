package io.safelang.analyzer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.safelang.ModuleRegistry;
import io.safelang.ast.FreeVariables;
import io.safelang.ast.FunctionDeclarationNode;
import io.safelang.ast.TypeNode;
import io.safelang.parser.SAFEParser;
import java.util.List;
import org.junit.jupiter.api.Test;

class PurityCheckerTests {

  private static final String GROUP =
      """
      module group;
      int left(int n) decreases(n) { return if (n <= 0) then 0 else right(n - 1); }
      int right(int n) decreases(n) { return if (n <= 0) then time() else left(n - 1); }
      int calm(int n) decreases(n) { return if (n <= 0) then 0 else calm(n - 1); }
      """;

  @Test
  void testRecursiveGroupHasOneAnswer() {
    for (final var order : List.of(List.of(0, 1, 2), List.of(1, 0, 2), List.of(2, 0, 1))) {
      final var program = SAFEParser.parse(GROUP);
      final var registry = new ModuleRegistry();
      registry.register("group", program);
      final var checker = new PurityChecker(program, registry);
      for (final var index : order) {
        final var function = (FunctionDeclarationNode) program.declarations().get(index);
        final var cause = checker.cause(function, "group");
        if (index == 2) {
          assertNull(cause);
        } else {
          assertEquals(new PurityChecker.Cause("time", "group:right"), cause);
        }
      }
    }
  }

  @Test
  void testUnknownNodeFails() {
    final var node = new TypeNode(1, 1, "int");
    assertThrows(IllegalStateException.class, () -> FreeVariables.of(List.of(), List.of(node)));
  }
}
