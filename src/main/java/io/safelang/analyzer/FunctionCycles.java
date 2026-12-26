package io.safelang.analyzer;

import io.safelang.ast.ASTNode;
import io.safelang.ast.EnumDeclarationNode;
import io.safelang.ast.FunctionDeclarationNode;
import io.safelang.ast.ListLiteralNode;
import io.safelang.ast.MapLiteralNode;
import io.safelang.ast.SetLiteralNode;
import io.safelang.ast.TraversingASTVisitor;
import io.safelang.ast.TypeDeclarationNode;
import io.safelang.ast.TypeNode;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Finds recursion that the call graph cannot see, because a function reaches itself through a
 * value. Calls of function values always end if every function has a type that is built from
 * smaller types. There are two ways around that, and code that uses one needs a {@code decreases}
 * clause:
 *
 * <ul>
 *   <li>reading a function out of a type that contains itself through a function, such as {@code
 *       type R { fn(R) -> int go; }};
 *   <li>moving a function that can receive or return other functions of unknown type into or out of
 *       a type variable, an untyped parameter or a raw collection.
 * </ul>
 */
final class FunctionCycles {

  private static final Set<String> SIMPLE =
      Set.of("int", "uint", "float", "string", "boolean", "bytes", "void");
  private static final Set<String> COLLECTIONS = Set.of("list", "map", "set", "tuple");

  private final Map<String, TypeDeclarationNode> types;
  private final Map<String, EnumDeclarationNode> enums;
  private final TypeResolver resolver;

  FunctionCycles(
      final Map<String, TypeDeclarationNode> types,
      final Map<String, EnumDeclarationNode> enums,
      final TypeResolver resolver) {
    this.types = types;
    this.enums = enums;
    this.resolver = resolver;
  }

  /**
   * Checks a read of a field or pattern variable of type {@code field} from a value of type {@code
   * owner}. {@code function} is the function that contains the code, or null for a lambda or code
   * outside functions.
   */
  void read(
      final TypeNode owner,
      final TypeNode field,
      final FunctionDeclarationNode function,
      final ASTNode node) {
    if (field == null || !holds(field, false, new HashSet<>()) || !cyclic(owner)) return;
    require(
        "reads a function out of type '"
            + owner.name()
            + "', which contains itself through that function",
        function,
        node);
  }

  /** Checks that a value of type {@code actual} may become a value of type {@code expected}. */
  void move(
      final TypeNode expected,
      final TypeNode actual,
      final FunctionDeclarationNode function,
      final ASTNode value,
      final ASTNode node) {
    if (!crosses(expected, actual, blank(value))) return;
    require(
        "moves a function between type '"
            + (expected != null ? expected.fullName() : "?")
            + "' and type '"
            + (actual != null ? actual.fullName() : "?")
            + "', so its real type is unknown",
        function,
        node);
  }

  private void require(
      final String problem, final FunctionDeclarationNode function, final ASTNode node) {
    if (function == null) {
      throw new SemanticException(
          "This code "
              + problem
              + ". It may call itself without end. Move it out of the lambda or top level into a"
              + " named function with a decreases clause",
          node.line(),
          node.column());
    }
    final var name = "Function '" + function.name() + "' ";
    if (!function.hasDecreases()) {
      throw new SemanticException(
          name + problem + ". It may call itself without end. Add a decreases clause",
          node.line(),
          node.column());
    }
    if (holds(function.returns(), true, new HashSet<>())) {
      throw new SemanticException(
          name
              + problem
              + ". It must not return a value that can hold a function, because its decreases clause"
              + " does not cover calls made after it returns. Call the function here and return the"
              + " result",
          node.line(),
          node.column());
    }
  }

  /** True for an empty literal in {@code node}, whose element type is unknown but harmless. */
  private static boolean blank(final ASTNode node) {
    if (node == null) return false;
    final var found = new boolean[1];
    node.accept(
        new TraversingASTVisitor<Void>() {
          @Override
          public Void visitListLiteral(final ListLiteralNode literal) {
            found[0] |= literal.elements().isEmpty();
            return super.visitListLiteral(literal);
          }

          @Override
          public Void visitMapLiteral(final MapLiteralNode literal) {
            found[0] |= literal.entries().isEmpty();
            return super.visitMapLiteral(literal);
          }

          @Override
          public Void visitSetLiteral(final SetLiteralNode literal) {
            found[0] |= literal.elements().isEmpty();
            return super.visitSetLiteral(literal);
          }
        });
    return found[0];
  }

  private boolean crosses(final TypeNode expected, final TypeNode actual, final boolean blank) {
    final var target = resolver.resolveAlias(expected);
    final var source = resolver.resolveAlias(actual);
    if (unknown(target)) return !unknown(source) && loose(source);
    if (unknown(source)) return carries(target, new HashSet<>());
    if (target.isUnion() || source.isUnion()) {
      final var left = target.isUnion() ? target.members() : List.of(target);
      final var right = source.isUnion() ? source.members() : List.of(source);
      for (final var from : right) {
        // A member that fits no member of the other type cannot arrive there.
        final var fits = left.stream().filter(to -> same(to, from)).toList();
        if (!fits.isEmpty() && fits.stream().allMatch(to -> crosses(to, from, blank))) return true;
      }
      return false;
    }
    if (!same(target, source)) return false;
    if (raw(target)) return loose(source);
    if (raw(source)) return !blank && carries(target, new HashSet<>());
    final var size = Math.min(target.parameters().size(), source.parameters().size());
    for (int index = 0; index < size; index++) {
      final var to = target.parameters().get(index);
      final var from = source.parameters().get(index);
      // Arguments go the other way: from the caller, who sees the expected type, to the function.
      final var argument = target.isFunction() && index < size - 1;
      if (argument ? crosses(from, to, blank) : crosses(to, from, blank)) return true;
    }
    return false;
  }

  private static boolean same(final TypeNode left, final TypeNode right) {
    return unknown(left) || unknown(right) || tail(left.name()).equals(tail(right.name()));
  }

  private static String tail(final String name) {
    return name.substring(name.lastIndexOf('.') + 1);
  }

  private static boolean unknown(final TypeNode type) {
    return type == null || type.isVariable() || untyped(type);
  }

  private static boolean untyped(final TypeNode type) {
    return type != null && "?".equals(type.name());
  }

  private static boolean raw(final TypeNode type) {
    return COLLECTIONS.contains(type.name()) && type.parameters().isEmpty();
  }

  /** The types of the fields of a struct or of all enum variants, or null for any other name. */
  private List<TypeNode> fields(final TypeNode type) {
    final var name = tail(type.name());
    final var struct = types.get(name);
    if (struct != null) {
      return struct.fields().stream()
          .map(field -> resolver.within(field.type(), struct.parameters(), type))
          .toList();
    }
    final var enumeration = enums.get(name);
    if (enumeration == null) return null;
    return enumeration.variants().stream()
        .flatMap(variant -> resolver.fields(enumeration, variant, type).stream())
        .toList();
  }

  /** True when a value of {@code type} may contain a function whose type the code does not show. */
  private boolean open(final TypeNode declared, final Set<String> seen) {
    final var type = resolver.resolveAlias(declared);
    if (unknown(type) || raw(type)) return true;
    if (type.isUnion()) return any(type.members(), member -> open(member, seen));
    if (SIMPLE.contains(type.name())) return false;
    if (type.isFunction()) {
      // An untyped lambda parameter is checked where the lambda uses it.
      return any(type.parameterTypes(), part -> !untyped(part) && open(part, seen))
          || open(type.returnType(), seen);
    }
    if (COLLECTIONS.contains(type.name())) {
      return any(type.parameters(), parameter -> open(parameter, seen));
    }
    if (!seen.add(type.fullName())) return false;
    final var fields = fields(type);
    return fields == null
        || endless(seen)
        || cyclic(type)
        || any(fields, field -> open(field, seen));
  }

  /** True for a function that can receive or return open values, or a collection of them. */
  private boolean loose(final TypeNode declared) {
    final var type = resolver.resolveAlias(declared);
    if (unknown(type)) return false;
    if (type.isUnion()) return any(type.members(), this::loose);
    if (type.isFunction()) return open(type, new HashSet<>());
    return COLLECTIONS.contains(type.name()) && any(type.parameters(), this::loose);
  }

  /** As {@link #loose}, or a struct or enum with such a function in it. */
  private boolean carries(final TypeNode declared, final Set<String> seen) {
    final var type = resolver.resolveAlias(declared);
    if (unknown(type)) return false;
    if (loose(type)) return true;
    if (COLLECTIONS.contains(type.name()) || type.isUnion()) {
      final var parts = type.isUnion() ? type.members() : type.parameters();
      return any(parts, part -> carries(part, seen));
    }
    final var fields = fields(type);
    return fields != null
        && seen.add(type.fullName())
        && (endless(seen) || any(fields, field -> carries(field, seen)));
  }

  /**
   * True when a value of {@code type} can hold a function. With {@code deep}, this includes unknown
   * types and functions inside structs and enums. Types that contain themselves do not count,
   * because {@link #read} covers their functions.
   */
  private boolean holds(final TypeNode declared, final boolean deep, final Set<String> seen) {
    final var type = resolver.resolveAlias(declared);
    if (unknown(type) || raw(type)) return deep;
    if (type.isFunction()) return true;
    if (type.isUnion() || COLLECTIONS.contains(type.name())) {
      final var parts = type.isUnion() ? type.members() : type.parameters();
      return any(parts, part -> holds(part, deep, seen));
    }
    if (!deep || SIMPLE.contains(type.name()) || cyclic(type)) return false;
    final var fields = fields(type);
    return fields == null
        || seen.add(type.fullName())
            && (endless(seen) || any(fields, field -> holds(field, true, seen)));
  }

  private static boolean any(final List<TypeNode> types, final Predicate<TypeNode> test) {
    return types.stream().anyMatch(test);
  }

  /**
   * True if a search has seen so many types that each may lead to a larger one, as in {@code type
   * Nest<U> { list<Nest<list<U>>> items; }}. The search then ends with the careful answer.
   */
  private static boolean endless(final Set<String> seen) {
    return seen.size() > 200;
  }

  /** True when the struct or enum {@code type} contains itself through a function. */
  private boolean cyclic(final TypeNode type) {
    final var fields = fields(type);
    return fields != null
        && any(fields, field -> reaches(field, tail(type.name()), false, new HashSet<>()));
  }

  private boolean reaches(
      final TypeNode declared, final String target, final boolean crossed, final Set<String> seen) {
    final var type = resolver.resolveAlias(declared);
    if (unknown(type)) return false;
    final var name = tail(type.name());
    if (crossed && name.equals(target)) return true;
    final var inside = crossed || type.isFunction();
    final var parts = type.isUnion() ? type.members() : type.parameters();
    if (any(parts, part -> reaches(part, target, inside, seen))) return true;
    final var fields = fields(type);
    return fields != null
        && seen.add(type.fullName() + crossed)
        && (endless(seen) || any(fields, field -> reaches(field, target, crossed, seen)));
  }
}
