package io.safelang.compiler.c;

import io.safelang.ast.TypeNode;
import java.util.List;
import java.util.regex.Pattern;

/** The names that the C backend uses for SAFE types. */
final class CTypes {

  private static final List<String> COLLECTIONS = List.of("list", "map", "set", "tuple", "fn");

  private static final List<String> NUMBERS = List.of("int", "uint", "float");

  private static final List<String> KEYS = List.of("string", "int", "uint", "float", "boolean");

  private static final Pattern UNKNOWN =
      Pattern.compile("\\b(null|void|(list|map|set)(?![\\w<]))\\b");

  private CTypes() {}

  /**
   * The name of {@code type}. A struct or enum is named without its module and its parameters: C
   * has one type for {@code Opt<int>} and {@code Opt<string>}, whose fields of type {@code ?T} know
   * what they hold. A union is a {@code ?} without a name, because its values know their type too.
   */
  static String text(final TypeNode type) {
    if (type.isUnion()) return "?";
    if (type.isVariable()) return "?" + type.name();
    final var name = type.name().replaceFirst("^.*[.:]", "");
    if (type.parameters().isEmpty() || !COLLECTIONS.contains(name)) return name;
    final var parameters = type.parameters().stream().map(CTypes::text).toList();
    if ("map".equals(name) && parameters.size() == 2) {
      return map(parameters.getFirst(), parameters.getLast());
    }
    return String.join(", ", parameters).transform(inner -> name + "<" + inner + ">");
  }

  /** The type of a map. A key that is not a string or a number is a generic value. */
  static String map(final String key, final String value) {
    final var plain = open(key) || unknown(key) || KEYS.contains(key);
    return "map<" + (plain ? key : "?") + ", " + value + ">";
  }

  /** True if {@code type} is a {@code map} or {@code set}, also one of unknown elements. */
  static boolean is(final String name, final String type) {
    return type != null && (type.equals(name) || type.startsWith(name + "<"));
  }

  /** True for a type variable. */
  static boolean variable(final String type) {
    return type != null && type.startsWith("?");
  }

  /** True for a type that contains a type variable. */
  static boolean open(final String type) {
    return type != null && type.contains("?");
  }

  /** True if the types of two elements show that a collection holds values of different types. */
  static boolean mixed(final String first, final String second) {
    return !UNKNOWN.matcher(first + "," + second).find()
        && !canonical(first).equals(canonical(second))
        && !(NUMBERS.contains(first) && NUMBERS.contains(second));
  }

  /** True for a type that has a part which is not known, such as the elements of {@code []}. */
  static boolean unknown(final String type) {
    return UNKNOWN.matcher(type).find();
  }

  /** {@code type} with element types for the collections without any, which are empty. */
  static String filled(final String type) {
    return type == null
        ? null
        : type.replaceAll("\\b(list|set)(?![\\w<])", "$1<int>")
            .replaceAll("\\bmap(?![\\w<])", "map<int, int>");
  }

  /** {@code type} with every type variable written as {@code ?}. */
  static String canonical(final String type) {
    return type.replaceAll("\\?\\w*", "?").replace(" ", "");
  }

  /** True if a value has to be converted when it moves between the two types. */
  static boolean differ(final String from, final String to) {
    return to != null
        && (open(from) || open(to))
        && (from == null || !canonical(from).equals(canonical(to)));
  }
}
