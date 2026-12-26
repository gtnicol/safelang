package io.safelang.compiler.c;

import io.safelang.ModuleRegistry;
import io.safelang.ast.ASTNode;
import io.safelang.ast.FunctionCallNode;
import io.safelang.ast.FunctionDeclarationNode;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Context exposed to {@link CCallCompiler} for emitting SAFE function calls.
 *
 * <p>Function-call dispatch is the most cross-cutting cluster in the C backend: it touches the
 * imported-modules set, the function/enum registries, the current scope's variable map, the
 * registered builtins, the chained-default-argument alias map, and the visitor's name mangler. The
 * context surface is correspondingly wide.
 */
interface CCallContext {

  /** Recursively compile an AST node back through the top-level visitor. */
  String emit(ASTNode node);

  /** Translate a SAFE type to its C type. */
  String translate(String type);

  /** Best-effort SAFE type inference. */
  String infer(ASTNode node);

  /** True when {@code call} runs the function held by a variable. */
  boolean closure(FunctionCallNode call);

  /** {@code fn<P1, P2, ..., R>} → ordered list of all type parameters. */
  List<String> params(String fnType);

  /** Local variable type map for the current frame. */
  Map<String, String> variables();

  /** Function registry — keyed by both bare and mangled names. */
  Map<String, FunctionDeclarationNode> functions();

  /** The enum whose value {@code call} creates, or null for other calls. */
  String owner(FunctionCallNode call);

  /** Module-imported names (used to detect prefixed calls). */
  Set<String> modules();

  /** Set of mangled function names that have been declared in the output unit. */
  Set<String> emitted();

  /** Registry of cross-module functions; may be {@code null}. */
  ModuleRegistry registry();

  /** The module currently being emitted, or {@code null} at top level. */
  String currentModule();

  /** Apply C name mangling for module-qualified symbols ({@code safe__module_name}). */
  String mangle(String module, String name);

  /** Apply C name mangling for top-level user functions. */
  String mangle(String name);

  /** Delegate to the builtin resolver. */
  String resolveBuiltin(String name, List<ASTNode> arguments);

  /** Like {@link #resolveBuiltin}, for a call through a module, which does not take NaN. */
  String resolveLibrary(String name, List<ASTNode> arguments);

  /** Emit an argument, with a reference that the callee takes over. */
  String argument(FunctionCallNode call, int index);
}
