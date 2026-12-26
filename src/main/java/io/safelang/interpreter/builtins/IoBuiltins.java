package io.safelang.interpreter.builtins;

import io.safelang.interpreter.InterpreterException;
import io.safelang.runtime.BuiltinExecutors;
import io.safelang.runtime.SAFEValue;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.function.Supplier;

public final class IoBuiltins {

  private IoBuiltins() {}

  public static void register(
      final BuiltinExecutors executors, final Supplier<Writer> output, final BufferedReader input) {
    executors.register(
        "print",
        args -> {
          print(output.get(), args.getFirst().asString());
          return SAFEValue.ofVoid();
        });

    executors.register(
        "println",
        args -> {
          print(output.get(), args.getFirst().asString() + System.lineSeparator());
          return SAFEValue.ofVoid();
        });

    executors.register(
        "input",
        args -> {
          print(output.get(), args.getFirst().asString());
          try {
            return SAFEValue.ofString(input.readLine()); // null at the end gives ""
          } catch (final IOException exception) {
            throw new InterpreterException(
                "Failed to read input: " + exception.getMessage(), exception);
          }
        });
  }

  private static void print(final Writer writer, final String text) {
    if (writer == null) {
      // In UTF-8 on every machine, as on the other targets.
      System.out.writeBytes(text.getBytes(StandardCharsets.UTF_8));
      System.out.flush();
      return;
    }
    try {
      writer.write(text);
      writer.flush();
    } catch (final IOException exception) {
      throw new InterpreterException(
          "Failed to write output: " + exception.getMessage(), exception);
    }
  }
}
