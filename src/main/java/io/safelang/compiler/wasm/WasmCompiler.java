package io.safelang.compiler.wasm;

import static io.safelang.compiler.wasm.WasmOpcode.*;

import io.safelang.ModuleRegistry;
import io.safelang.ast.*;
import io.safelang.compiler.CompilerException;
import io.safelang.compiler.Handover;
import io.safelang.runtime.BuiltinRegistry;
import io.safelang.runtime.Capabilities;
import io.safelang.runtime.Host;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.IntPredicate;

/**
 * Per-module WASM compiler — the orchestrator that walks the AST and emits a complete {@code .wasm}
 * binary.
 *
 * <p>Helpers do parts of the work: {@link WasmBinaryEmitter} the operators, {@link
 * WasmCaseCompiler} the patterns, {@link WasmObjectCompiler} the structs, and {@link
 * WasmLambdaPlanner} and {@link WasmLambdaCompiler} the closures. What belongs to one compilation
 * is in {@link WasmCompilationState}. How values look is in {@link WasmRuntime}, and the runtime
 * that the code calls is {@code safe_wasm_builtins.c}.
 */
public final class WasmCompiler extends AbstractASTVisitor<SymbolKey> {

  // === Construction-time inputs ===
  private final TypeRegistry types;
  private final ModuleSymbols symbols;
  private final ModuleRegistry registry;
  private final Capabilities capabilities;

  // === Per-compilation state holders ===
  private final WasmCompilationState state;
  private final WasmModule module = new WasmModule();
  private final WasmTypeResolver resolver;

  // === Helpers ===
  private final WasmCaseCompiler cases;
  private final WasmObjectCompiler objects;
  private final WasmLambdaPlanner planner;
  private final WasmLambdaCompiler lambdas = new WasmLambdaCompiler();
  private final WasmBinaryEmitter binary;

  // === Visitor scratch state ===
  /** The function currently being emitted into. {@code null} between functions. */
  private WasmFunction current;

  /** Locals of the current function that hold a reference, innermost last. */
  private List<WasmOperand> held = new ArrayList<>();

  /** Reads of an assignment's target that may take over its reference. */
  private Set<ASTNode> handover = Set.of();

  /** The result type of the function being compiled. */
  private TypeNode returns;

  private final Map<String, WasmTyped> constants = new HashMap<>();

  /** Marks a constant without a value yet. No tagged value looks like this. */
  private static final long UNKNOWN = -1L;

  /** The export of a module that calculates its constants. */
  private static final String PREPARE = "$constants";

  private final List<Integer> preparations = new ArrayList<>();

  /** The variables that each function writes to. */
  private final Map<FunctionDeclarationNode, Set<String>> writes = new IdentityHashMap<>();

  public WasmCompiler(
      final String name,
      final boolean main,
      final TypeRegistry types,
      final ModuleSymbols symbols,
      final ModuleRegistry registry,
      final int dataOffset,
      final int tableOffset,
      final Capabilities capabilities) {
    this.types = types;
    this.symbols = symbols;
    this.registry = registry;
    this.capabilities = capabilities != null ? capabilities : Capabilities.none();
    this.state = new WasmCompilationState(name, main, dataOffset, tableOffset);
    this.resolver = new WasmTypeResolver(types, state);
    this.objects = new WasmObjectCompiler(state, types, resolver, new ObjectAdapter());
    this.cases = new WasmCaseCompiler(state, types, resolver, new CaseAdapter());
    this.binary = new WasmBinaryEmitter(state, new BinaryAdapter());
    this.planner =
        new WasmLambdaPlanner(
            state,
            new LinkedHashMap<>(),
            state.tableEntries,
            state.funcToTableIdx,
            state.lambdaCaptures,
            state.lambdaCaptureTypes,
            new LambdaHooks());
  }

  /** Compile the given program to a complete {@code .wasm} binary. */
  public byte[] compile(final ProgramNode program) {
    // All imports come before the first function of this module, because they are numbered
    // together.
    module.importMemory("builtins", "memory");
    module.importTable("__closures", "__table");
    for (final var host : WasmHostBuiltins.ALL) {
      final var type = module.addType(host.parameters(), host.results());
      state.hosts.put(host.name(), module.importFunction("builtins", host.name(), type));
    }
    final var importedModules = new LinkedHashSet<String>();
    for (final var imported : program.imports()) {
      importModuleFunctions(imported);
      importedModules.add(imported.module());
    }
    // Also import any module referenced via a `prefix:name(...)` call but not
    // declared explicitly. The interpreter resolves these transitively, so we
    // mirror that behaviour here. Module names of the closure module and
    // builtins are reserved and skipped.
    for (final var module : WasmPrefixCollector.collect(program)) {
      if (importedModules.contains(module)) continue;
      if (!registry.has(module)) continue;
      importModuleFunctions(new ImportNode(0, 0, module));
      importedModules.add(module);
    }

    visitProgram(program);

    return module.assemble();
  }

  /** Final data-section offset after compilation (page-aligned). */
  public int dataEnd() {
    return state.dataEnd();
  }

  /** Final function-table offset after compilation. */
  public int tableEnd() {
    return state.tableEnd();
  }

  // ========== Phase helpers ==========

  /** Import every public function and constant from {@code source}. */
  private void importModuleFunctions(final ImportNode source) {
    if (registry.program(source.module()) == null) {
      return; // unknown module — let later resolution fail with a clear message
    }
    for (final var function : registry.functions(source.module()).values()) {
      if (source.isSelective() && !source.symbols().contains(function.name())) continue;

      final var arity = function.parameters().size();
      final var params = new int[arity];
      Arrays.fill(params, WasmOpcode.TYPE_I64);
      final var type = module.addType(params, new int[] {WasmOpcode.TYPE_I64});
      final var index = module.importFunction(source.module(), function.name(), type);
      final var qualified = source.module() + "$" + function.name();
      state.moduleImports.put(qualified, index);
      state.moduleImportArities.put(qualified, arity);
      symbols.addImport(source.module(), function.name(), index, arity);
    }
    if (calculates()) {
      final var type = module.addType(new int[] {}, new int[] {});
      preparations.add(module.importFunction(source.module(), PREPARE, type));
    }
    for (final var constant : registry.constants(source.module()).values()) {
      // Module constants are exposed as 0-arg accessor functions.
      if (source.isSelective() && !source.symbols().contains(constant.name())) continue;

      final var type = module.addType(new int[] {}, new int[] {WasmOpcode.TYPE_I64});
      final var index = module.importFunction(source.module(), constant.name(), type);
      final var qualified = source.module() + "$" + constant.name();
      state.moduleImports.put(qualified, index);
      state.moduleImportArities.put(qualified, 0);
      symbols.addImport(source.module(), constant.name(), index, 0);
    }
  }

  /** True when a module has a constant that is not a literal, so modules must be prepared. */
  private boolean calculates() {
    return registry.modules().stream()
        .flatMap(name -> registry.program(name).declarations().stream())
        .anyMatch(WasmCompiler::isCalculated);
  }

  private static boolean isCalculated(final ASTNode declaration) {
    return declaration instanceof VariableDeclarationNode constant
        && !(constant.initializer() instanceof LiteralNode);
  }

  /** Calculate the constants of the imported modules, then those of {@code program}, in order. */
  private void prepare(final ProgramNode program) {
    preparations.forEach(current::emitCall);
    for (final var declaration : program.declarations()) {
      if (!isCalculated(declaration)) continue;
      final var constant = (VariableDeclarationNode) declaration;
      current.emitCall(symbols.function(constant.name()).orElseThrow());
      current.emit(DROP);
    }
  }

  /** Export the function that importing modules call to calculate the constants of this one. */
  private void emitPrepare(final ProgramNode program) {
    final var type = module.addType(new int[] {}, new int[] {});
    final var index = module.addFunction(type);
    module.exportFunction(PREPARE, index);
    current = new WasmFunction(index, type, 0);
    prepare(program);
    module.addCode(index, current.encode(module));
    current = null;
  }

  /** Reserve a function slot for a module-level constant accessor. */
  private void registerConstant(final VariableDeclarationNode constant) {
    final var type = module.addType(new int[] {}, new int[] {WasmOpcode.TYPE_I64});
    final var index = module.addFunction(type);
    if (state.main) {
      // Constants in the main program are local; no export needed.
      symbols.addLocal(constant.name(), index, 0);
    } else {
      module.exportFunction(constant.name(), index);
      symbols.addExport(constant.name(), index, 0);
    }
  }

  /** Emit the body of a previously-registered constant accessor. */
  private void emitConstantBody(final VariableDeclarationNode constant) {
    final var index = symbols.function(constant.name()).orElseThrow();
    final var type = module.addType(new int[] {}, new int[] {WasmOpcode.TYPE_I64});
    current = new WasmFunction(index, type, 0);
    state.pushScope();
    state.inFunction = true;

    held = new ArrayList<>();
    if (!constant.hasInitializer()) {
      current.emitI64Const(WasmRuntime.VOID);
    } else if (constant.initializer() instanceof LiteralNode) {
      emit(constant.initializer());
    } else {
      // Calculated on the first use. The global keeps the reference, and readers borrow it.
      final var value = module.addGlobal(WasmOpcode.TYPE_I64, true, UNKNOWN);
      current.emitGlobalGet(value);
      current.emitI64Const(UNKNOWN);
      current.emit(I64_EQ);
      current.emitIf(WasmOpcode.TYPE_VOID);
      emitOwning(constant.initializer());
      emitExpect(constant.type(), constant.initializer());
      current.emitGlobalSet(value);
      current.emit(END);
      current.emitGlobalGet(value);
    }

    state.inFunction = false;
    state.popScope();
    try {
      module.addCode(index, current.encode(module));
    } catch (final RuntimeException error) {
      throw new CompilerException(
          "WASM backend: failed to encode constant '"
              + constant.name()
              + "' in module '"
              + state.name
              + "': "
              + error.getMessage(),
          error);
    }
    current = null;
  }

  /** First pass: reserve a function slot in the module for {@code function}. */
  private void registerFunction(final FunctionDeclarationNode function) {
    final var arity = function.parameters().size();
    final var params = new int[arity];
    Arrays.fill(params, WasmOpcode.TYPE_I64);
    final var type = module.addType(params, new int[] {WasmOpcode.TYPE_I64});
    final var index = module.addFunction(type);
    if (function.isPublic() || state.main) {
      module.exportFunction(function.name(), index);
      symbols.addExport(function.name(), index, arity);
    } else {
      symbols.addLocal(function.name(), index, arity);
    }
    symbols.attach(function.name(), function);
  }

  /** Second pass: emit the body of a previously-registered function. */
  private void emitFunctionBody(final FunctionDeclarationNode function) {
    final var index = symbols.function(function.name()).orElseThrow();
    final var arity = function.parameters().size();
    final var params = new int[arity];
    Arrays.fill(params, WasmOpcode.TYPE_I64);
    final var type = module.addType(params, new int[] {WasmOpcode.TYPE_I64});

    current = new WasmFunction(index, type, arity);
    state.pushScope();
    state.inFunction = true;

    // Reset per-function contract scratch state.
    state.ensuresActive = false;
    state.decreasesActive = false;
    state.resultLocal = -1;
    state.savedDecreasesLocal = -1;
    state.decreasesGlobal = -1;
    state.currentEnsures = null;
    state.currentFunctionName = function.name();
    returns = function.returns();

    // Bind parameters as the first locals (slots 0..arity-1). They are borrowed, except for those
    // that the caller hands over (see takes), which every exit from the function releases.
    held = new ArrayList<>();
    // The default values belong to the call, so it counts before they are calculated.
    descend(state.label(function.name()));
    for (var i = 0; i < function.parameters().size(); i++) {
      final var parameter = function.parameters().get(i);
      // The caller passes void for a missing argument. The default value is evaluated before the
      // parameter has its name, so it sees only the parameters before its own.
      if (parameter.hasDefault()) {
        current.emitLocalGet(i);
        current.emitI64Const(WasmRuntime.VOID);
        current.emit(I64_EQ);
        current.emitIf(WasmOpcode.TYPE_VOID);
        emitOwning(parameter.initial());
        current.emitLocalSet(i);
        current.emit(END);
      }
      state.scope().put(parameter.name(), i);
      final var nominal = resolver.nominalType(parameter.type());
      if (nominal != null) {
        state.typeScope().put(parameter.name(), nominal);
      }
      state.declare(parameter.name(), new WasmTyped(state.moduleKey(), parameter.type()));
      if (takes(function, i)) hold(parameter.name(), i);
    }

    // Reject NaN for any float-typed parameter. Matches the interpreter's
    // reject() and the C backend's per-parameter guard (CCodeGenerator:571).
    // We emit the check only when the declared type is `float`, a union
    // containing `float` or a type variable; other types cannot carry a NaN payload.
    // The functions that only call a builtin take values of any type, whatever they declare.
    final var library = state.moduleKey().equals(BuiltinRegistry.module(function.name()));
    for (var i = 0; i < function.parameters().size(); i++) {
      final var parameter = function.parameters().get(i);
      if (!library && !acceptsFloat(parameter.type())) continue;
      emitNaNReject(i, state.label(function.name()));
    }

    // === Contract prologue ===
    // requires: trap if the precondition is false.
    if (function.hasRequires()) {
      require(
          function.requires(),
          "Requires contract failed for function: " + state.label(function.name()));
    }

    // ensures: allocate a local for the would-be return value.
    if (function.hasEnsures()) {
      state.resultLocal = current.addLocal(WasmOpcode.TYPE_I64);
      state.ensuresActive = true;
      state.currentEnsures = function.ensures();
    }

    // decreases: per-function global + saved local. The global holds the
    // current measure for in-flight calls, using -1 as the "no call active"
    // sentinel. A measure of 0 is a legal value, so 0 cannot double as the
    // sentinel — doing so would let a recursive call from a decreases(0)
    // parent bypass the strict-decrease check entirely (the interpreter and
    // bytecode VM track in-flight via a non-empty stack, not a zero value).
    // The saved local lets each call restore the parent's value on exit.
    if (function.hasDecreases()) {
      state.decreasesGlobal = module.addGlobal(WasmOpcode.TYPE_I64, true, -1L);
      state.savedDecreasesLocal = current.addLocal(WasmOpcode.TYPE_I64);
      state.decreasesActive = true;

      // Save the parent call's measure (or -1 if this is the first call).
      current.emitGlobalGet(state.decreasesGlobal);
      current.emitLocalSet(state.savedDecreasesLocal);

      final var measure = operand(function.decreases());
      current.emitLocalGet(measure.slot());
      current.emitLocalGet(state.savedDecreasesLocal);
      current.emitI32Const(intern(state.label(function.name())));
      current.emitCall(state.host("safe_decrease"));
      current.emitGlobalSet(state.decreasesGlobal);
      discard(measure);
    }

    // === Body emission ===
    state.pushScope();
    for (final var statement : function.body()) {
      emit(statement);
    }

    // === Fallthrough epilogue ===
    // Functions in SAFE always return a value; if no explicit return was
    // emitted, the natural fallthrough pushes tagged void.
    current.emitI64Const(WasmRuntime.VOID);
    emitFunctionEpilogue();
    state.popScope();
    releaseTo(0);

    // Clean up scratch state. The flags are reset on the next function entry,
    // but clearing here makes it impossible for stale state to leak between
    // functions if a future change forgets the reset.
    state.ensuresActive = false;
    state.decreasesActive = false;
    state.resultLocal = -1;
    state.savedDecreasesLocal = -1;
    state.decreasesGlobal = -1;
    state.depthLocal = -1;
    state.currentEnsures = null;
    state.currentFunctionName = null;
    returns = null;

    state.inFunction = false;
    state.popScope();
    try {
      module.addCode(index, current.encode(module));
    } catch (final RuntimeException error) {
      throw new CompilerException(
          "WASM backend: failed to encode user function '"
              + function.name()
              + "' in module '"
              + state.name
              + "': "
              + error.getMessage(),
          error);
    }
    current = null;
  }

  // ========== Ownership ==========

  /** Record that the local {@code slot}, holding the variable {@code name}, owns its value. */
  private void hold(final String name, final int slot) {
    final var kind = state.resolvePrimitive(name);
    if (!WasmOperand.isPlain(kind)) held.add(new WasmOperand(slot, kind, true));
  }

  private boolean isHeld(final int slot) {
    return held.stream().anyMatch(local -> local.slot() == slot);
  }

  /** Evaluate {@code node} into a local, whose value is used after {@code later} is evaluated. */
  private WasmOperand operand(final ASTNode node, final ASTNode... later) {
    emit(node);
    final var kept = isChanged(node, Arrays.asList(later));
    if (kept) WasmEmit.keep(current, state, kind(node));
    final var slot = current.addLocal(WasmOpcode.TYPE_I64);
    current.emitLocalSet(slot);
    return new WasmOperand(
        slot, kind(node), kept || !(node instanceof LiteralNode) && !borrows(node));
  }

  /** True when {@code node} borrows from a variable that code in {@code later} writes to. */
  private boolean isChanged(final ASTNode node, final Iterable<ASTNode> later) {
    return borrows(node) && Writes.change(node, later);
  }

  /** Release {@code operand} if it was only for one use. */
  private void discard(final WasmOperand operand) {
    if (operand.owned()) release(operand);
  }

  private void release(final WasmOperand operand) {
    WasmEmit.release(current, state, operand.slot(), operand.kind());
  }

  /** Leave a scope: release the locals kept since {@code held} had {@code mark} entries. */
  private void releaseTo(final int mark) {
    final var scope = held.subList(mark, held.size());
    scope.forEach(this::release);
    scope.clear();
  }

  /**
   * True when {@link #emit} leaves a reference that belongs to a variable or to a field of one.
   * Every other expression leaves a reference that its user takes over.
   */
  private boolean borrows(final ASTNode node) {
    return switch (node) {
      case VariableReferenceNode reference -> isLocal(reference) || constant(reference) != null;
      case FieldAccessNode access -> borrows(access.receiver());
      default -> false;
    };
  }

  /**
   * True when {@code function} takes over the reference to an argument: when it writes to the
   * parameter, or may put a default value in it. Other parameters are borrowed, which saves a
   * retain and a release for each call.
   */
  private boolean takes(final FunctionDeclarationNode function, final int index) {
    if (index >= function.parameters().size()) return false;
    final var parameter = function.parameters().get(index);
    return parameter.hasDefault()
        || writes
            .computeIfAbsent(function, ignored -> Writes.of(function.code()))
            .contains(parameter.name());
  }

  /** Emit arguments and the call, and release the temporary values that the callee borrowed. */
  private void emitCall(
      final FunctionCallNode node, final IntPredicate taken, final Runnable call) {
    final var arguments = node.arguments();
    // Builtins look at the values themselves, and the parameters in their modules are only
    // examples.
    final var function =
        node.hasPrefix() && node.prefix().equals(BuiltinRegistry.module(node.name()))
            ? null
            : declaration(node);
    final var parameters = function == null ? List.<ParameterNode>of() : function.parameters();
    final var temporaries = new ArrayList<WasmOperand>();
    for (int i = 0; i < arguments.size(); i++) {
      final var argument = arguments.get(i);
      final var type = i < parameters.size() ? parameters.get(i).type() : null;
      if (taken.test(i)) {
        emitOwning(argument);
        emitExpect(type, argument);
        continue;
      }
      emit(argument);
      emitExpect(type, argument);
      final var kind = kind(argument);
      if (argument instanceof LiteralNode || WasmOperand.isPlain(kind)) continue;
      if (borrows(argument)) {
        if (!isChanged(argument, arguments.subList(i + 1, arguments.size()))) continue;
        WasmEmit.keep(current, state, kind);
      }
      final var slot = current.addLocal(WasmOpcode.TYPE_I64);
      current.emitLocalTee(slot);
      temporaries.add(new WasmOperand(slot, kind, true));
    }
    call.run();
    temporaries.forEach(this::release);
  }

  /** Leave the old value of an assignment's target on the stack, and void in its place. */
  private void take(final List<String> parts) {
    if (parts.size() == 1) {
      final var slot = state.resolveLocal(parts.getFirst());
      current.emitLocalGet(slot);
      current.emitI64Const(WasmRuntime.VOID);
      current.emitLocalSet(slot);
      return;
    }
    final var place = objects.place(current, parts);
    current.emitLocalGet(place.pointer());
    current.emitLoad(WasmOpcode.I64_LOAD, 3, place.offset());
    current.emitLocalGet(place.pointer());
    current.emitI64Const(WasmRuntime.VOID);
    current.emitStore(WasmOpcode.I64_STORE, 3, place.offset());
  }

  /** True when {@code call} takes over the reference to the argument at {@code index}. */
  private boolean takes(final FunctionCallNode call, final int index) {
    if (isAppend(call)) return true;
    final var function = declaration(call);
    return function != null && takes(function, index);
  }

  private boolean isAppend(final FunctionCallNode call) {
    return "append".equals(call.name())
        && !registry.isClosure(call)
        && call.arguments().size() == 2
        && (call.hasPrefix()
            ? call.prefix().equals(BuiltinRegistry.module("append"))
            : !state.main || symbols.function("append").isEmpty());
  }

  /** The SAFE function that {@code call} runs, or null for builtins, constructors and closures. */
  private FunctionDeclarationNode declaration(final FunctionCallNode call) {
    if (call.hasPrefix()) {
      return registry.program(call.prefix()) != null
          ? registry.functions(call.prefix()).get(call.name())
          : null;
    }
    if (registry.isClosure(call) || !state.main && BuiltinRegistry.isBuiltin(call.name()))
      return null;
    return symbols.declaration(call.name());
  }

  // ========== Static types ==========

  /** The declared type of an expression, or null when it is not known. */
  private WasmTyped typed(final ASTNode node) {
    return switch (node) {
      case VariableReferenceNode reference -> {
        final var constant = constant(reference);
        var type = constant != null ? constant.type() : null;
        if (isLocal(reference)) type = state.declared(reference.parts().getFirst());
        final var start = constant != null ? constant.parts() : 1;
        for (final var part : reference.parts().subList(start, reference.parts().size())) {
          type = field(type, part);
        }
        yield type;
      }
      case FieldAccessNode access -> field(typed(access.receiver()), access.field());
      case IndexAccessNode access -> element(typed(access.container()), access.index());
      case IfExpressionNode choice -> typed(choice.then());
      case FunctionCallNode call -> result(call);
      case ObjectCreationNode object ->
          new WasmTyped(state.moduleKey(), new TypeNode(node.line(), node.column(), object.type()));
      case ListLiteralNode list when !list.elements().isEmpty() ->
          list(typed(list.elements().getFirst()));
      default -> null;
    };
  }

  private static WasmTyped list(final WasmTyped element) {
    if (element == null) return null;
    return new WasmTyped(
        element.module(), TypeNode.withParameters(0, 0, "list", List.of(element.type())));
  }

  private WasmTyped field(final WasmTyped struct, final String name) {
    if (struct == null) return null;
    final var key = types.nominal(struct.module(), struct.type());
    return key != null ? types.declared(key, name) : null;
  }

  private static WasmTyped element(final WasmTyped container, final ASTNode index) {
    if (container == null) return null;
    return switch (container.type().name()) {
      case "list" -> container.parameter(0);
      case "map" -> container.parameter(1);
      case "tuple" ->
          index instanceof LiteralNode.IntLiteral literal
              ? container.parameter((int) literal.value())
              : null;
      default -> null;
    };
  }

  private WasmTyped result(final FunctionCallNode call) {
    if (registry.isClosure(call)) return null;
    final var function = declaration(call);
    final var signature = function != null ? function : BuiltinRegistry.signature(call.name());
    if (signature == null || signature.returns() == null) return null;
    final var name = signature.returns().fullName();
    if (!name.contains("?")) {
      return new WasmTyped(
          call.hasPrefix() ? call.prefix() : state.moduleKey(), signature.returns());
    }
    final var known = registry.result(call);
    if (known != null) return new WasmTyped(state.moduleKey(), known);
    // A generic function that returns its first parameter's type, such as slice or reverse.
    final var parameters = signature.parameters();
    return !parameters.isEmpty()
            && !call.arguments().isEmpty()
            && name.equals(parameters.getFirst().type().fullName())
        ? typed(call.arguments().getFirst())
        : null;
  }

  /** The name of the type of an expression, or null when it is not known. */
  private String kind(final ASTNode node) {
    return switch (node) {
      case LiteralNode.IntLiteral ignored -> "int";
      case LiteralNode.UintLiteral ignored -> "uint";
      case LiteralNode.FloatLiteral ignored -> "float";
      case LiteralNode.StringLiteral ignored -> "string";
      case LiteralNode.BoolLiteral ignored -> "boolean";
      case StringInterpolationNode ignored -> "string";
      case BinaryExpressionNode expression -> {
        final var operator = expression.operator();
        if (WasmBinaryEmitter.isTest(operator)) yield "boolean";
        final var left = kind(expression.left());
        if ("<<".equals(operator) || ">>".equals(operator)) {
          yield WasmOperand.isNumber(left) ? left : null;
        }
        final var right = kind(expression.right());
        if ("+".equals(operator) && ("string".equals(left) || "string".equals(right))) {
          yield "string";
        }
        if (!WasmOperand.isNumber(left) || !WasmOperand.isNumber(right)) yield null;
        if ("float".equals(left) || "float".equals(right)) yield "float";
        yield left.equals(right) ? left : "uint";
      }
      case UnaryExpressionNode expression ->
          "!".equals(expression.operator()) ? "boolean" : kind(expression.operand());
      default -> {
        if (registry.owner(node) != null) yield registry.owner(node).name();
        final var type = typed(node);
        yield type == null ? null : type.type().fullName();
      }
    };
  }

  private SymbolKey nominal(final WasmTyped type) {
    return type != null ? types.nominal(type.module(), type.type()) : null;
  }

  /**
   * Emit the contract epilogue for the function currently being compiled. The would-be return value
   * must be on top of the stack on entry; this helper:
   *
   * <ol>
   *   <li>Stores TOS into {@code __result__}.
   *   <li>Evaluates {@code ensures} (if active) with {@code result} bound, trapping if the
   *       postcondition is false.
   *   <li>Restores the parent call's decreases measure (if active).
   *   <li>Pushes {@code __result__} back onto TOS.
   * </ol>
   */
  private void emitFunctionEpilogue() {
    if (state.ensuresActive) {
      current.emitLocalSet(state.resultLocal);
      // The clause sees the parameters and `result`, but not the variables of the body.
      final var body = state.leaveScope();
      state.pushScope();
      state.scope().put("result", state.resultLocal);
      state.declare("result", new WasmTyped(state.moduleKey(), returns));
      require(
          state.currentEnsures,
          "Ensures contract failed for function: " + state.label(state.currentFunctionName));
      state.popScope();
      state.enterScope(body);
      current.emitLocalGet(state.resultLocal);
    }
    if (state.decreasesActive) {
      // Restore the parent's measure so reentrant callers see the correct
      // value when this function returns.
      current.emitLocalGet(state.savedDecreasesLocal);
      current.emitGlobalSet(state.decreasesGlobal);
    }
    ascend();
  }

  /** The runtime counts the calls that are inside each other. */
  private void descend(final String label) {
    final var depth = current.addLocal(WasmOpcode.TYPE_I32);
    state.depthLocal = depth;
    current.emitI32Const(WasmRuntime.DEPTH);
    current.emitI32Const(WasmRuntime.DEPTH);
    current.emitLoad(I32_LOAD, 2, 0);
    current.emitLocalTee(depth);
    current.emitI32Const(1);
    current.emit(I32_ADD);
    current.emitStore(I32_STORE, 2, 0);
    current.emitLocalGet(depth);
    current.emitI32Const(WasmRuntime.LIMIT);
    current.emitLoad(I32_LOAD, 2, 0);
    current.emit(I32_GE_S);
    current.emitIf(WasmOpcode.TYPE_VOID);
    current.emitI32Const(intern(label));
    current.emitCall(state.host("safe_deep"));
    current.emit(END);
  }

  private void ascend() {
    current.emitI32Const(WasmRuntime.DEPTH);
    current.emitLocalGet(state.depthLocal);
    current.emitStore(I32_STORE, 2, 0);
  }

  /** Stop the program with {@code message} if {@code condition} is false. */
  private void require(final ASTNode condition, final String message) {
    test(condition);
    current.emit(I32_EQZ);
    current.emitIf(WasmOpcode.TYPE_VOID);
    current.emitI32Const(intern(message));
    current.emitCall(state.host("safe_stop"));
    current.emit(END);
  }

  /**
   * Emit the {@code _start} entry point that initialises the heap and runs the program's top-level
   * statements.
   */
  private void emitStart(final ProgramNode program) {
    final var type = module.addType(new int[] {}, new int[] {});
    final var index = module.addFunction(type);
    module.exportFunction("_start", index);

    current = new WasmFunction(index, type, 0);
    held = new ArrayList<>();
    state.pushScope();
    state.inFunction = true;

    // The heap starts after the texts of the program, whose end is only known when all code exists.
    final var heap = module.addGlobal(WasmOpcode.TYPE_I32, false, 0);
    state.heap = heap;
    current.emitGlobalGet(heap);
    current.emitCall(state.host("safe_set_heap"));

    // The names of structs and enums, for printing.
    current.emitI32Const(intern(types.structNames()));
    current.emitI32Const(intern(types.enumNames()));
    current.emitCall(state.host("safe_describe"));

    prepare(program);

    // Emit each top-level statement (declarations are handled separately).
    for (final var statement : program.statements()) {
      emit(statement);
    }

    current.emitCall(state.host("safe_finish"));

    state.inFunction = false;
    state.popScope();
    try {
      module.addCode(index, current.encode(module));
    } catch (final RuntimeException error) {
      throw new CompilerException(
          "WASM backend: failed to encode _start function in module '"
              + state.name
              + "': "
              + error.getMessage(),
          error);
    }
    current = null;
  }

  /**
   * Put a text into the data section, and return the address of its first character. There is a
   * zero byte after it, so it is also a C string. In front of it is what {@code SAFEString} has
   * there: the length, the room for characters, and a header whose count never changes.
   */
  private int intern(final String text) {
    final var existing = state.strings.get(text);
    if (existing != null) return existing;
    final var bytes = text.getBytes(StandardCharsets.UTF_8);
    final var ascii = bytes.length == text.length();
    final var block =
        ByteBuffer.allocate(16 + bytes.length + 1)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(bytes.length)
            .putInt(bytes.length)
            .put(header(WasmRuntime.KIND_STRING, ascii ? 1 : 0))
            .put(bytes);
    final var address = data(block.array()) + 16;
    state.strings.put(text, address);
    return address;
  }

  /** The header of a block that exists as long as the program. */
  private static byte[] header(final int kind, final int meta) {
    return ByteBuffer.allocate(8)
        .order(ByteOrder.LITTLE_ENDIAN)
        .putInt(-1)
        .put((byte) kind)
        .put((byte) 0)
        .putShort((short) meta)
        .array();
  }

  private int data(final byte[] content) {
    final var address = state.dataOffset;
    module.addData(address, content);
    state.dataOffset = (address + content.length + 7) & ~7;
    return address;
  }

  /** The value of a literal. Texts and large numbers are in the data section. */
  private long literal(final LiteralNode node) {
    return switch (node) {
      case LiteralNode.IntLiteral number -> integer(number.value());
      case LiteralNode.UintLiteral number ->
          number.value() >>> 60 == 0
              ? number.value() << WasmRuntime.TAG_BITS | WasmRuntime.TAG_UINT
              : number(number.value(), WasmRuntime.KIND_UINT);
      case LiteralNode.FloatLiteral number -> decimal(number.value());
      case LiteralNode.BoolLiteral bool -> bool.value() ? WasmRuntime.TRUE : WasmRuntime.FALSE;
      case LiteralNode.StringLiteral string -> text(string.value());
    };
  }

  private long text(final String value) {
    return WasmRuntime.address(intern(value), WasmRuntime.TAG_STRING);
  }

  private long integer(final long value) {
    final var word = WasmRuntime.tagged(value);
    return word == WasmRuntime.VOID ? number(value, WasmRuntime.KIND_INT) : word;
  }

  private long decimal(final double value) {
    final var word = WasmRuntime.tagged(value);
    return word == WasmRuntime.VOID
        ? number(Double.doubleToRawLongBits(value), WasmRuntime.KIND_FLOAT)
        : word;
  }

  /** The value of a number that does not fit into a value itself. */
  private long number(final long bits, final int kind) {
    final var address =
        state.numbers.computeIfAbsent(
            List.of((long) kind, bits),
            ignored ->
                data(
                        ByteBuffer.allocate(16)
                            .order(ByteOrder.LITTLE_ENDIAN)
                            .put(header(kind, 0))
                            .putLong(bits)
                            .array())
                    + 8);
    return WasmRuntime.address(address, WasmRuntime.TAG_NUMBER);
  }

  // ========== Visitor entry helper ==========

  /**
   * Compile {@code node} into the active function and return the nominal type of the value it
   * leaves on the stack, or {@code null} if the value has no static nominal type (primitive int,
   * list, void, etc.).
   */
  private SymbolKey emit(final ASTNode node) {
    return node.accept(this);
  }

  private CompilerException unsupported(final String node) {
    return new CompilerException(
        "WASM backend: " + node + " not yet implemented in WasmCompiler reconstruction");
  }

  /** True when {@code type} is {@code float} or a union that includes {@code float}. */
  private static boolean acceptsFloat(final TypeNode type) {
    if (type == null) return false;
    if (type.isVariable() || "float".equals(type.fullName())) return true;
    if (type.isUnion() && type.members() != null) {
      for (final var member : type.members()) {
        if ("float".equals(member.fullName())) return true;
      }
    }
    return false;
  }

  /** Stop the program if the local {@code slot}, an argument of {@code name}, is NaN. */
  private void emitNaNReject(final int slot, final String name) {
    current.emitLocalGet(slot);
    current.emitI64Const(WasmRuntime.NAN);
    current.emit(I64_EQ);
    current.emitIf(WasmOpcode.TYPE_VOID);
    current.emitI32Const(intern(name));
    current.emitCall(state.host("safe_reject"));
    current.emit(END);
  }

  /** Leave 1 on the stack if the condition {@code node} holds, otherwise 0. */
  private void test(final ASTNode node) {
    switch (node) {
      case LiteralNode.BoolLiteral literal -> current.emitI32Const(literal.value() ? 1 : 0);
      case BinaryExpressionNode expression when WasmBinaryEmitter.isTest(expression.operator()) ->
          binary.test(expression);
      case UnaryExpressionNode expression when "!".equals(expression.operator()) -> {
        test(expression.operand());
        current.emit(I32_EQZ);
      }
      default -> {
        final var value = operand(node);
        current.emitLocalGet(value.slot());
        if (value.is("boolean")) {
          current.emitI64Const(WasmRuntime.TRUE);
          current.emit(I64_EQ);
        } else {
          current.emitCall(state.host("safe_truth"));
        }
        discard(value);
      }
    }
  }

  // ========== AST visitor methods ==========
  //
  // Each visit method below is a placeholder. They are intentionally explicit
  // (rather than inheriting AbstractASTVisitor's no-op default) so that any
  // accidental use produces a clear failure rather than silent miscompilation.

  @Override
  public SymbolKey visitProgram(final ProgramNode node) {
    // Imports were already added in compile() phase A so the WASM
    // import/local function boundary stays stable. Walk declarations next.

    // Pre-register every user function in this program so call sites emitted
    // later can reference them by index regardless of source order. We also
    // pre-register module constants as 0-arg accessor functions so importing
    // modules can call them by name.
    for (final var declaration : node.declarations()) {
      if (declaration instanceof FunctionDeclarationNode function) {
        registerFunction(function);
      } else if (declaration instanceof VariableDeclarationNode constant) {
        registerConstant(constant);
        constants.put(constant.name(), new WasmTyped(state.moduleKey(), constant.type()));
      }
    }

    // Phase 4: emit each user function body and constant accessor body.
    for (final var declaration : node.declarations()) {
      if (declaration instanceof FunctionDeclarationNode function) {
        emitFunctionBody(function);
      } else if (declaration instanceof VariableDeclarationNode constant) {
        emitConstantBody(constant);
      }
    }

    // Phase 5: emit the main entry point if this is the top-level program.
    if (state.main) {
      emitStart(node);
    } else if (calculates()) {
      emitPrepare(node);
    }

    // Phase 6: drain the deferred queue (builtin stub bodies, lambdas, etc.).
    while (!state.deferred.isEmpty()) {
      final var pending = new ArrayList<>(state.deferred);
      state.deferred.clear();
      for (final var task : pending) {
        try {
          task.run();
        } catch (final RuntimeException error) {
          throw new CompilerException(
              "WASM backend: deferred emission failed in module '"
                  + state.name
                  + "': "
                  + error.getMessage(),
              error);
        }
      }
    }

    if (state.main) module.patchGlobal(state.heap, state.dataEnd());

    // Phase 7: install the lambda function table entries. Each entry binds a
    // table slot to the WASM function index of a planned lambda body.
    for (var i = 0; i < state.tableEntries.size(); i++) {
      module.addElement(state.tableOffset + i, state.tableEntries.get(i));
    }
    return null;
  }

  @Override
  public SymbolKey visitFunctionDeclaration(final FunctionDeclarationNode node) {
    // The two-pass walker in visitProgram already handles function declarations,
    // so this entry point is only reached for nested declarations (which SAFE
    // does not currently allow). Throw to surface any future regression early.
    throw unsupported("nested FunctionDeclarationNode");
  }

  @Override
  public SymbolKey visitVariableDeclaration(final VariableDeclarationNode node) {
    if (node.hasInitializer()) {
      emitOwning(node.initializer());
      emitExpect(node.type(), node.initializer());
    } else {
      current.emitI64Const(WasmRuntime.VOID);
    }
    final var slot = state.allocLocal(current, node.name(), resolver.nominalType(node.type()));
    current.emitLocalSet(slot);
    state.declare(node.name(), new WasmTyped(state.moduleKey(), node.type()));
    hold(node.name(), slot);
    return null;
  }

  @Override
  public SymbolKey visitAssignment(final AssignmentNode node) {
    final var parts = node.parts();
    final var name = parts.getFirst();
    final var local = state.resolveLocal(name);
    if (local < 0) {
      throw new CompilerException("WASM backend: unresolved assignment target '" + name + "'");
    }
    final var declared = parts.size() == 1 ? state.declared(name) : null;
    final var type = declared == null ? null : declared.type();
    final var kind =
        parts.size() == 1
            ? state.resolvePrimitive(name)
            : kind(new VariableReferenceNode(node.line(), node.column(), parts));
    if (parts.size() == 1 && WasmOperand.isPlain(kind)) {
      emit(node.value());
      emitExpect(type, node.value());
      current.emitLocalSet(local);
      return null;
    }
    final var outer = handover;
    handover =
        WasmOperand.isNumber(kind)
            ? Set.of()
            : "string".equals(kind)
                ? extended(node.value(), parts)
                : Handover.of(node.value(), parts, this::takes);
    emitOwning(node.value());
    emitExpect(type, node.value());
    handover = outer;
    final var value = current.addLocal(WasmOpcode.TYPE_I64);
    current.emitLocalSet(value);
    if (parts.size() == 1) {
      release(new WasmOperand(local, kind, true));
      current.emitLocalGet(value);
      current.emitLocalSet(local);
    } else {
      objects.store(current, objects.place(current, parts), value);
    }
    return null;
  }

  /** The read of {@code target} in {@code target = target + ...}, whose text can grow in place. */
  private Set<ASTNode> extended(final ASTNode value, final List<String> target) {
    var node = value;
    while (node instanceof BinaryExpressionNode sum
        && "+".equals(sum.operator())
        && "string".equals(kind(sum.left()))
        && Handover.mentions(sum.right(), target.getFirst()) == 0) {
      node = sum.left();
    }
    return node != value && Handover.reads(node, target)
        ? Set.of(node)
        : Handover.of(value, target, this::takes);
  }

  /**
   * Emit {@code node} so the value left on the stack is a reference that the code using it takes
   * over, and return its nominal type.
   */
  private SymbolKey emitOwning(final ASTNode node) {
    if (handover.contains(node)) {
      final var parts = ((VariableReferenceNode) node).parts();
      take(parts);
      return nominal(typed(node));
    }
    if (node instanceof IfExpressionNode ifExpr) {
      test(ifExpr.condition());
      current.emitIf(WasmOpcode.TYPE_I64);
      final var type = emitOwning(ifExpr.then());
      current.emit(ELSE);
      if (ifExpr.hasOtherwise()) {
        emitOwning(ifExpr.otherwise());
      } else {
        current.emitI64Const(WasmRuntime.VOID);
      }
      current.emit(END);
      return type;
    }
    if (node instanceof CaseExpressionNode branches) {
      return emitCase(branches);
    }
    if (node instanceof DoExpressionNode block) {
      return emitDo(block);
    }
    final var type = emit(node);
    if (borrows(node)) WasmEmit.keep(current, state, kind(node));
    return type;
  }

  @Override
  public SymbolKey visitForStatement(final ForStatementNode node) {
    // The loop holds its own reference, so writes in the body do not change what it iterates.
    emitOwning(node.iterable());
    current.emitCall(state.host("safe_iterate"));
    final var iterable = current.addLocal(WasmOpcode.TYPE_I64);
    current.emitLocalTee(iterable);
    WasmEmit.pointer(current);
    final var list = current.addLocal(WasmOpcode.TYPE_I32);
    current.emitLocalSet(list);
    final var mark = held.size();
    held.add(new WasmOperand(iterable, "list", true));

    // The address of the next element, and the one after the last.
    final var next = current.addLocal(WasmOpcode.TYPE_I32);
    current.emitLocalGet(list);
    current.emitI32Const(WasmRuntime.FIELDS);
    current.emit(I32_ADD);
    current.emitLocalSet(next);
    final var end = current.addLocal(WasmOpcode.TYPE_I32);
    current.emitLocalGet(next);
    current.emitLocalGet(list);
    current.emitLoad(I32_LOAD, 2, 0);
    current.emitI32Const(3);
    current.emit(I32_SHL);
    current.emit(I32_ADD);
    current.emitLocalSet(end);

    // Push a fresh scope for the loop variable.
    state.pushScope();
    final var source = typed(node.iterable());
    final var item =
        source != null
            ? source.parameter(0)
            : node.iterable() instanceof RangeNode
                ? new WasmTyped(state.moduleKey(), new TypeNode(node.line(), node.column(), "int"))
                : null;
    final var loopVar = state.allocLocal(current, node.variable(), nominal(item));
    state.declare(node.variable(), item);
    hold(node.variable(), loopVar);

    current.emitBlock(WasmOpcode.TYPE_VOID);
    current.emitLoop(WasmOpcode.TYPE_VOID);
    current.emitLocalGet(next);
    current.emitLocalGet(end);
    current.emit(I32_GE_U);
    current.emitBrIf(1);

    current.emitLocalGet(next);
    current.emitLoad(WasmOpcode.I64_LOAD, 3, 0);
    WasmEmit.keep(current, state, state.resolvePrimitive(node.variable()));
    current.emitLocalSet(loopVar);

    for (final var statement : node.body()) {
      emit(statement);
    }

    // Drop what this iteration kept: the loop variable and the variables the body declares.
    releaseTo(mark + 1);

    current.emitLocalGet(next);
    current.emitI32Const(8);
    current.emit(I32_ADD);
    current.emitLocalSet(next);
    current.emitBr(0);

    current.emit(END); // loop
    current.emit(END); // block

    releaseTo(mark);
    state.popScope();
    return null;
  }

  @Override
  public SymbolKey visitWhileStatement(final WhileStatementNode node) {
    // Constrained while: the bound is pre-evaluated and decremented each
    // iteration; exit when the bound hits zero or the user condition is false.
    final var bound = operand(node.bound());
    current.emitLocalGet(bound.slot());
    current.emitCall(state.host("safe_bound"));
    final var remaining = current.addLocal(WasmOpcode.TYPE_I64);
    current.emitLocalSet(remaining);
    discard(bound);

    current.emitBlock(WasmOpcode.TYPE_VOID);
    current.emitLoop(WasmOpcode.TYPE_VOID);

    // if remaining <= 0, exit
    current.emitLocalGet(remaining);
    current.emitI64Const(0);
    current.emit(I64_LE_S);
    current.emitBrIf(1);

    // if !condition, exit
    test(node.condition());
    current.emit(I32_EQZ);
    current.emitBrIf(1);

    final var mark = held.size();
    state.pushScope();
    for (final var statement : node.body()) {
      emit(statement);
    }
    state.popScope();
    releaseTo(mark);

    // remaining = remaining - 1; continue
    current.emitLocalGet(remaining);
    current.emitI64Const(1);
    current.emit(I64_SUB);
    current.emitLocalSet(remaining);
    current.emitBr(0);
    current.emit(END);
    current.emit(END);
    return null;
  }

  @Override
  public SymbolKey visitReturn(final ReturnNode node) {
    // Callers own the result. A returned variable hands its reference over, so it is not released.
    var returned = -1;
    if (!node.hasExpression()) {
      current.emitI64Const(WasmRuntime.VOID);
    } else {
      if (node.expression() instanceof VariableReferenceNode reference
          && reference.parts().size() == 1
          && isHeld(state.resolveLocal(reference.parts().getFirst()))) {
        returned = state.resolveLocal(reference.parts().getFirst());
        current.emitLocalGet(returned);
      } else {
        emitOwning(node.expression());
        emitExpect(returns, node.expression());
      }
    }
    emitFunctionEpilogue();
    for (final var local : held) if (local.slot() != returned) release(local);
    current.emit(RETURN);
    return null;
  }

  @Override
  public SymbolKey visitExpressionStatement(final ExpressionStatementNode node) {
    // Every expression leaves a tagged i64 on the stack; an expression
    // statement discards it.
    emit(node.expression());
    if (borrows(node.expression())) {
      current.emit(DROP);
    } else {
      current.emitCall(state.host("safe_drop"));
    }
    return null;
  }

  @Override
  public SymbolKey visitBinaryExpression(final BinaryExpressionNode node) {
    binary.emit(node);
    return null;
  }

  @Override
  public SymbolKey visitUnaryExpression(final UnaryExpressionNode node) {
    switch (node.operator()) {
      case "-" -> {
        if (node.operand() instanceof LiteralNode.IntLiteral literal) {
          current.emitI64Const(integer(-literal.value()));
        } else if (node.operand() instanceof LiteralNode.FloatLiteral literal) {
          current.emitI64Const(decimal(-literal.value()));
        } else {
          apply("safe_negate", node.operand());
        }
      }
      case "!" -> {
        test(node);
        WasmEmit.bool(current);
      }
      case "~" -> apply("safe_invert", node.operand());
      default ->
          throw new CompilerException(
              "WASM backend: unsupported unary operator '" + node.operator() + "'");
    }
    return null;
  }

  /** Call a function of the runtime that borrows one value and returns another. */
  private void apply(final String function, final ASTNode node) {
    final var value = operand(node);
    current.emitLocalGet(value.slot());
    current.emitCall(state.host(function));
    discard(value);
  }

  @Override
  public SymbolKey visitIfExpression(final IfExpressionNode node) {
    return emitOwning(node);
  }

  @Override
  public SymbolKey visitCaseExpression(final CaseExpressionNode node) {
    return emitOwning(node);
  }

  /** Emit a case expression. The result is owned, whichever arm is taken. */
  private SymbolKey emitCase(final CaseExpressionNode node) {
    // Evaluate the subject once and save it in a local; the case compiler
    // re-reads it for every pattern test.
    final var type = emit(node.subject());
    final var kept = isChanged(node.subject(), node.arms());
    if (kept) WasmEmit.keep(current, state, kind(node.subject()));
    final var subject = current.addLocal(WasmOpcode.TYPE_I64);
    current.emitLocalSet(subject);
    // A temporary value lives until the end, because the variables of the patterns borrow from it.
    final var mark = held.size();
    if (kept || !borrows(node.subject()) && !(node.subject() instanceof LiteralNode)) {
      held.add(new WasmOperand(subject, kind(node.subject()), true));
    }
    final var result =
        cases.compile(current, node, node.branches(), subject, type, this::emitOwning);
    releaseTo(mark);
    return result;
  }

  @Override
  public SymbolKey visitFunctionCall(final FunctionCallNode node) {
    final var known = emitFunctionCall(node);
    final var type = registry.result(node);
    return known != null || type == null ? known : resolver.unambiguous(type);
  }

  /**
   * Stop the program if {@code node}, whose value is on the stack, does not give a {@code type}.
   * Only generic code can cause that, and the operators on declared variables do not look again.
   */
  private void emitExpect(final TypeNode type, final ASTNode node) {
    final var tag = type == null ? -1 : WasmRuntime.tag(type.name());
    if (tag < 0 || !generic(node)) return;
    final var value = current.addLocal(WasmOpcode.TYPE_I64);
    // The runtime looks again, because not all numbers have the tag of their type.
    current.emitLocalTee(value);
    current.emitI64Const(WasmRuntime.TAG_MASK);
    current.emit(I64_AND);
    current.emitI64Const(tag);
    current.emit(I64_NE);
    current.emitIf(WasmOpcode.TYPE_VOID);
    current.emitLocalGet(value);
    current.emitI32Const(tag);
    current.emitI32Const(intern(type.fullName()));
    current.emitCall(state.host("safe_expect"));
    current.emit(END);
    current.emitLocalGet(value);
  }

  /** True if the value may come from generic code, which can give another type than expected. */
  private boolean generic(final ASTNode node) {
    return switch (node) {
      case FunctionCallNode call -> registry.result(call) != null;
      case IfExpressionNode choice -> generic(choice.then()) || generic(choice.otherwise());
      case CaseExpressionNode choice ->
          choice.hasFallback() && generic(choice.fallback())
              || choice.branches().stream()
                  .anyMatch(
                      branch ->
                          branch.pattern() instanceof EnumPatternNode pattern
                                  && pattern.hasBindings()
                              || generic(branch.result()));
      case DoExpressionNode block -> generic(block.expression());
      case FieldAccessNode access -> registry.read(access) != null;
        // The variables of patterns are not declared.
      case VariableReferenceNode reference ->
          registry.read(reference) != null
              || isLocal(reference)
                  && reference.parts().size() == 1
                  && state.declared(reference.parts().getFirst()) == null;
      case null, default -> false;
    };
  }

  private SymbolKey emitFunctionCall(final FunctionCallNode node) {
    if (registry.isClosure(node)) return emitClosure(node);

    final var owner = registry.owner(node);
    if (owner != null) {
      return emitVariantConstruction(types.variant(owner, node.name()), node.arguments());
    }

    // Struct construction: `Point(3, 4)`. These also parse as FunctionCallNode.
    if (!node.hasPrefix()) {
      final var structKey = types.nominal(state.moduleKey(), node.name());
      if (structKey != null && types.struct(structKey) != null) {
        return emitStructConstruction(structKey, node.arguments());
      }
    }

    // Module-prefixed call: io:println(...) or types:Ok(7)
    if (node.hasPrefix()) {
      // Module-qualified enum variant constructor.
      final var prefixedVariant = types.variant(node.prefix(), node.name());
      if (prefixedVariant != null) {
        return emitVariantConstruction(prefixedVariant, node.arguments());
      }
      if (isAppend(node)) return emitAppend(node, true);
      final var qualified = node.prefix() + "$" + node.name();
      final var imported = state.moduleImports.get(qualified);
      if (imported == null) {
        // A builtin that its module has no function for, such as std:range.
        if (BuiltinRegistry.isBuiltin(node.name())
            && node.prefix().equals(BuiltinRegistry.module(node.name()))) {
          return emitBuiltin(node);
        }
        throw new CompilerException(
            "WASM backend: unresolved module call '" + node.prefix() + ":" + node.name() + "'");
      }
      emitCall(
          node,
          index -> takes(node, index),
          () -> {
            padArgs(node.arguments().size(), state.moduleImportArities.get(qualified));
            current.emitCall(imported);
          });
      return returnTypeOfModuleFunction(node.prefix(), node.name());
    }

    if (isAppend(node)) return emitAppend(node, false);

    // Inside a module, builtins shadow user-defined functions of the same
    // name (so io.safe's `println(s)` calls the builtin, not itself).
    if (!state.main && BuiltinRegistry.isBuiltin(node.name())) {
      return emitBuiltin(node);
    }

    // User-defined function in this module.
    final var local = symbols.function(node.name());
    if (local.isPresent()) {
      emitCall(
          node,
          index -> takes(node, index),
          () -> {
            padArgs(node.arguments().size(), symbols.arity(node.name()).orElse(0));
            current.emitCall(local.getAsInt());
          });
      return returnTypeOf(node.name());
    }

    if (BuiltinRegistry.isBuiltin(node.name())) {
      return emitBuiltin(node);
    }

    // Calls in a module that was not analyzed are not recorded.
    if (state.resolveLocal(node.name()) >= 0) return emitClosure(node);
    final var variant = types.variant(state.moduleKey(), node.name());
    if (variant != null) return emitVariantConstruction(variant, node.arguments());

    throw new CompilerException("WASM backend: unresolved function call '" + node.name() + "'");
  }

  /** Call the function held by a variable. Its first argument is the block with the captures. */
  private SymbolKey emitClosure(final FunctionCallNode node) {
    final var function = operand(node.reference(), node.arguments().toArray(ASTNode[]::new));
    current.emitLocalGet(function.slot());
    WasmEmit.pointer(current);
    final var closure = current.addLocal(WasmOpcode.TYPE_I32);
    current.emitLocalTee(closure);
    final var parameters = new int[1 + node.arguments().size()];
    Arrays.fill(parameters, WasmOpcode.TYPE_I64);
    parameters[0] = WasmOpcode.TYPE_I32;
    final var type = module.addType(parameters, new int[] {WasmOpcode.TYPE_I64});
    emitCall(
        node,
        index -> false,
        () -> {
          current.emitLocalGet(closure);
          current.emitLoad(I32_LOAD, 2, 0);
          current.emitCallIndirect(type, 0);
        });
    discard(function);
    return null;
  }

  /** Call a builtin, which only reads its arguments. */
  private SymbolKey emitBuiltin(final FunctionCallNode node) {
    final var name = node.name();
    for (final var capability : BuiltinRegistry.capabilities(name)) {
      if (capabilities.granted(capability)) continue;
      throw new CompilerException(
          "builtin '"
              + name
              + "' requires capability "
              + capability
              + ", which this build did not grant; rebuild with --allow "
              + capability.name().toLowerCase(Locale.ROOT));
    }
    final var function = state.host(WasmHostBuiltins.function(name));
    emitCall(
        node,
        index -> false,
        () -> {
          padArgs(node.arguments().size(), BuiltinRegistry.signature(name).parameters().size());
          for (final var type : WasmHostBuiltins.results(name)) {
            final var struct = types.object("file", type);
            current.emitI32Const(struct >= 0 ? struct : types.type("file", type));
          }
          current.emitCall(function);
        });
    return nominal(result(node));
  }

  /** Append takes over both arguments, so a list that nothing else holds grows in place. */
  private SymbolKey emitAppend(final FunctionCallNode node, final boolean checked) {
    for (final var argument : node.arguments()) emitOwning(argument);
    if (checked) {
      final var element = current.addLocal(WasmOpcode.TYPE_I64);
      current.emitLocalTee(element);
      emitNaNReject(element, node.prefix() + ":" + node.name());
    }
    current.emitCall(state.host("safe_add"));
    return null;
  }

  /** Pad missing arguments with tagged VOID up to the callee's declared arity. */
  private void padArgs(final int provided, final Integer arity) {
    if (arity == null) return;
    for (var i = provided; i < arity; i++) {
      current.emitI64Const(WasmRuntime.VOID);
    }
  }

  /** Resolve the nominal return type of a user function defined in this module. */
  private SymbolKey returnTypeOf(final String name) {
    final var declaration = symbols.declaration(name);
    if (declaration == null) return null;
    return resolver.nominalType(declaration.returns());
  }

  /** Resolve the nominal return type of a function imported from another module. */
  private SymbolKey returnTypeOfModuleFunction(final String moduleName, final String functionName) {
    final var program = registry.program(moduleName);
    if (program == null) return null;
    for (final var declaration : program.declarations()) {
      if (declaration instanceof FunctionDeclarationNode function
          && function.name().equals(functionName)) {
        return types.nominal(moduleName, function.returns());
      }
    }
    return null;
  }

  @Override
  public SymbolKey visitVariableReference(final VariableReferenceNode node) {
    final var name = node.parts().getFirst();
    final var owner = registry.owner(node);
    if (owner != null) return emitVariantConstruction(types.variant(owner, name), List.of());

    // Single-part reference may resolve as a zero-arity enum variant
    // (e.g. `None`, `Blue`) before any lexical lookup.
    if (node.parts().size() == 1 && !isLocal(node)) {
      final var variant = types.variant(state.moduleKey(), name);
      if (variant != null && variant.arity() == 0) {
        return emitVariantConstruction(variant, List.of());
      }
    }

    if (isLocal(node)) {
      current.emitLocalGet(state.resolveLocal(name));
      // Walk any trailing parts as field accesses (struct field chain).
      return walkFieldChain(state.resolveValueType(name), node, 1);
    }

    final var constant = constant(node);
    if (constant != null) {
      current.emitCall(constant.accessor());
      final var type = types.nominal(constant.type().module(), constant.type().type());
      return walkFieldChain(type, node, constant.parts());
    }

    // A function used as a value.
    if (node.parts().size() == 1) {
      final var function =
          node.hasPrefix() ? registry.function(node.prefix(), name) : symbols.declaration(name);
      if (function != null) return visitLambda(LambdaNode.of(node.prefix(), function));
    }

    if (!node.hasPrefix() && node.parts().size() == 1 && emitSystemVariable(name)) return null;
    throw new CompilerException("WASM backend: unresolved variable '" + name + "'");
  }

  /** Emits the value of a system variable. */
  private boolean emitSystemVariable(final String name) {
    if (name.equals("MAX_LIST_SIZE")) {
      current.emitCall(state.host("safe_list_limit"));
      return true;
    }
    if (BuiltinRegistry.isHost(name)) {
      current.emitI64Const(text(Host.WASI.value(name)));
      return true;
    }
    final var value = BuiltinRegistry.variables().get(name);
    if (value == null) return false;
    current.emitI64Const(
        value.isString()
            ? text(value.asString())
            : value.isFloat() ? decimal(value.asFloat()) : integer(value.asInt()));
    return true;
  }

  private boolean isLocal(final VariableReferenceNode node) {
    return !node.hasPrefix() && state.resolveLocal(node.parts().getFirst()) >= 0;
  }

  /** The constant that {@code node} refers to, or null when it refers to something else. */
  private Constant constant(final VariableReferenceNode node) {
    if (isLocal(node)) return null;
    final var name = node.parts().getFirst();
    if (node.hasPrefix()) return constant(node.prefix(), name, 1);
    if (constants.containsKey(name)) {
      return new Constant(symbols.function(name).orElseThrow(), constants.get(name), 1);
    }
    if (registry.isQualified(node)) {
      return constant(name, node.parts().get(1), 2);
    }
    final var imported = symbols.importedFunction(name);
    return imported != null ? constant(imported.module(), name, 1) : null;
  }

  private Constant constant(final String module, final String name, final int parts) {
    final var declaration = registry.constant(module, name);
    final var accessor = state.moduleImports.get(module + "$" + name);
    return declaration != null && accessor != null
        ? new Constant(accessor, new WasmTyped(module, declaration.type()), parts)
        : null;
  }

  /**
   * A constant that an expression refers to.
   *
   * @param accessor the function that returns its value, which the caller borrows
   * @param parts how many parts of the reference name the constant; the rest are fields
   */
  private record Constant(int accessor, WasmTyped type, int parts) {}

  /**
   * Walk trailing parts of a {@code VariableReferenceNode} as struct fields, starting from a known
   * receiver type. Returns the type of the final field.
   */
  private SymbolKey walkFieldChain(
      final SymbolKey receiverType, final VariableReferenceNode node, final int start) {
    final var parts = node.parts();
    final var types = registry.read(node); // known only if a type parameter is on the way
    var type = types == null ? receiverType : resolver.unambiguous(types.get(start - 1));
    for (var i = start; i < parts.size(); i++) {
      final var field = parts.get(i);
      WasmEmit.pointer(current);
      final var offset = resolver.fieldOffset(type, field);
      if (offset < 0) {
        throw new CompilerException(
            "WASM backend: cannot resolve field '" + field + "' on " + type);
      }
      current.emitLoad(WasmOpcode.I64_LOAD, 3, 8 + offset * 8);
      type = types == null ? resolver.fieldType(type, field) : resolver.unambiguous(types.get(i));
    }
    return type;
  }

  /**
   * Emit a struct construction given positional arguments. Matches the layout used by {@link
   * WasmObjectCompiler#creation}: an i32 type-id and an i32 field count followed by i64 field
   * slots.
   */
  private SymbolKey emitStructConstruction(
      final SymbolKey structKey, final List<ASTNode> arguments) {
    final var count = arguments.size();
    final var pointer = WasmEmit.block(current, state, 8 + count * 8, WasmRuntime.KIND_OBJECT);
    WasmEmit.store(current, pointer, 0, types.object(structKey));
    WasmEmit.store(current, pointer, 4, count);

    for (var i = 0; i < count; i++) {
      current.emitLocalGet(pointer);
      emitOwning(arguments.get(i));
      current.emitStore(WasmOpcode.I64_STORE, 3, 8 + i * 8);
    }

    current.emitLocalGet(pointer);
    WasmEmit.value(current, WasmRuntime.TAG_OBJECT);
    return structKey;
  }

  /**
   * Emit the WASM instructions that allocate a new enum variant and populate its header + fields.
   * Leaves a tagged enum value on the stack.
   */
  private SymbolKey emitVariantConstruction(
      final TypeRegistry.Variant variant, final List<ASTNode> fields) {
    // Compile each field argument first and stash them in locals so we can
    // write them into the allocated block in any order.
    final var values = new int[fields.size()];
    for (var i = 0; i < fields.size(); i++) {
      emitOwning(fields.get(i));
      values[i] = current.addLocal(WasmOpcode.TYPE_I64);
      current.emitLocalSet(values[i]);
    }
    WasmEmit.variant(current, state, variant, values);
    return variant.owner();
  }

  @Override
  public SymbolKey visitObjectCreation(final ObjectCreationNode node) {
    return objects.creation(current, state.moduleKey(), node);
  }

  @Override
  public SymbolKey visitFieldAssignment(final FieldAssignmentNode node) {
    // Field assignments inside a struct literal are compiled by the object
    // compiler as part of visitObjectCreation; they should never be visited
    // standalone.
    throw unsupported("bare FieldAssignmentNode (expected inside object creation)");
  }

  @Override
  public SymbolKey visitLiteral(final LiteralNode node) {
    current.emitI64Const(literal(node));
    return null;
  }

  @Override
  public SymbolKey visitListLiteral(final ListLiteralNode node) {
    emitList(node.elements());
    return null;
  }

  private void emitList(final List<ASTNode> elements) {
    current.emitI32Const(elements.size());
    current.emitCall(state.host("safe_list"));
    for (final var element : elements) {
      emitOwning(element);
      current.emitCall(state.host("safe_add"));
    }
  }

  @Override
  public SymbolKey visitMapLiteral(final MapLiteralNode node) {
    current.emitI32Const(0);
    current.emitCall(state.host("safe_map"));
    for (final var entry : node.entries()) {
      emitOwning(entry.key());
      emitOwning(entry.value());
      current.emitCall(state.host("safe_put"));
    }
    return null;
  }

  @Override
  public SymbolKey visitAssert(final AssertNode node) {
    if (!node.hasMessage()) {
      require(node.condition(), "Assertion failed");
      return null;
    }
    test(node.condition());
    current.emit(I32_EQZ);
    current.emitIf(WasmOpcode.TYPE_VOID);
    emit(node.message());
    current.emitCall(state.host("safe_assert_fail"));
    current.emit(END);
    return null;
  }

  @Override
  public SymbolKey visitIndexAccess(final IndexAccessNode node) {
    final var container = operand(node.container(), node.index());
    final var index = operand(node.index());
    final var type = typed(node.container());
    final var direct = type != null && "list".equals(type.type().name()) && index.is("int");
    if (direct) {
      current.emitBlock(WasmOpcode.TYPE_I64);
      current.emitBlock(WasmOpcode.TYPE_VOID);
      emitElement(container.slot(), index.slot(), kind(node));
      current.emitBr(1);
      current.emit(END);
    }
    current.emitLocalGet(container.slot());
    current.emitLocalGet(index.slot());
    current.emitCall(state.host("safe_at"));
    if (direct) current.emit(END);
    discard(index);
    discard(container);
    return nominal(typed(node));
  }

  /** Leave an element of a list on the stack, or leave the block if the runtime must find it. */
  private void emitElement(final int container, final int index, final String kind) {
    current.emitLocalGet(container);
    current.emitI64Const(WasmRuntime.TAG_MASK);
    current.emit(I64_AND);
    current.emitI64Const(WasmRuntime.TAG_LIST);
    current.emit(I64_NE);
    current.emitBrIf(0);
    // An index with another tag, or a negative one, is too large as an unsigned number.
    final var position = current.addLocal(WasmOpcode.TYPE_I64);
    current.emitLocalGet(index);
    current.emitI64Const(WasmRuntime.TAG_BITS);
    current.emit(I64_ROTR);
    current.emitLocalTee(position);
    current.emitLocalGet(container);
    WasmEmit.pointer(current);
    final var list = current.addLocal(WasmOpcode.TYPE_I32);
    current.emitLocalTee(list);
    current.emitLoad(I32_LOAD, 2, 0);
    current.emit(I64_EXTEND_I32_U);
    current.emit(I64_GE_U);
    current.emitBrIf(0);
    current.emitLocalGet(list);
    current.emitLocalGet(position);
    current.emit(I32_WRAP_I64);
    current.emitI32Const(3);
    current.emit(I32_SHL);
    current.emit(I32_ADD);
    current.emitLoad(WasmOpcode.I64_LOAD, 3, WasmRuntime.FIELDS);
    WasmEmit.keep(current, state, kind);
  }

  @Override
  public SymbolKey visitIndexAssignment(final IndexAssignmentNode node) {
    // Indices run left to right, then the value. The container is read last.
    final var indices = new ArrayList<Integer>();
    for (final var index : node.indices()) {
      emitOwning(index);
      indices.add(current.addLocal(WasmOpcode.TYPE_I64));
      current.emitLocalSet(indices.getLast());
    }
    emitOwning(node.value());
    final var value = current.addLocal(WasmOpcode.TYPE_I64);
    current.emitLocalSet(value);

    if (!(node.container() instanceof VariableReferenceNode root)) {
      throw new CompilerException("WASM backend: cannot write to this expression");
    }
    if (root.parts().size() == 1) {
      final var slot = state.resolveLocal(root.parts().getFirst());
      current.emitLocalGet(slot);
      current.emitCall(state.host("safe_own"));
      current.emitLocalTee(slot);
    } else {
      objects.own(current, objects.place(current, root.parts()));
    }
    for (final var index : indices.subList(0, indices.size() - 1)) {
      current.emitLocalGet(index);
      current.emitCall(state.host("safe_own_at"));
    }
    current.emitLocalGet(indices.getLast());
    current.emitLocalGet(value);
    current.emitCall(state.host("safe_store"));
    return null;
  }

  @Override
  public SymbolKey visitStringInterpolation(final StringInterpolationNode node) {
    current.emitI64Const(text(""));
    for (final var part : node.parts()) {
      final var value = operand(part);
      current.emitLocalGet(value.slot());
      current.emitCall(state.host("safe_append_text"));
      discard(value);
    }
    return null;
  }

  @Override
  public SymbolKey visitFieldAccess(final FieldAccessNode node) {
    return objects.access(current, node, borrows(node));
  }

  @Override
  public SymbolKey visitRange(final RangeNode node) {
    // The list of the numbers from the start to the end, which is included.
    final var start = operand(node.start(), node.end(), node.step());
    final var end = operand(node.end(), node.step());
    final var step = node.hasStep() ? operand(node.step()) : null;
    current.emitLocalGet(start.slot());
    current.emitLocalGet(end.slot());
    if (step == null) current.emitI64Const(WasmRuntime.VOID);
    else current.emitLocalGet(step.slot());
    current.emitCall(state.host("safe_range"));
    discard(start);
    discard(end);
    if (step != null) discard(step);
    return null;
  }

  @Override
  public SymbolKey visitDoExpression(final DoExpressionNode node) {
    return emitOwning(node);
  }

  /** Emit a do block. Its result is owned, because its variables are released at the end. */
  private SymbolKey emitDo(final DoExpressionNode node) {
    final var mark = held.size();
    state.pushScope();
    for (final var statement : node.statements()) {
      emit(statement);
    }
    final var resultType = emitOwning(node.expression());
    releaseTo(mark);
    state.popScope();
    return resultType;
  }

  @Override
  public SymbolKey visitTupleLiteral(final TupleLiteralNode node) {
    // Tuples are laid out like lists internally on the WASM backend, with a mark for printing.
    emitList(node.elements());
    current.emitCall(state.host("safe_tuple"));
    return null;
  }

  @Override
  public SymbolKey visitSetLiteral(final SetLiteralNode node) {
    current.emitI32Const(1);
    current.emitCall(state.host("safe_map"));
    for (final var element : node.elements()) {
      emitOwning(element);
      current.emitI64Const(WasmRuntime.VOID);
      current.emitCall(state.host("safe_put"));
    }
    return null;
  }

  @Override
  public SymbolKey visitLambda(final LambdaNode node) {
    // The planner allocates a function slot, records captures, and schedules
    // the body compilation via the deferred queue. The returned plan tells us
    // the table slot to embed as the closure's code pointer.
    final var plan = planner.plan(module, node);

    // [i32 position in the table][i32 number of captures][i64 captures...]
    final var captureCount = plan.captures().size();
    final var pointer =
        WasmEmit.block(current, state, 8 + captureCount * 8, WasmRuntime.KIND_CLOSURE);
    WasmEmit.store(current, pointer, 0, plan.table());
    WasmEmit.store(current, pointer, 4, captureCount);

    // Copy each captured value from the current scope into the closure env.
    // Captures are aliased references into the outer scope, so retain each
    // so the closure owns its own count. Scalar captures are no-op via tag
    // dispatch.
    for (var i = 0; i < captureCount; i++) {
      current.emitLocalGet(pointer);
      final var capture = plan.captures().get(i);
      final var local = state.resolveLocal(capture);
      if (local < 0) {
        throw new CompilerException("WASM backend: cannot capture '" + capture + "'");
      }
      current.emitLocalGet(local);
      WasmEmit.keep(current, state, state.resolvePrimitive(capture));
      current.emitStore(WasmOpcode.I64_STORE, 3, 8 + i * 8);
    }

    // Tag the pointer as a closure.
    current.emitLocalGet(pointer);
    WasmEmit.value(current, WasmRuntime.TAG_CLOSURE);
    return null;
  }

  @Override
  public SymbolKey visitDestructure(final DestructureNode node) {
    // const (a, b, c) = expr;  — evaluate once, then unpack into locals.
    final var source = operand(node.initializer());
    current.emitLocalGet(source.slot());
    current.emitI32Const(node.names().size());
    current.emitCall(state.host("safe_unpack"));

    final var tuple = new WasmTyped(state.moduleKey(), node.type());
    final var declared = node.type() != null && node.type().isTuple();
    final var outer = typed(node.initializer());
    for (var i = 0; i < node.names().size(); i++) {
      final var type = declared ? tuple.parameter(i) : outer != null ? outer.parameter(i) : null;
      final var name = node.names().get(i);
      current.emitLocalGet(source.slot());
      current.emitI64Const(integer(i));
      current.emitCall(state.host("safe_at"));
      final var slot = state.allocLocal(current, name, nominal(type));
      current.emitLocalSet(slot);
      state.declare(name, type);
      hold(name, slot);
    }
    discard(source);
    return null;
  }

  // ========== Context adapters ==========

  private void compileLambdaBody(
      final LambdaNode node, final int index, final Map<String, WasmTyped> captured) {
    final var saved = current;
    lambdas.compile(
        new LambdaCompilerContext(),
        node,
        index,
        () -> {
          held = new ArrayList<>();
          if (!node.isReference()) descend("lambda");
          captured.forEach(state::declare);
          for (final var parameter : node.parameters()) {
            final var type = parameter.type();
            state.declare(
                parameter.name(), type != null ? new WasmTyped(state.moduleKey(), type) : null);
          }
          // Parameters and captures are borrowed. One that the body writes to needs its own
          // reference, so that the caller and the next call still see the old value.
          for (final var name : Writes.of(node.body())) {
            final var slot = state.resolveLocal(name);
            if (slot < 0) continue;
            current.emitLocalGet(slot);
            WasmEmit.keep(current, state, state.resolvePrimitive(name));
            current.emitLocalSet(slot);
            hold(name, slot);
          }
          for (final var parameter : node.parameters()) {
            final var type = parameter.type();
            if (parameter.isPassed() || type != null && !acceptsFloat(type)) continue;
            emitNaNReject(state.resolveLocal(parameter.name()), "lambda");
          }
          emitOwning(node.body());
          releaseTo(0);
          if (!node.isReference()) ascend();
        });
    current = saved;
  }

  /** Adapter passed to {@link WasmCaseCompiler} so it can recurse into the visitor. */
  private final class CaseAdapter implements WasmCaseContext {
    private final Deque<Integer> marks = new ArrayDeque<>();

    @Override
    public void unmatched(final CaseExpressionNode node) {
      if (registry.isPartial(node)) {
        current.emitI32Const(intern(CaseExpressionNode.UNMATCHED));
        current.emitCall(state.host("safe_stop"));
      }
      current.emitI64Const(WasmRuntime.VOID);
    }

    @Override
    public void test(final ASTNode node) {
      WasmCompiler.this.test(node);
    }

    @Override
    public long literal(final LiteralNode node) {
      return WasmCompiler.this.literal(node);
    }

    @Override
    public TypeRegistry.Variant variant(final EnumPatternNode pattern) {
      final var owner = registry.owner(pattern);
      return owner != null ? types.variant(owner, pattern.variant()) : null;
    }

    @Override
    public void push() {
      marks.push(held.size());
      state.pushScope();
    }

    @Override
    public void pop() {
      releaseTo(marks.pop());
      state.popScope();
    }

    @Override
    public void bind(
        final String name, final SymbolKey type, final WasmTyped declared, final boolean written) {
      final var slot = state.allocLocal(current, name, type);
      state.declare(name, declared);
      if (written) WasmEmit.keep(current, state, state.resolvePrimitive(name));
      current.emitLocalSet(slot);
      if (written) hold(name, slot);
    }
  }

  /** Adapter passed to {@link WasmObjectCompiler}. */
  private final class ObjectAdapter implements WasmObjectContext {
    @Override
    public SymbolKey compile(final ASTNode node) {
      return emit(node);
    }

    @Override
    public SymbolKey own(final ASTNode node) {
      return emitOwning(node);
    }

    @Override
    public List<TypeNode> read(final FieldAccessNode node) {
      return registry.read(node);
    }

    @Override
    public int local(final String name) {
      return state.resolveLocal(name);
    }

    @Override
    public SymbolKey value(final String name) {
      return state.resolveValueType(name);
    }
  }

  /** Adapter passed to {@link WasmLambdaPlanner}. */
  private final class LambdaHooks implements WasmLambdaHooks {
    @Override
    public int local(final String name) {
      return state.resolveLocal(name);
    }

    @Override
    public boolean global(final String name) {
      // No module-level globals in the WASM backend.
      return false;
    }

    @Override
    public boolean closure(final FunctionCallNode call) {
      return registry.isClosure(call);
    }

    @Override
    public SymbolKey value(final String name) {
      return state.resolveValueType(name);
    }

    @Override
    public void schedule(final String name, final LambdaNode node, final int index) {
      // Lambda body compilation is deferred until the surrounding function
      // finishes emitting; the deferred queue lives on the compilation state.
      final var captured = new HashMap<String, WasmTyped>();
      for (final var capture : state.lambdaCaptures.get(index)) {
        captured.put(capture, state.declared(capture));
      }
      state.deferred.add(() -> compileLambdaBody(node, index, captured));
    }
  }

  /** Adapter passed to {@link WasmLambdaCompiler}. */
  private final class LambdaCompilerContext implements WasmLambdaCompilerContext {
    @Override
    public WasmModule module() {
      return module;
    }

    @Override
    public void setCurrent(final WasmFunction function) {
      current = function;
    }

    @Override
    public WasmFunction current() {
      return current;
    }

    @Override
    public void setStateInFunction(final boolean value) {
      state.inFunction = value;
    }

    @Override
    public void pushScope() {
      state.pushScope();
    }

    @Override
    public void popScope() {
      state.popScope();
    }

    @Override
    public Map<String, Integer> scope() {
      return state.scope();
    }

    @Override
    public Map<String, SymbolKey> typeScope() {
      return state.typeScope();
    }

    @Override
    public SymbolKey resolveNominalType(final TypeNode type) {
      return resolver.nominalType(type);
    }

    @Override
    public List<String> captures(final int index) {
      return state.lambdaCaptures.get(index);
    }

    @Override
    public List<SymbolKey> captureTypes(final int index) {
      return state.lambdaCaptureTypes.get(index);
    }

    @Override
    public int resolveLocal(final String name) {
      return state.resolveLocal(name);
    }

    @Override
    public Integer global(final String name) {
      // The WASM backend has no module-level globals; everything is either a
      // local, an imported function, or a constant accessor function.
      return null;
    }

    @Override
    public void addCode(final int functionIndex, final byte[] code) {
      module.addCode(functionIndex, code);
    }

    @Override
    public void setInFunction(final boolean value) {
      state.inFunction = value;
    }
  }

  /** Adapter passed to {@link WasmBinaryEmitter}. */
  private final class BinaryAdapter implements WasmBinaryContext {
    @Override
    public WasmFunction current() {
      return current;
    }

    @Override
    public WasmOperand operand(final ASTNode node, final ASTNode... later) {
      return WasmCompiler.this.operand(node, later);
    }

    @Override
    public void discard(final WasmOperand operand) {
      WasmCompiler.this.discard(operand);
    }

    @Override
    public void own(final ASTNode node) {
      emitOwning(node);
    }

    @Override
    public void test(final ASTNode node) {
      WasmCompiler.this.test(node);
    }

    @Override
    public String kind(final ASTNode node) {
      return WasmCompiler.this.kind(node);
    }
  }
}
