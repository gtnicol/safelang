package io.safelang.compiler.wasm;

import java.util.*;

final class WasmCompilationState {

  final String name;
  final boolean main;
  final Map<String, Integer> strings = new LinkedHashMap<>();

  /** Numbers in the data section, by their kind and bits. */
  final Map<List<Long>, Integer> numbers = new HashMap<>();

  final Deque<Map<String, Integer>> scopes = new ArrayDeque<>();
  final Deque<Map<String, SymbolKey>> typeScopes = new ArrayDeque<>();
  final List<Runnable> deferred = new ArrayList<>();

  /**
   * Cross-module function imports keyed by qualified name {@code "module$name"}. This is
   * intentionally separate from {@link ModuleSymbols#imports()}: the symbol table tracks imports by
   * bare name, but we need a fully-qualified key here so that two imported modules exporting a
   * same-name function (e.g. {@code io:println} vs {@code pretty:println}) don't collide.
   */
  final Map<String, Integer> moduleImports = new LinkedHashMap<>();

  final Map<String, Integer> moduleImportArities = new LinkedHashMap<>();

  /** The functions of the runtime. */
  final Map<String, Integer> hosts = new LinkedHashMap<>();

  final List<Integer> tableEntries = new ArrayList<>();
  final Map<Integer, Integer> funcToTableIdx = new LinkedHashMap<>();
  final Map<Integer, List<String>> lambdaCaptures = new LinkedHashMap<>();
  final Map<Integer, List<SymbolKey>> lambdaCaptureTypes = new LinkedHashMap<>();

  /** Declared types of the variables in each scope, parallel to {@link #scopes}. */
  final Deque<Map<String, WasmTyped>> declaredScopes = new ArrayDeque<>();

  int dataOffset;
  boolean inFunction;
  int lambdaCounter;
  int tableOffset;
  // === Per-function contract emission state (set in emitFunctionBody) ===
  // These are scratch fields that {@link WasmCompiler#visitReturn} consults
  // when the function being emitted has an active contract. They are reset
  // before each function body is emitted; outside emitFunctionBody they are
  // meaningless.
  boolean ensuresActive;
  boolean decreasesActive;
  int resultLocal = -1;
  int savedDecreasesLocal = -1;
  int decreasesGlobal = -1;

  /** The local with the number of calls around the current one. */
  int depthLocal = -1;

  /** The global with the address where the heap starts. */
  int heap = -1;

  io.safelang.ast.ASTNode currentEnsures;
  String currentFunctionName;

  WasmCompilationState(
      final String name, final boolean main, final int dataOffset, final int tableOffset) {
    this.name = name;
    this.main = main;
    this.dataOffset = dataOffset;
    this.tableOffset = tableOffset;
  }

  /** The index of a function of the runtime. */
  int host(final String name) {
    return hosts.get(name);
  }

  /** The name of a function of this module in messages. */
  String label(final String function) {
    return main ? function : name + ":" + function;
  }

  String moduleKey() {
    return main ? TypeRegistry.MAIN : name;
  }

  int dataEnd() {
    return (dataOffset + 7) & ~7;
  }

  int tableEnd() {
    return tableOffset + tableEntries.size();
  }

  void pushScope() {
    scopes.push(new LinkedHashMap<>());
    typeScopes.push(new LinkedHashMap<>());
    declaredScopes.push(new LinkedHashMap<>());
  }

  void popScope() {
    scopes.pop();
    typeScopes.pop();
    declaredScopes.pop();
  }

  /** A scope that was left for a while. */
  record Scope(
      Map<String, Integer> slots, Map<String, SymbolKey> types, Map<String, WasmTyped> declared) {}

  Scope leaveScope() {
    return new Scope(scopes.pop(), typeScopes.pop(), declaredScopes.pop());
  }

  void enterScope(final Scope scope) {
    scopes.push(scope.slots());
    typeScopes.push(scope.types());
    declaredScopes.push(scope.declared());
  }

  void declare(final String name, final WasmTyped type) {
    declaredScopes.peek().put(name, type);
  }

  /** The declared type of the innermost variable called {@code name}, or null when unknown. */
  WasmTyped declared(final String name) {
    for (final var scope : declaredScopes) {
      if (scope.containsKey(name)) return scope.get(name);
    }
    return null;
  }

  String resolvePrimitive(final String name) {
    final var declared = declared(name);
    return declared != null ? declared.type().fullName() : null;
  }

  Map<String, Integer> scope() {
    return scopes.peek();
  }

  Map<String, SymbolKey> typeScope() {
    return typeScopes.peek();
  }

  int resolveLocal(final String name) {
    for (final var scope : scopes) {
      final var index = scope.get(name);
      if (index != null) {
        return index;
      }
    }
    return -1;
  }

  SymbolKey resolveValueType(final String name) {
    for (final var scope : typeScopes) {
      final var type = scope.get(name);
      if (type != null) {
        return type;
      }
    }
    return null;
  }

  int allocLocal(final WasmFunction function, final String name) {
    return allocLocal(function, name, null);
  }

  int allocLocal(final WasmFunction function, final String name, final SymbolKey type) {
    final var index = function.addLocal(WasmOpcode.TYPE_I64);
    scope().put(name, index);
    if (type != null) {
      typeScope().put(name, type);
    }
    return index;
  }
}
