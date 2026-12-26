package io.safelang.compiler.c;

import io.safelang.ast.ASTNode;
import java.util.List;

/**
 * Context exposed to {@link CBuiltinResolver} so it can compile sub-expressions, query inferred
 * types, and call back into the visitor's helpers (format specifiers, value wrappers, type
 * predicates) without depending on {@link CCodeGenerator}'s concrete state.
 */
interface CBuiltinContext {

  /** Recursively compile an AST node back through the top-level visitor. */
  String emit(ASTNode node);

  /** The value of {@code node}, with a reference that the receiver takes over. */
  String own(ASTNode node);

  /** Statements that drop the references {@code value} holds. */
  String release(String value, String type);

  /** True for a value that nothing else holds. */
  boolean isTemporary(ASTNode node);

  /** The SAFE_KIND_* constant for the type, or "0". */
  String kind(String type);

  /** The text of the value of {@code node}, as a string that the receiver owns. */
  String render(ASTNode node);

  /** Best-effort SAFE type inference. */
  String infer(ASTNode node);

  /** Emit the builtin {@code append(list, value)}. */
  String append(List<ASTNode> arguments);

  /** Wrap a raw C value as a {@code SAFEValue} union of the given SAFE type. */
  String wrap(String code, String type);

  /** {@code map<K, V>} → value type {@code V}. */
  String valued(String type);

  /** {@code map<K, V>} → key type {@code K}. */
  String keyed(String type);

  /** True for types whose values are stored behind a pointer. */
  boolean isCompound(String type);

  boolean isIntegerKeyed(String key);

  boolean isFloatKeyed(String key);

  /** Printf format specifier for an expression (delegates to {@link CFormatResolver}). */
  String format(ASTNode node);

  /**
   * True when the expression is statically known to be boolean (drives stringification in print).
   */
  boolean isBooleanExpression(ASTNode node);

  /** C-escape a Java string literal for embedding in printf. */
  String escape(String text);

  /** The string {@code value} as a value of the program. */
  String text(String value);

  /**
   * True for compound types ({@code list}/{@code tuple}/{@code map}/struct/enum) needing a
   * stringifier.
   */
  boolean stringifiable(String type);

  /**
   * A {@code char*} C expression rendering {@code code} (of SAFE {@code type}) like the
   * interpreter.
   */
  String stringify(String code, String type);
}
