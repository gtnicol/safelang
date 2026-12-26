package io.safelang.compiler.c;

import io.safelang.ast.ASTNode;
import java.util.List;

/**
 * Context exposed to {@link CIndexCompiler} so it can compile container and index expressions,
 * query inferred types, and dispatch to the right runtime accessor by element type
 * (list/tuple/map).
 */
interface CIndexContext {

  String emit(ASTNode node);

  String infer(ASTNode node);

  String translate(String type);

  String unwrap(String code, String type);

  /** {@code list<T>} → element type {@code T}. */
  String inner(String type);

  /** {@code map<K, V>} → value type {@code V}. */
  String valued(String type);

  /** {@code map<K, V>} → key type {@code K}. */
  String keyed(String type);

  /** {@code tuple<T1, T2, ...>} indexed by a literal index node → element type. */
  String tuple(String type, ASTNode index);

  /** Runtime function prefix for map insertion ({@code safe_map_*_put_}). */
  String putter(String key);

  /** Runtime function prefix for map access ({@code safe_map_*_get_}). */
  String getter(String key);

  /** Is the SAFE type a heap-allocated, refcounted value carrying a SAFEHeader? */
  boolean isHeapRc(String type);

  /** The type of a variable, or of the field that a dotted path leads to, or null. */
  String path(List<String> parts);

  /** The C variable or field that {@code parts} name. */
  String place(List<String> parts);

  /** See {@link COwnershipContext#isConverted}. */
  boolean isConverted(ASTNode node);

  /** Convert an owned value between types that differ in their type variables. */
  String convert(String code, String from, String to);
}
