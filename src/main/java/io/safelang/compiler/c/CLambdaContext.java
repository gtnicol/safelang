package io.safelang.compiler.c;

import io.safelang.ast.ASTNode;
import io.safelang.ast.FunctionCallNode;
import io.safelang.ast.LambdaNode;
import io.safelang.ast.ParameterNode;
import java.util.List;
import java.util.Map;

interface CLambdaContext {

  /** Mangle a user-supplied identifier to avoid collision with C reserved words. */
  String user(String name);

  boolean has(LambdaNode node);

  String name(LambdaNode node);

  void name(LambdaNode node, String name);

  List<String> captures(LambdaNode node);

  void captures(LambdaNode node, List<String> captures);

  String next();

  Map<String, String> variables();

  String translate(String type);

  /**
   * True when the type is a heap-RC kind (list/map/set/bytes/recursive enum). Closure captures of
   * such types bump the refcount on store and release it when the closure disposes.
   */
  boolean isHeapRc(String type);

  String infer(ASTNode node);

  /** True when {@code call} runs the function held by a variable. */
  boolean closure(FunctionCallNode call);

  String body(LambdaNode node);

  void define(String code);

  void indent(StringBuilder builder);

  void pad(StringBuilder builder);

  /** The type of a parameter, which may follow from the place that the lambda is used in. */
  String type(ParameterNode parameter);

  /** The type of the result, or null. */
  String result(LambdaNode node);
}
