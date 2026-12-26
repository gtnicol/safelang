package io.safelang.compiler.wasm;

import static io.safelang.compiler.wasm.WasmOpcode.*;

import io.safelang.ast.ASTNode;
import io.safelang.ast.CaseBranchNode;
import io.safelang.ast.CaseExpressionNode;
import io.safelang.ast.EnumPatternNode;
import io.safelang.ast.LiteralNode;
import io.safelang.ast.VariableReferenceNode;
import io.safelang.ast.Writes;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/** Emits case expressions. */
final class WasmCaseCompiler {

  private final WasmCompilationState state;
  private final TypeRegistry types;
  private final WasmTypeResolver resolver;
  private final WasmCaseContext context;

  WasmCaseCompiler(
      final WasmCompilationState state,
      final TypeRegistry types,
      final WasmTypeResolver resolver,
      final WasmCaseContext context) {
    this.state = state;
    this.types = types;
    this.resolver = resolver;
    this.context = context;
  }

  /**
   * Compile {@code branches} of {@code node} and return the nominal type of the result, or null if
   * it has none. {@code subject} is the local with the value, and {@code result} emits the value of
   * an arm.
   */
  SymbolKey compile(
      final WasmFunction function,
      final CaseExpressionNode node,
      final List<CaseBranchNode> branches,
      final int subject,
      final SymbolKey type,
      final Function<ASTNode, SymbolKey> result) {
    if (branches.isEmpty()) {
      if (node.hasFallback()) return result.apply(node.fallback());
      context.unmatched(node);
      return null;
    }
    final var branch = branches.getFirst();
    final var rest = branches.subList(1, branches.size());
    final var pattern = branch.pattern();
    final var match = variant(pattern, type);
    if (match == null && !isGeneral(pattern)) {
      return compile(function, node, rest, subject, type, result);
    }

    // The variables exist twice, because the guard runs before the arm is chosen.
    final var tested = test(function, pattern, match, subject);
    if (branch.hasGuard()) {
      if (tested) function.emitIf(TYPE_I32);
      context.push();
      bind(function, pattern, match, subject, type, Writes.of(branch.guard()));
      context.test(branch.guard());
      context.pop();
      if (tested) {
        function.emit(ELSE);
        function.emitI32Const(0);
        function.emit(END);
      }
    }
    final var conditional = tested || branch.hasGuard();
    if (conditional) function.emitIf(TYPE_I64);
    context.push();
    bind(function, pattern, match, subject, type, Writes.of(branch.result()));
    final var taken = result.apply(branch.result());
    context.pop();
    if (conditional) {
      function.emit(ELSE);
      compile(function, node, rest, subject, type, result);
      function.emit(END);
    }
    return taken;
  }

  /** True for a pattern that says what it matches without knowing any enum. */
  private static boolean isGeneral(final ASTNode pattern) {
    return pattern == null
        || pattern instanceof LiteralNode
        || pattern instanceof VariableReferenceNode reference && reference.parts().size() == 1;
  }

  /** The variant that {@code pattern} names, or null if it is another pattern. */
  private TypeRegistry.Variant variant(final ASTNode pattern, final SymbolKey type) {
    if (pattern instanceof EnumPatternNode enumeration) {
      final var known = context.variant(enumeration);
      if (known != null) return known;
      return resolver.patternVariant(type, enumeration.variant());
    }
    final var name = name(pattern);
    if (name == null) return null;
    final var match = resolver.patternVariant(type, name);
    return match != null && match.arity() == 0 ? match : null;
  }

  /** The single name that {@code pattern} is, or null for other patterns and for {@code _}. */
  private static String name(final ASTNode pattern) {
    return pattern instanceof VariableReferenceNode reference
            && reference.parts().size() == 1
            && !reference.parts().getFirst().equals("_")
        ? reference.parts().getFirst()
        : null;
  }

  /** Leave 1 or 0 for whether the subject has the pattern, or nothing if every value has it. */
  private boolean test(
      final WasmFunction function,
      final ASTNode pattern,
      final TypeRegistry.Variant match,
      final int subject) {
    if (match != null) {
      final var pointer = pointer(function, subject);
      function.emitLocalGet(pointer);
      function.emitLoad(I32_LOAD, 2, 0);
      function.emitI32Const(match.type());
      function.emit(I32_EQ);
      function.emitLocalGet(pointer);
      function.emitLoad(I32_LOAD, 2, 4);
      function.emitI32Const(match.index());
      function.emit(I32_EQ);
      function.emit(I32_AND);
      return true;
    }
    if (!(pattern instanceof LiteralNode literal)) return false;
    final var value = context.literal(literal);
    final var tag = value & WasmRuntime.TAG_MASK;
    if (tag == WasmRuntime.TAG_INT || tag == WasmRuntime.TAG_BOOL) {
      function.emitLocalGet(subject);
      function.emitI64Const(value);
      function.emit(I64_EQ);
      return true;
    }
    function.emitI32Const('=');
    function.emitLocalGet(subject);
    function.emitI64Const(value);
    function.emitCall(state.host("safe_operate"));
    function.emitI64Const(WasmRuntime.TRUE);
    function.emit(I64_EQ);
    return true;
  }

  /** The address of the enum value in {@code subject}, which can also have another value. */
  private static int pointer(final WasmFunction function, final int subject) {
    final var pointer = function.addLocal(TYPE_I32);
    function.emitLocalGet(subject);
    WasmEmit.pointer(function);
    function.emitI32Const(WasmRuntime.NONE);
    function.emitLocalGet(subject);
    function.emitI64Const(WasmRuntime.TAG_MASK);
    function.emit(I64_AND);
    function.emitI64Const(WasmRuntime.TAG_ENUM);
    function.emit(I64_EQ);
    function.emit(SELECT);
    function.emitLocalSet(pointer);
    return pointer;
  }

  /** Give the variables of {@code pattern} their values. */
  private void bind(
      final WasmFunction function,
      final ASTNode pattern,
      final TypeRegistry.Variant match,
      final int subject,
      final SymbolKey type,
      final Set<String> writes) {
    if (pattern instanceof EnumPatternNode enumeration) {
      final var owner = match.owner();
      final var fields = types.enumeration(owner).variants().get(match.index()).fields();
      for (var i = 0; i < enumeration.bindings().size(); i++) {
        function.emitLocalGet(subject);
        WasmEmit.pointer(function);
        function.emitLoad(I64_LOAD, 2, WasmRuntime.VARIANT_FIELDS + i * 8);
        final var name = enumeration.bindings().get(i);
        context.bind(
            name,
            types.variantFieldType(owner, match.index(), i),
            new WasmTyped(owner.module(), fields.get(i)),
            writes.contains(name));
      }
    } else if (match == null && name(pattern) != null) {
      function.emitLocalGet(subject);
      context.bind(name(pattern), type, null, writes.contains(name(pattern)));
    }
  }
}
