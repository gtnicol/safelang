package io.safelang.interpreter.builtins;

import io.safelang.interpreter.InterpreterException;
import io.safelang.runtime.BuiltinExecutors;
import io.safelang.runtime.SAFEValue;
import java.util.Random;
import java.util.function.DoubleUnaryOperator;

public final class MathBuiltins {

  private MathBuiltins() {}

  public static void register(final BuiltinExecutors executors, final Random[] random) {
    // StrictMath gives the same digits on every machine and in the runtimes for C and Wasm.
    operator(executors, "sqrt", StrictMath::sqrt);
    operator(executors, "log", StrictMath::log);
    operator(executors, "sin", StrictMath::sin);
    operator(executors, "cos", StrictMath::cos);
    operator(executors, "tan", StrictMath::tan);
    operator(executors, "asin", StrictMath::asin);
    operator(executors, "acos", StrictMath::acos);
    operator(executors, "atan", StrictMath::atan);
    operator(executors, "exp", StrictMath::exp);
    operator(executors, "log10", StrictMath::log10);

    executors.register(
        "pow",
        args ->
            SAFEValue.ofFloat(StrictMath.pow(args.getFirst().asFloat(), args.get(1).asFloat())));

    executors.register(
        "abs",
        args -> {
          if (args.getFirst() instanceof SAFEValue.IntValue(long v)) {
            if (v == Long.MIN_VALUE) {
              throw new InterpreterException(
                  "Integer overflow: abs(" + v + ") is not representable");
            }
            return SAFEValue.ofInt(Math.abs(v));
          }
          return SAFEValue.ofFloat(Math.abs(args.getFirst().asFloat()));
        });

    executors.register(
        "min",
        args -> {
          final var left = args.getFirst();
          final var right = args.get(1);
          if (left.isInt() && right.isInt()) {
            return SAFEValue.ofInt(Math.min(left.asInt(), right.asInt()));
          }
          return SAFEValue.ofFloat(Math.min(left.asFloat(), right.asFloat()));
        });

    executors.register(
        "max",
        args -> {
          final var left = args.getFirst();
          final var right = args.get(1);
          if (left.isInt() && right.isInt()) {
            return SAFEValue.ofInt(Math.max(left.asInt(), right.asInt()));
          }
          return SAFEValue.ofFloat(Math.max(left.asFloat(), right.asFloat()));
        });

    executors.register(
        "floor", args -> SAFEValue.ofInt((long) Math.floor(args.getFirst().asFloat())));

    executors.register(
        "ceil", args -> SAFEValue.ofInt((long) Math.ceil(args.getFirst().asFloat())));

    executors.register("round", args -> SAFEValue.ofInt(Math.round(args.getFirst().asFloat())));

    executors.register(
        "atan2",
        args ->
            SAFEValue.ofFloat(StrictMath.atan2(args.getFirst().asFloat(), args.get(1).asFloat())));

    // B2 — Random
    executors.register("rand", args -> SAFEValue.ofFloat(random[0].nextDouble()));

    executors.register(
        "randint",
        args -> {
          final var low = args.getFirst().asInt();
          final var high = args.get(1).asInt();
          if (high <= low) return SAFEValue.ofInt(low);
          // nextLong(origin, bound) is uniform and overflow-safe across the full long range,
          // unlike low + (long)(nextDouble() * (high - low)) which overflows and loses precision.
          return SAFEValue.ofInt(random[0].nextLong(low, high));
        });

    executors.register(
        "seed",
        args -> {
          random[0] = new Random(args.getFirst().asInt());
          return SAFEValue.ofVoid();
        });
  }

  private static void operator(
      final BuiltinExecutors executors, final String name, final DoubleUnaryOperator op) {
    executors.register(
        name, args -> SAFEValue.ofFloat(op.applyAsDouble(args.getFirst().asFloat())));
  }
}
