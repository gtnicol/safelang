package io.safelang.compiler.c;

import io.safelang.ast.EnumDeclarationNode;
import io.safelang.ast.TypeDeclarationNode;
import java.util.List;
import java.util.Map;

/** What {@link CGenerics} needs to know about the program. */
interface CGenericContext {

  String translate(String type);

  String stringify(String code, String type);

  String user(String name);

  List<String> params(String type);

  List<String> split(String types);

  Map<String, TypeDeclarationNode> structs();

  Map<String, EnumDeclarationNode> enumerations();

  /** Add a definition, with its declaration in front of all definitions. */
  void define(String declaration, String definition);
}
