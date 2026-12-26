package io.safelang.compiler.wasm;

import static io.safelang.compiler.wasm.WasmOpcode.*;

import io.safelang.ast.BinaryExpressionNode;
import java.util.Set;

/**
 * Emits binary expressions. If both operands should be numbers that fit into their values, the code
 * calculates with them directly. It checks that while it runs, and calls {@code safe_operate} for
 * everything else, which follows the rules of {@code SAFEValue}.
 */
final class WasmBinaryEmitter {

  private static final Set<String> TESTS =
      Set.of("==", "!=", "<", ">", "<=", ">=", "&&", "||", "in");

  private final WasmCompilationState state;
  private final WasmBinaryContext context;

  WasmBinaryEmitter(final WasmCompilationState state, final WasmBinaryContext context) {
    this.state = state;
    this.context = context;
  }

  /** True if the result is a boolean. */
  static boolean isTest(final String operator) {
    return TESTS.contains(operator);
  }

  /** Leave the value of {@code node} on the stack. */
  void emit(final BinaryExpressionNode node) {
    final var function = context.current();
    final var operator = node.operator();
    if (isTest(operator)) {
      test(node);
      WasmEmit.bool(function);
      return;
    }
    if ("+".equals(operator) && "string".equals(context.kind(node.left()))) {
      context.own(node.left());
      final var right = context.operand(node.right());
      function.emitLocalGet(right.slot());
      function.emitCall(state.host("safe_append_text"));
      context.discard(right);
      return;
    }
    final var left = context.operand(node.left(), node.right());
    final var right = context.operand(node.right());
    final var ints = left.is("int") && right.is("int") && "+-*/%&|^".contains(operator);
    if (!ints && !(isFloat(left, right) && "+-*/".contains(operator))) {
      operate(operator, left, right);
      return;
    }
    function.emitBlock(TYPE_I64);
    function.emitBlock(TYPE_VOID);
    if (ints) calculate(operator, left.slot(), right.slot());
    else calculate(operator, left, right);
    function.emitBr(1);
    function.emit(END);
    operate(operator, left, right);
    function.emit(END);
  }

  /** Leave 1 on the stack if {@code node}, whose result is a boolean, is true, otherwise 0. */
  void test(final BinaryExpressionNode node) {
    final var function = context.current();
    final var operator = node.operator();
    if ("&&".equals(operator) || "||".equals(operator)) {
      final var and = "&&".equals(operator);
      context.test(node.left());
      function.emitIf(TYPE_I32);
      if (and) context.test(node.right());
      else function.emitI32Const(1);
      function.emit(ELSE);
      if (and) function.emitI32Const(0);
      else context.test(node.right());
      function.emit(END);
      return;
    }
    final var left = context.operand(node.left(), node.right());
    final var right = context.operand(node.right());
    final var equality = "==".equals(operator) || "!=".equals(operator);
    if (equality && left.is("boolean") && right.is("boolean")) {
      function.emitLocalGet(left.slot());
      function.emitLocalGet(right.slot());
      function.emit("==".equals(operator) ? I64_EQ : I64_NE);
      return;
    }
    final var ints = left.is("int") && right.is("int");
    if ("in".equals(operator) || !ints && !isFloat(left, right)) {
      operate(operator, left, right);
      truth(function);
      return;
    }
    function.emitBlock(TYPE_I32);
    function.emitBlock(TYPE_VOID);
    if (ints) {
      both(function, left.slot(), right.slot());
      function.emitLocalGet(left.slot());
      function.emitLocalGet(right.slot());
    } else {
      number(left);
      number(right);
    }
    function.emit(
        switch (operator) {
          case "==" -> ints ? I64_EQ : F64_EQ;
          case "!=" -> ints ? I64_NE : F64_NE;
          case "<" -> ints ? I64_LT_S : F64_LT;
          case ">" -> ints ? I64_GT_S : F64_GT;
          case "<=" -> ints ? I64_LE_S : F64_LE;
          default -> ints ? I64_GE_S : F64_GE;
        });
    function.emitBr(1);
    function.emit(END);
    operate(operator, left, right);
    truth(function);
    function.emit(END);
  }

  private static void truth(final WasmFunction function) {
    function.emitI64Const(WasmRuntime.TRUE);
    function.emit(I64_EQ);
  }

  private static boolean isFloat(final WasmOperand left, final WasmOperand right) {
    return left.is("float") && right.is("float");
  }

  /** Let the runtime apply an operator, and release the operands. */
  private void operate(final String operator, final WasmOperand left, final WasmOperand right) {
    final var function = context.current();
    function.emitI32Const(
        switch (operator) {
          case "==" -> '=';
          case "!=" -> '!';
          case "<=" -> 'l';
          case ">=" -> 'g';
          case "<<" -> 'L';
          case ">>" -> 'R';
          default -> operator.charAt(0);
        });
    function.emitLocalGet(left.slot());
    function.emitLocalGet(right.slot());
    function.emitCall(state.host("safe_operate"));
    context.discard(left);
    context.discard(right);
  }

  /** Leave the block if one of the locals is not an int that fits into its value. */
  private static void both(final WasmFunction function, final int left, final int right) {
    function.emitLocalGet(left);
    function.emitLocalGet(right);
    function.emit(I64_OR);
    function.emitI64Const(WasmRuntime.TAG_MASK);
    function.emit(I64_AND);
    function.emit(I64_EQZ);
    function.emit(I32_EQZ);
    function.emitBrIf(0);
  }

  /** Calculate with ints, or leave the block if an operand or the result does not fit. */
  private void calculate(final String operator, final int left, final int right) {
    final var function = context.current();
    both(function, left, right);
    switch (operator) {
      case "+", "-" -> {
        final var result = function.addLocal(TYPE_I64);
        function.emitLocalGet(left);
        function.emitLocalGet(right);
        function.emit("+".equals(operator) ? I64_ADD : I64_SUB);
        function.emitLocalSet(result);
        // Too large if a sum has another sign than both operands, or a difference another sign
        // than the left one although the operands had different signs.
        function.emitLocalGet(left);
        function.emitLocalGet(result);
        function.emit(I64_XOR);
        function.emitLocalGet("+".equals(operator) ? right : left);
        function.emitLocalGet("+".equals(operator) ? result : right);
        function.emit(I64_XOR);
        function.emit(I64_AND);
        function.emitI64Const(0);
        function.emit(I64_LT_S);
        function.emitBrIf(0);
        function.emitLocalGet(result);
      }
      case "*" -> {
        // The product of numbers with 32 bits fits into 64, but may not fit into a value.
        small(function, left);
        small(function, right);
        function.emit(I64_OR);
        function.emitI64Const(32);
        function.emit(I64_SHR_U);
        function.emit(I64_EQZ);
        function.emit(I32_EQZ);
        function.emitBrIf(0);
        final var product = function.addLocal(TYPE_I64);
        untagged(function, left);
        untagged(function, right);
        function.emit(I64_MUL);
        function.emitLocalTee(product);
        function.emitI64Const(1L << 59);
        function.emit(I64_ADD);
        function.emitI64Const(60);
        function.emit(I64_SHR_U);
        function.emit(I64_EQZ);
        function.emit(I32_EQZ);
        function.emitBrIf(0);
        function.emitLocalGet(product);
        function.emitI64Const(WasmRuntime.TAG_BITS);
        function.emit(I64_SHL);
      }
      case "/" -> {
        // Not for the divisors -1 and 0
        function.emitLocalGet(right);
        function.emitI64Const(16);
        function.emit(I64_ADD);
        function.emitI64Const(16);
        function.emit(I64_LE_U);
        function.emitBrIf(0);
        function.emitLocalGet(left);
        function.emitLocalGet(right);
        function.emit(I64_DIV_S);
        function.emitI64Const(WasmRuntime.TAG_BITS);
        function.emit(I64_SHL);
      }
      default -> {
        if ("%".equals(operator)) {
          function.emitLocalGet(right);
          function.emit(I64_EQZ);
          function.emitBrIf(0);
        }
        function.emitLocalGet(left);
        function.emitLocalGet(right);
        function.emit(
            switch (operator) {
              case "%" -> I64_REM_S;
              case "&" -> I64_AND;
              case "|" -> I64_OR;
              default -> I64_XOR;
            });
      }
    }
  }

  private static void untagged(final WasmFunction function, final int slot) {
    function.emitLocalGet(slot);
    function.emitI64Const(WasmRuntime.TAG_BITS);
    function.emit(I64_SHR_S);
  }

  /** Leave a number below 2^32 if the int has at most 32 bits, otherwise a higher one. */
  private static void small(final WasmFunction function, final int slot) {
    untagged(function, slot);
    function.emitI64Const(1L << 31);
    function.emit(I64_ADD);
  }

  /** Calculate with floats, or leave the block if an operand or the result does not fit. */
  private void calculate(final String operator, final WasmOperand left, final WasmOperand right) {
    final var function = context.current();
    number(left);
    number(right);
    function.emit(
        switch (operator) {
          case "+" -> F64_ADD;
          case "-" -> F64_SUB;
          case "*" -> F64_MUL;
          default -> F64_DIV;
        });
    final var result = function.addLocal(TYPE_I64);
    function.emit(I64_REINTERPRET_F64);
    function.emitI64Const(WasmRuntime.TAG_BITS);
    function.emit(I64_ROTL);
    function.emitLocalSet(result);
    fits(function, result);
    function.emitLocalGet(result);
  }

  /** Leave the f64 of an operand, or leave the block if it does not fit into its value. */
  private void number(final WasmOperand operand) {
    final var function = context.current();
    fits(function, operand.slot());
    function.emitLocalGet(operand.slot());
    function.emitI64Const(WasmRuntime.TAG_BITS);
    function.emit(I64_ROTR);
    function.emit(F64_REINTERPRET_I64);
  }

  /** Leave the block if the local is not a float that fits into its value. */
  private static void fits(final WasmFunction function, final int slot) {
    function.emitLocalGet(slot);
    function.emitI64Const(1);
    function.emit(I64_ADD);
    function.emitI64Const(6);
    function.emit(I64_AND);
    function.emitI64Const(4);
    function.emit(I64_NE);
    function.emitBrIf(0);
  }
}
