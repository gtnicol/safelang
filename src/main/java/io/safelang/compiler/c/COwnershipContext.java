package io.safelang.compiler.c;

import io.safelang.ast.ASTNode;
import io.safelang.ast.EnumDeclarationNode;
import io.safelang.ast.FunctionCallNode;
import io.safelang.ast.FunctionDeclarationNode;
import io.safelang.ast.LambdaNode;
import io.safelang.ast.TypeDeclarationNode;
import io.safelang.ast.VariableReferenceNode;
import java.util.Map;

/** What {@link COwnership} needs from the code generator. */
interface COwnershipContext {
  String emit(ASTNode node);

  /** The text of the value of {@code node}, as a string that the receiver owns. */
  String render(ASTNode node);

  String infer(ASTNode node);

  /** Let the C variable {@code name} stand for {@code node}, or no longer if it is null. */
  void bind(ASTNode node, String name);

  /** True while a C variable stands for {@code node}. */
  boolean isBound(ASTNode node);

  /** True when {@code call} runs the function held by a variable. */
  boolean closure(FunctionCallNode call);

  String translate(String type);

  String user(String name);

  /** True for values that are pointers to a counted block. */
  boolean isHeap(String type);

  /** The SAFE_KIND_* constant for the type, or "0". */
  String kind(String type);

  /** A constructor for an empty collection of the type, or null for other types. */
  String empty(String type);

  String inner(String type);

  /** Convert an owned value between types that differ in their type variables. */
  String convert(String code, String from, String to);

  /** A generic value that borrows what the C variable {@code place} holds. */
  String view(String place, String type);

  /** The address of the description of {@code type}. */
  String describe(String type);

  /** Give the parameters of a lambda without types those of the function type {@code type}. */
  void expect(LambdaNode lambda, String type);

  /** The type of a payload field, if {@code call} creates an enum value, or null. */
  String payload(FunctionCallNode call, int index);

  Map<String, TypeDeclarationNode> structs();

  Map<String, EnumDeclarationNode> enumerations();

  /** True for a name that refers to a function or an enum variant and not to a variable. */
  boolean isConstructor(VariableReferenceNode reference);

  /** True if {@code node} reads a field and converts it to a new value of another type. */
  boolean isConverted(ASTNode node);

  /** The function written in SAFE that a call runs, or null for builtins and other calls. */
  FunctionDeclarationNode callee(FunctionCallNode call);
}
