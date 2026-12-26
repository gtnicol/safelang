package io.safelang.compiler.c;

import io.safelang.ast.ASTNode;
import io.safelang.ast.CaseExpressionNode;
import io.safelang.ast.EnumPatternNode;
import io.safelang.ast.EnumVariantNode;
import io.safelang.ast.LiteralNode;
import io.safelang.ast.VariableReferenceNode;
import io.safelang.ast.Writes;
import java.util.HashMap;

/**
 * Emits C code for a SAFE {@code case ... of} expression.
 *
 * <p>The case expression lowers to a chain of nested ternary expressions ({@code (cond1 ? r1 :
 * (cond2 ? r2 : ... : fallback))}). Enum patterns compare against the variant's tag field; literal
 * patterns compare via {@code ==} (or {@code safe_string_same} for strings); pattern bindings are
 * exposed to the branch result via a GCC statement expression that introduces locals for each bound
 * field.
 *
 * <p>Stateless apart from the injected {@link CCaseContext}.
 */
final class CCaseCompiler {

  private final CCaseContext context;
  private final COwnership ownership;
  private int counter;

  CCaseCompiler(final CCaseContext context, final COwnership ownership) {
    this.context = context;
    this.ownership = ownership;
  }

  String compile(final CaseExpressionNode node) {
    final var builder = new StringBuilder();

    // Detect if subject is an enum type for tag-based matching
    String matched = null;
    // First try type inference on the subject
    final var inferred = context.infer(node.subject());
    if (inferred != null && context.enumerations().containsKey(inferred)) {
      matched = inferred;
    }
    // The patterns of a value of an open type can belong to several enums. Each branch looks for
    // its own.
    final var open = CTypes.variable(inferred);
    for (final var branch : node.branches()) {
      if (open || matched != null || !(branch.pattern() instanceof EnumPatternNode pattern))
        continue;
      final var owner = context.owner(pattern);
      if (owner != null) matched = owner.name();
    }
    // Fall back to scanning variant names
    if (!open && matched == null) {
      for (final var entry : context.enumerations().entrySet()) {
        for (final var variant : entry.getValue().variants()) {
          for (final var branch : node.branches()) {
            if (branch.pattern() instanceof EnumPatternNode ep) {
              if (variant.name().equals(ep.variant())) {
                matched = entry.getKey();
                break;
              }
            }
          }
          if (matched != null) break;
        }
        if (matched != null) break;
      }
    }

    final var subject = context.emit(node.subject());

    // Bind the subject to a temporary so it is evaluated once, not once per tag check, literal
    // comparison and extracted field. A plain variable that no branch writes to is read in place.
    final var changed = Writes.change(node.subject(), node.arms());
    final var bound = changed || !(node.subject() instanceof VariableReferenceNode);
    final var temp = "__case" + counter++ + "__";
    final var subjectRef = bound ? temp : subject;

    int depth = 0;

    // Check if all enum variants are covered (no fallthrough needed)
    boolean complete = false;
    if (matched != null && context.enumerations().containsKey(matched)) {
      final var variants = context.enumerations().get(matched).variants();
      long covered =
          node.branches().stream()
              .filter(b -> !b.hasGuard() && b.pattern() instanceof EnumPatternNode)
              .map(b -> ((EnumPatternNode) b.pattern()).variant())
              .distinct()
              .count();
      complete = covered >= variants.size();
    }

    if (!node.branches().isEmpty()) {
      for (int i = 0; i < node.branches().size(); i++) {
        final var branch = node.branches().get(i);
        final var outer = new HashMap<>(context.variables());
        // If all variants are covered, emit the last branch unconditionally
        final var exhaustive =
            complete
                && i == node.branches().size() - 1
                && !branch.isWildcard()
                && !branch.hasGuard();

        if (branch.isWildcard()) {
          final var result = ownership.arm(node, branch.result());
          if (branch.hasGuard()) {
            final var guard = ownership.value(branch.guard(), "boolean");
            builder.append("((").append(guard).append(") ? ").append(result).append(" : ");
            depth++;
          } else {
            builder.append(result);
          }
        } else {
          final var pattern = branch.pattern();
          final var type = pattern instanceof EnumPatternNode ep ? owner(ep, matched) : null;
          if (type != null && pattern instanceof EnumPatternNode ep) {
            // Enum pattern: compare tag and bind variables
            // Recursive enums are pointers and use -> for member access; value enums use dot.
            final var source =
                (open ? ownership.unpack(subjectRef + ".slot", type) : subjectRef)
                    + (context.recursive().contains(type) ? "->" : ".");
            final var condition = new StringBuilder();
            if (open) condition.append(ownership.has(subjectRef, type)).append(" && ");
            condition
                .append(source)
                .append("tag == ")
                .append(type)
                .append("_")
                .append(ep.variant());
            if (branch.hasGuard()) {
              // The guard reads the pattern's variables, so it needs its own copy of the bindings
              final var bindings = bind(ep, type, source, branch.guard());
              final var guard = ownership.value(branch.guard(), "boolean");
              condition
                  .append(" && ")
                  .append(
                      bindings.isEmpty()
                          ? guard
                          : "({ "
                              + bindings
                              + finished(guard, "boolean", releases(ep, type, branch.guard()))
                              + "; })");
            }
            final var bindings = bind(ep, type, source, branch.result());
            final var kind = context.infer(node);
            final var kept =
                ownership.isOwned(node) || kind != null && ownership.references("", kind).isEmpty();
            final var value =
                finished(
                    ownership.arm(node, branch.result()),
                    kind,
                    kept ? releases(ep, type, branch.result()) : "");
            context.variables().putAll(outer); // a name of the pattern can hide a variable
            final var result = bindings.isEmpty() ? value : "({ " + bindings + value + "; })";
            if (exhaustive) {
              builder.append(result);
            } else {
              builder.append("((").append(condition).append(") ? ").append(result).append(" : ");
              depth++;
            }
          } else {
            // Literal pattern: direct comparison
            String match;
            if (pattern instanceof LiteralNode) {
              match = context.emit(pattern);
            } else {
              match = "0";
            }
            final var condition = new StringBuilder();
            if (open && pattern instanceof LiteralNode) {
              condition
                  .append("safe_generic_equals(")
                  .append(subjectRef)
                  .append(", ")
                  .append(ownership.view(match, context.infer(pattern)))
                  .append(")");
            } else if (pattern instanceof LiteralNode.StringLiteral) {
              condition
                  .append("safe_string_same(")
                  .append(subjectRef)
                  .append(", ")
                  .append(match)
                  .append(")");
            } else {
              condition.append(subjectRef).append(" == ").append(match);
            }
            if (branch.hasGuard()) {
              condition.append(" && ").append(ownership.value(branch.guard(), "boolean"));
            }
            final var result = ownership.arm(node, branch.result());
            builder.append("((").append(condition).append(") ? ").append(result).append(" : ");
            depth++;
          }
        }
      }

      final var last = node.branches().getLast();
      if ((!last.isWildcard() || last.hasGuard()) && !complete) {
        if (node.hasFallback()) {
          builder.append(ownership.arm(node, node.fallback()));
        } else {
          builder.append(unmatched(node));
        }
      }

      builder.append(")".repeat(Math.max(0, depth)));
    }

    if (bound && (changed || ownership.isTemporary(node.subject()))) {
      final var result = context.infer(node);
      if ("void".equals(result)) {
        return "({ "
            + context.translate(inferred)
            + " "
            + temp
            + " = "
            + ownership.own(node.subject(), inferred)
            + "; "
            + builder
            + "; "
            + ownership.release(temp, inferred)
            + "})";
      }
      if (result != null
          && (ownership.isOwned(node) || ownership.references("", result).isEmpty())) {
        return "({ "
            + context.translate(inferred)
            + " "
            + temp
            + " = "
            + ownership.own(node.subject(), inferred)
            + "; __auto_type __result__ = "
            + builder
            + "; "
            + ownership.release(temp, inferred)
            + "__result__; })";
      }
    }
    if (bound) {
      return "({ __typeof__(" + subject + ") " + temp + " = " + subject + "; " + builder + "; })";
    }
    return builder.toString();
  }

  /** The enum of a pattern: that of the subject, or its own if the type of the subject is open. */
  private String owner(final EnumPatternNode pattern, final String subject) {
    if (subject != null) return subject;
    final var owner = context.owner(pattern);
    return owner != null ? owner.name() : null;
  }

  /** What happens if no branch matches, as a C expression with the type of the branches. */
  private String unmatched(final CaseExpressionNode node) {
    final var type = context.infer(node);
    final var value =
        CTypes.variable(type)
            ? "safe_generic_void()"
            : type == null || "void".equals(type)
                ? "(void)0"
                : "(" + context.translate(type) + "){0}";
    return context.isPartial(node)
        ? "({ safe_fail(\"" + CaseExpressionNode.UNMATCHED + "\"); " + value + "; })"
        : value;
  }

  /**
   * C declarations that copy the payload of {@code pattern} out of the enum reached through {@code
   * source}. A variable that {@code body} writes to gets references of its own. Also records each
   * variable's type so the guard and result can be compiled.
   */
  private String bind(
      final EnumPatternNode pattern, final String type, final String source, final ASTNode body) {
    final var variant = pattern.hasBindings() ? lookupVariant(type, pattern.variant()) : null;
    if (variant == null) return "";
    final var written = Writes.of(body);
    final var builder = new StringBuilder();
    for (int j = 0; j < pattern.bindings().size() && j < variant.fields().size(); j++) {
      final var name = pattern.bindings().get(j);
      final var field = CTypes.text(variant.fields().get(j));
      builder
          .append(context.translate(field))
          .append(" ")
          .append(context.user(name))
          .append(" = ")
          .append(source)
          .append("data.")
          .append(pattern.variant())
          .append("._")
          .append(j)
          .append("; ");
      if (written.contains(name)) {
        builder.append(ownership.retain(context.user(name), field));
      }
      context.variables().put(name, field);
    }
    return builder.toString();
  }

  /**
   * Code that releases what {@link #bind} has retained for the variables that {@code body} writes.
   */
  private String releases(final EnumPatternNode pattern, final String type, final ASTNode body) {
    final var variant = pattern.hasBindings() ? lookupVariant(type, pattern.variant()) : null;
    if (variant == null) return "";
    final var written = Writes.of(body);
    final var builder = new StringBuilder();
    for (int j = 0; j < pattern.bindings().size() && j < variant.fields().size(); j++) {
      final var name = pattern.bindings().get(j);
      if (!written.contains(name)) continue;
      final var field = CTypes.text(variant.fields().get(j));
      builder.append(ownership.release(context.user(name), field));
    }
    return builder.toString();
  }

  /** The {@code value} of a branch, followed by {@code releases}. */
  private static String finished(final String value, final String type, final String releases) {
    if (releases.isEmpty()) return value;
    return "void".equals(type)
        ? value + "; " + releases
        : "__auto_type __kept__ = " + value + "; " + releases + "__kept__";
  }

  /** Look up an enum variant by name within a known enum type. */
  private EnumVariantNode lookupVariant(final String name, final String label) {
    final var declaration = context.enumerations().get(name);
    if (declaration == null) return null;
    for (final var variant : declaration.variants()) {
      if (variant.name().equals(label)) return variant;
    }
    return null;
  }
}
