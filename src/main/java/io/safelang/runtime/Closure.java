package io.safelang.runtime;

import io.safelang.ast.FunctionDeclarationNode;
import io.safelang.ast.LambdaNode;

/**
 * Represents a captured function or lambda closure at runtime.
 *
 * @param home the globals of the program or module that created the closure (interpreter)
 * @param depth 0 if a program created the closure, more for a module (interpreter)
 */
public record Closure(
    String name,
    FunctionDeclarationNode declaration,
    LambdaNode lambda,
    Environment environment,
    Environment home,
    int depth,
    SAFEValue[] captures) {
  /** Create a named function reference closure (interpreter) */
  public static Closure named(
      final String name,
      final FunctionDeclarationNode declaration,
      final Environment environment,
      final Environment home,
      final int depth) {
    return new Closure(name, declaration, null, environment, home, depth, null);
  }

  /** Create a lambda closure (interpreter) */
  public static Closure lambda(
      final LambdaNode lambda,
      final Environment environment,
      final Environment home,
      final int depth) {
    return new Closure(null, null, lambda, environment, home, depth, null);
  }

  /** Create a bytecode closure with captured values */
  public static Closure bytecode(final String name, final SAFEValue[] captures) {
    return new Closure(name, null, null, null, null, 0, captures);
  }

  public boolean isNamed() {
    return name != null;
  }
}
