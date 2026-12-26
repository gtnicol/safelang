package io.safelang.compiler.wasm;

import static io.safelang.compiler.wasm.WasmOpcode.I64_LOAD;
import static io.safelang.compiler.wasm.WasmOpcode.I64_STORE;

import io.safelang.ast.FieldAccessNode;
import io.safelang.ast.ObjectCreationNode;
import io.safelang.compiler.CompilerException;
import java.util.List;

final class WasmObjectCompiler {

  private final WasmCompilationState state;
  private final TypeRegistry types;
  private final WasmTypeResolver resolver;
  private final WasmObjectContext context;

  WasmObjectCompiler(
      final WasmCompilationState state,
      final TypeRegistry types,
      final WasmTypeResolver resolver,
      final WasmObjectContext context) {
    this.state = state;
    this.types = types;
    this.resolver = resolver;
    this.context = context;
  }

  SymbolKey creation(
      final WasmFunction function, final String module, final ObjectCreationNode node) {
    final var type = types.nominal(module, node.type());
    final var decl = type != null ? types.struct(type) : null;
    if (decl == null) {
      throw new CompilerException("Unknown struct type: " + node.type());
    }
    final var count = node.fields().size();
    final var pointer = WasmEmit.block(function, state, 8 + count * 8, WasmRuntime.KIND_OBJECT);
    WasmEmit.store(function, pointer, 0, types.object(type));
    WasmEmit.store(function, pointer, 4, count);

    final var fields = types.fields(type);
    for (var index = 0; index < node.fields().size(); index++) {
      function.emitLocalGet(pointer);
      final var field = node.fields().get(index);
      context.own(field.value());
      var offset = index;
      if (fields != null) {
        final var declared = fields.indexOf(field.field());
        if (declared >= 0) {
          offset = declared;
        }
      }
      function.emitStore(I64_STORE, 3, 8 + offset * 8);
    }

    function.emitLocalGet(pointer);
    WasmEmit.value(function, WasmRuntime.TAG_OBJECT);
    return type;
  }

  /**
   * Read a field. A borrowed receiver keeps its struct alive, so the field is borrowed too. Any
   * other receiver is released here, after the field has a reference of its own.
   */
  SymbolKey access(
      final WasmFunction function, final FieldAccessNode node, final boolean borrowed) {
    final var type = context.compile(node.receiver());
    final var receiver = function.addLocal(WasmOpcode.TYPE_I64);
    function.emitLocalTee(receiver);
    WasmEmit.pointer(function);
    final var offset = resolver.fieldOffset(type, node.field());
    if (offset < 0) {
      throw new CompilerException("Cannot resolve field '" + node.field() + "' on receiver");
    }
    function.emitLoad(I64_LOAD, 3, 8 + offset * 8);
    if (!borrowed) {
      function.emitCall(state.host("safe_keep"));
      function.emitLocalGet(receiver);
      function.emitCall(state.host("safe_drop"));
    }
    final var known = context.read(node);
    return known != null
        ? resolver.unambiguous(known.getFirst())
        : resolver.fieldType(type, node.field());
  }

  /**
   * Make the struct that holds the last of {@code parts} safe to write in place, and every struct
   * on the way to it.
   */
  WasmPlace place(final WasmFunction function, final List<String> parts) {
    final var root = context.local(parts.getFirst());
    if (root < 0) {
      throw new CompilerException("Cannot assign to unknown variable '" + parts.getFirst() + "'");
    }
    function.emitLocalGet(root);
    function.emitCall(state.host("safe_own"));
    function.emitLocalSet(root);

    final var pointer = function.addLocal(WasmOpcode.TYPE_I32);
    function.emitLocalGet(root);
    WasmEmit.pointer(function);
    function.emitLocalSet(pointer);
    var place = field(pointer, context.value(parts.getFirst()), parts.get(1));
    for (final var part : parts.subList(2, parts.size())) {
      own(function, place);
      final var type = place.type();
      WasmEmit.pointer(function);
      function.emitLocalSet(pointer);
      place = field(pointer, type, part);
    }
    return place;
  }

  private WasmPlace field(final int pointer, final SymbolKey struct, final String name) {
    final var offset = resolver.fieldOffset(struct, name);
    if (offset < 0) throw new CompilerException("Cannot resolve field '" + name + "'");
    return new WasmPlace(pointer, 8 + offset * 8, resolver.fieldType(struct, name));
  }

  /** Make the value at {@code place} safe to write in place, and leave it on the stack. */
  void own(final WasmFunction function, final WasmPlace place) {
    final var value = function.addLocal(WasmOpcode.TYPE_I64);
    function.emitLocalGet(place.pointer());
    function.emitLocalGet(place.pointer());
    function.emitLoad(I64_LOAD, 3, place.offset());
    function.emitCall(state.host("safe_own"));
    function.emitLocalTee(value);
    function.emitStore(I64_STORE, 3, place.offset());
    function.emitLocalGet(value);
  }

  /** Store the value in the local {@code value}, dropping the reference it replaces. */
  void store(final WasmFunction function, final WasmPlace place, final int value) {
    function.emitLocalGet(place.pointer());
    function.emitLoad(I64_LOAD, 3, place.offset());
    function.emitLocalGet(place.pointer());
    function.emitLocalGet(value);
    function.emitStore(I64_STORE, 3, place.offset());
    function.emitCall(state.host("safe_drop"));
  }
}
