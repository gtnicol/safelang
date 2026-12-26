package io.safelang.compiler.wasm;

import static io.safelang.compiler.wasm.WasmOpcode.*;

/** Instruction sequences that several emitters need. */
final class WasmEmit {

  private WasmEmit() {}

  /** Turn the value on the stack into the address in it. */
  static void pointer(final WasmFunction function) {
    function.emitI64Const(WasmRuntime.TAG_BITS);
    function.emit(I64_SHR_U);
    function.emit(I32_WRAP_I64);
  }

  /** Turn the address on the stack into a value. */
  static void value(final WasmFunction function, final int tag) {
    function.emit(I64_EXTEND_I32_U);
    function.emitI64Const(WasmRuntime.TAG_BITS);
    function.emit(I64_SHL);
    function.emitI64Const(tag);
    function.emit(I64_OR);
  }

  /** Turn the 0 or 1 on the stack into a boolean. */
  static void bool(final WasmFunction function) {
    value(function, WasmRuntime.TAG_BOOL);
  }

  /** Leave 1 if the value on the stack may refer to counted memory. */
  private static void counted(final WasmFunction function, final int slot) {
    function.emitI64Const(WasmRuntime.COUNTED);
    function.emitLocalGet(slot);
    function.emit(I64_SHR_U);
    function.emit(I32_WRAP_I64);
    function.emitI32Const(1);
    function.emit(I32_AND);
  }

  /** Release the reference in a local. Most numbers have none, so that is checked first. */
  static void release(
      final WasmFunction function,
      final WasmCompilationState state,
      final int slot,
      final String kind) {
    if (WasmOperand.isPlain(kind)) return;
    final var number = WasmOperand.isNumber(kind);
    if (number) {
      counted(function, slot);
      function.emitIf(TYPE_VOID);
    }
    function.emitLocalGet(slot);
    function.emitCall(state.host("safe_drop"));
    if (number) function.emit(END);
  }

  /** Give the value on the stack one more reference. */
  static void keep(
      final WasmFunction function, final WasmCompilationState state, final String kind) {
    if (WasmOperand.isPlain(kind)) return;
    if (!WasmOperand.isNumber(kind)) {
      function.emitCall(state.host("safe_keep"));
      return;
    }
    final var slot = function.addLocal(TYPE_I64);
    function.emitLocalSet(slot);
    counted(function, slot);
    function.emitIf(TYPE_VOID);
    function.emitLocalGet(slot);
    function.emitCall(state.host("safe_keep"));
    function.emit(DROP);
    function.emit(END);
    function.emitLocalGet(slot);
  }

  /** Allocate a block for {@code size} bytes and return the local with its address. */
  static int block(
      final WasmFunction function,
      final WasmCompilationState state,
      final int size,
      final int kind) {
    function.emitI32Const(size);
    function.emitI32Const(kind);
    function.emitCall(state.host("safe_block"));
    final var pointer = function.addLocal(TYPE_I32);
    function.emitLocalSet(pointer);
    return pointer;
  }

  /** Write a number into a block. */
  static void store(
      final WasmFunction function, final int pointer, final int offset, final int value) {
    function.emitLocalGet(pointer);
    function.emitI32Const(value);
    function.emitStore(I32_STORE, 2, offset);
  }

  /** Create an enum value from owned fields in locals. */
  static void variant(
      final WasmFunction function,
      final WasmCompilationState state,
      final TypeRegistry.Variant variant,
      final int[] fields) {
    final var pointer =
        block(
            function, state, WasmRuntime.VARIANT_FIELDS + fields.length * 8, WasmRuntime.KIND_ENUM);
    store(function, pointer, 0, variant.type());
    store(function, pointer, 4, variant.index());
    store(function, pointer, 8, fields.length);
    for (var i = 0; i < fields.length; i++) {
      function.emitLocalGet(pointer);
      function.emitLocalGet(fields[i]);
      function.emitStore(I64_STORE, 2, WasmRuntime.VARIANT_FIELDS + i * 8);
    }
    function.emitLocalGet(pointer);
    value(function, WasmRuntime.TAG_ENUM);
  }
}
