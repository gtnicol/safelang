package io.safelang.analyzer;

import io.safelang.ModuleRegistry;
import io.safelang.ast.*;
import io.safelang.runtime.BuiltinRegistry;
import java.util.*;

/**
 * Checks at compile time that recursion ends. This is one half of the termination model of SAFE.
 * The other half is the {@code decreases(expr)} clause, which every target checks on each call.
 *
 * <p>Functions that call each other in a cycle are checked together. A function needs a clause
 * unless one of these holds:
 *
 * <ul>
 *   <li><b>Structural recursion</b>: every call passes parameters of a recursive enum type or parts
 *       of them that a pattern has bound. No two arguments overlap, and every cycle passes a
 *       smaller part, so the total size shrinks.
 *   <li><b>Numeric recursion</b>: the function calls only itself, and {@link NumericRecursion}
 *       proves that it ends.
 * </ul>
 *
 * <p>The call graph includes calls in contracts, default values, {@code decreases} expressions and
 * constants that hold functions. {@link FunctionCycles} covers functions that reach themselves
 * through other values. Code that is not understood is rejected, never accepted.
 */
class TerminationChecker {

  private static final Set<String> PLAIN =
      Set.of("int", "uint", "float", "string", "boolean", "bytes");

  /** Marks a variable that says nothing about the size of its value. */
  private static final Part HIDDEN = new Part(null, null, false);

  private final ModuleRegistry registry;
  private final Map<String, FunctionDeclarationNode> functions;
  private final Map<String, EnumDeclarationNode> enums;
  private final Map<String, EnumDeclarationNode> recursive;
  private final boolean module;
  private final Set<String> nonStrict = new HashSet<>();
  private final Map<String, ASTNode> constants;
  private final Map<String, VariableDeclarationNode> holders = new HashMap<>();
  private Map<String, ASTNode> visible = Map.of();
  private Set<String> changed = Set.of();

  TerminationChecker(
      final ModuleRegistry registry,
      final Map<String, FunctionDeclarationNode> functions,
      final Map<String, EnumDeclarationNode> enums,
      final boolean module) {
    this(registry, functions, enums, module, List.of());
  }

  TerminationChecker(
      final ModuleRegistry registry,
      final Map<String, FunctionDeclarationNode> functions,
      final Map<String, EnumDeclarationNode> enums,
      final boolean module,
      final List<ASTNode> statements) {
    this.registry = registry;
    this.functions = functions;
    this.enums = enums;
    this.module = module;
    this.recursive = new HashMap<>();
    detect();
    constants = local(statements);
    for (final var node : statements) {
      if (node instanceof VariableDeclarationNode variable
          && variable.isConstant()
          && variable.hasInitializer()
          && !PLAIN.contains(variable.type().name())) {
        holders.put(variable.name(), variable);
      }
    }
  }

  void check() {
    final var graph = graph();
    clauses(graph);
    final var groups = RecursionCycleDetector.cycles(graph);
    for (final var group : groups) {
      check(group);
    }
  }

  /** Rejects a {@code decreases} expression that needs the function it belongs to. */
  private void clauses(final Map<String, Set<String>> graph) {
    for (final var function : functions.values()) {
      if (!function.hasDecreases()) continue;
      final var reached = new HashSet<String>();
      collect(function.decreases(), reached, new HashMap<>());
      final var open = new ArrayDeque<>(reached);
      while (!open.isEmpty()) {
        for (final var next : graph.getOrDefault(open.pop(), Set.of())) {
          if (reached.add(next)) open.push(next);
        }
      }
      if (reached.contains(function.name())) {
        error(
            "The decreases expression of function '"
                + function.name()
                + "' calls '"
                + function.name()
                + "' again, directly or through another function. Use an expression that does not"
                + " need this function",
            function);
      }
    }
  }

  private void detect() {
    // Build enum dependency graph: enum A → enum B if any variant of A has a field of type B
    final var graph = new HashMap<String, Set<String>>();
    for (final var entry : enums.entrySet()) {
      final var deps = new HashSet<String>();
      for (final var variant : entry.getValue().variants()) {
        for (final var field : variant.fields()) {
          if (enums.containsKey(field.name())) {
            deps.add(field.name());
          }
        }
      }
      graph.put(entry.getKey(), deps);
    }
    // Any enum in an SCC (size > 1, or self-edge) is recursive
    final var groups = RecursionCycleDetector.cycles(graph);
    for (final var group : groups) {
      for (final var name : group) {
        recursive.put(name, enums.get(name));
      }
    }
  }

  private Map<String, Set<String>> graph() {
    final var graph = new HashMap<String, Set<String>>();
    for (final var entry : functions.entrySet()) {
      final var targets = new HashSet<String>();
      final var aliases = new HashMap<String, String>();
      final var function = entry.getValue();
      // Scan default parameter values
      for (final var parameter : function.parameters()) {
        if (parameter.hasDefault()) {
          collect(parameter.initial(), targets, aliases);
        }
      }
      // Scan requires/ensures contracts
      if (function.hasRequires()) collect(function.requires(), targets, aliases);
      if (function.hasEnsures()) collect(function.ensures(), targets, aliases);
      if (function.hasDecreases()) collect(function.decreases(), targets, aliases);
      for (final var node : function.body()) {
        collect(node, targets, aliases);
      }
      graph.put(entry.getKey(), targets);
    }
    return graph;
  }

  private void collect(
      final ASTNode node, final Set<String> targets, final Map<String, String> aliases) {
    if (node == null) return;
    new CallEdgeCollector(targets, aliases).walk(node);
  }

  /** The constants that {@code function} reads and that lead back into {@code group}. */
  private Set<String> holding(final FunctionDeclarationNode function, final Set<String> group) {
    final var names = new TreeSet<String>();
    final var collector = new CallEdgeCollector(new HashSet<>(), new HashMap<>());
    collector.walk(function);
    for (final var name : collector.constants) {
      final var targets = new HashSet<String>();
      collect(holders.get(name).initializer(), targets, new HashMap<>());
      if (!Collections.disjoint(targets, group)) names.add(name);
    }
    return names;
  }

  /**
   * Full-tree visitor that records call edges and function-reference identifiers into {@code
   * targets}, and tracks variable→function aliases in {@code aliases}. Inherits structural
   * recursion from {@link TraversingASTVisitor} so only the three nodes with custom behaviour —
   * variable reference, function call, variable/assignment alias tracking — need explicit handling.
   */
  private final class CallEdgeCollector extends TraversingASTVisitor<Void> {

    private final Set<String> targets;
    private final Map<String, String> tracked;
    private final Set<String> constants = new HashSet<>();

    CallEdgeCollector(final Set<String> targets, final Map<String, String> tracked) {
      this.targets = targets;
      this.tracked = tracked;
    }

    /** Entry point that accepts any ASTNode and runs it through {@code this} visitor. */
    void walk(final ASTNode node) {
      node.accept(this);
    }

    /** A constant that holds a function leads to everything that its value can call. */
    private void constant(final String name) {
      final var holder = holders.get(name);
      if (holder != null && constants.add(name)) walk(holder.initializer());
    }

    @Override
    public Void visitVariableReference(final VariableReferenceNode reference) {
      if (reference.hasPrefix()) return null;
      final var name = reference.parts().get(0);
      if (reference.parts().size() == 1 && functions.containsKey(name)) targets.add(name);
      constant(name);
      return null;
    }

    @Override
    public Void visitFunctionCall(final FunctionCallNode call) {
      final var name = call.hasPrefix() ? null : call.name();
      if (name != null && functions.containsKey(name) && !registry.isClosure(call)) {
        targets.add(name);
      } else if (name != null && tracked.containsKey(name)) {
        targets.add(tracked.get(name));
      }
      if (registry.isClosure(call)) constant(name);
      return super.visitFunctionCall(call);
    }

    @Override
    public Void visitVariableDeclaration(final VariableDeclarationNode declaration) {
      if (declaration.hasInitializer()) {
        track(declaration.name(), declaration.initializer());
      }
      return super.visitVariableDeclaration(declaration);
    }

    @Override
    public Void visitAssignment(final AssignmentNode assignment) {
      if (assignment.parts().size() == 1) {
        track(assignment.parts().get(0), assignment.value());
      }
      return super.visitAssignment(assignment);
    }

    private void track(final String alias, final ASTNode value) {
      if (value instanceof VariableReferenceNode reference
          && !reference.hasPrefix()
          && reference.parts().size() == 1) {
        final var target = reference.parts().get(0);
        if (functions.containsKey(target)) {
          tracked.put(alias, target);
        }
      }
    }
  }

  private void check(final Set<String> group) {
    nonStrict.clear();

    for (final var name : group) {
      final var function = functions.get(name);
      final var holding = holding(function, group);
      if (!function.hasDecreases() && !holding.isEmpty()) {
        error(
            "Function '"
                + name
                + "' may call itself through the constant '"
                + holding.iterator().next()
                + "'. Add a decreases clause",
            function);
      }
      final var params = new ArrayList<ParameterNode>();
      for (final var parameter : function.parameters()) {
        if (recursive.containsKey(parameter.type().name())) {
          params.add(parameter);
        }
      }

      if (params.isEmpty()) {
        if (group.size() == 1) {
          // Self-recursive: check arithmetic decrease or decreases clause
          arithmetic(name, function);
        } else if (!function.hasDecreases()) {
          final var sorted = new ArrayList<>(group);
          Collections.sort(sorted);
          error(
              "Function '"
                  + name
                  + "' in mutual recursion cycle "
                  + sorted
                  + " has no parameter of a recursive enum type for structural decrease",
              function);
        }
        continue;
      }

      // The runtime checks the clause on every call, so the calls need no proof.
      if (function.hasDecreases()) continue;

      changed = Writes.of(function.code());
      changed.addAll(Declarations.unbound(function.code()));
      final var components = new HashMap<String, Part>();
      // Walk default parameter values
      for (final var parameter : function.parameters()) {
        if (parameter.hasDefault()) {
          walk(parameter.initial(), name, group, function.parameters(), params, components);
        }
      }
      // Walk requires/ensures contracts
      if (function.hasRequires())
        walk(function.requires(), name, group, function.parameters(), params, components);
      if (function.hasEnsures())
        walk(function.ensures(), name, group, function.parameters(), params, components);
      for (final var node : function.body()) {
        walk(node, name, group, function.parameters(), params, components);
      }
    }

    if (hasNonStrictCycle(group)) {
      final var sorted = new ArrayList<>(group);
      Collections.sort(sorted);
      final var type = enumerated(group);
      final var path = cycle(group);
      error(
          "Mutual recursion cycle "
              + sorted
              + " does not structurally decrease on type '"
              + type
              + "'"
              + (path.isEmpty() ? "" : " (call chain: " + String.join(" -> ", path) + ")"),
          functions.get(sorted.get(0)));
    }
  }

  private String enumerated(final Set<String> group) {
    for (final var name : group) {
      final var function = functions.get(name);
      for (final var parameter : function.parameters()) {
        if (recursive.containsKey(parameter.type().name())) {
          return parameter.type().name();
        }
      }
    }
    return "?";
  }

  private boolean hasNonStrictCycle(final Set<String> group) {
    final var edges = new HashMap<String, Set<String>>();
    for (final var name : group) {
      edges.put(name, new HashSet<>());
    }
    for (final var edge : nonStrict) {
      final var parts = edge.split("→");
      if (edges.containsKey(parts[0])) {
        edges.get(parts[0]).add(parts[1]);
      }
    }

    for (final var start : group) {
      final var visited = new HashSet<String>();
      if (dfs(start, start, edges, visited)) {
        return true;
      }
    }
    return false;
  }

  private boolean dfs(
      final String current,
      final String target,
      final Map<String, Set<String>> edges,
      final Set<String> visited) {
    for (final var next : edges.getOrDefault(current, Set.of())) {
      if (next.equals(target)) {
        return true;
      }
      if (visited.add(next)) {
        if (dfs(next, target, edges, visited)) {
          return true;
        }
      }
    }
    return false;
  }

  private List<String> cycle(final Set<String> group) {
    final var edges = new HashMap<String, Set<String>>();
    for (final var name : group) {
      edges.put(name, new HashSet<>());
    }
    for (final var edge : nonStrict) {
      final var parts = edge.split("→");
      if (edges.containsKey(parts[0])) {
        edges.get(parts[0]).add(parts[1]);
      }
    }
    for (final var start : group) {
      final var path = new ArrayList<String>();
      path.add(start);
      if (trace(start, start, edges, new HashSet<>(), path)) {
        return path;
      }
    }
    return List.of();
  }

  private boolean trace(
      final String current,
      final String target,
      final Map<String, Set<String>> edges,
      final Set<String> visited,
      final List<String> path) {
    for (final var next : edges.getOrDefault(current, Set.of())) {
      if (next.equals(target)) {
        path.add(next);
        return true;
      }
      if (visited.add(next)) {
        path.add(next);
        if (trace(next, target, edges, visited, path)) {
          return true;
        }
        path.remove(path.size() - 1);
      }
    }
    return false;
  }

  private void walk(
      final ASTNode node,
      final String caller,
      final Set<String> group,
      final List<ParameterNode> all,
      final List<ParameterNode> params,
      final Map<String, Part> components) {
    if (node == null) return;
    new RecursionWalker(caller, group, all, params, components).walk(node);
  }

  /**
   * Full-tree visitor that drives the recursive-call verification. Inherits the uniform "visit all
   * children" traversal from {@link TraversingASTVisitor}; only the nodes that feed custom
   * behaviour — function calls to verify, variable tracking, and case expressions that bind
   * sub-components — override their visit methods.
   */
  private final class RecursionWalker extends TraversingASTVisitor<Void> {

    private final String caller;
    private final Set<String> group;
    private final List<ParameterNode> all;
    private final List<ParameterNode> params;
    private Map<String, Part> components;

    RecursionWalker(
        final String caller,
        final Set<String> group,
        final List<ParameterNode> all,
        final List<ParameterNode> params,
        final Map<String, Part> components) {
      this.caller = caller;
      this.group = group;
      this.all = all;
      this.params = params;
      this.components = components;
    }

    void walk(final ASTNode node) {
      node.accept(this);
    }

    @Override
    public Void visitFunctionCall(final FunctionCallNode call) {
      // Delegate to the verify-and-recurse helper which knows how to
      // distinguish calls we must check (in-cycle) from simple descents.
      TerminationChecker.this.walk(call, caller, group, all, params, components);
      return null;
    }

    @Override
    public Void visitVariableReference(final VariableReferenceNode reference) {
      final var name = name(reference);
      if (name != null && group.contains(name) && !functions.get(name).hasDecreases()) {
        error(
            "Function '"
                + name
                + "' is used as a value inside its own recursion, so its calls cannot be proven to"
                + " decrease. Call it directly, or add a decreases clause",
            reference);
      }
      return null;
    }

    @Override
    public Void visitCaseExpression(final CaseExpressionNode node) {
      walk(node.subject());
      for (final var caseBranch : node.branches()) {
        // branch() creates its own extended components map for the branch
        // result's walk, so sibling branches see the original mapping.
        branch(caseBranch, node.subject(), caller, group, all, params, components);
      }
      if (node.hasFallback()) {
        walk(node.fallback());
      }
      return null;
    }
  }

  private void walk(
      final FunctionCallNode call,
      final String caller,
      final Set<String> group,
      final List<ParameterNode> all,
      final List<ParameterNode> params,
      final Map<String, Part> components) {
    for (final var argument : call.arguments()) {
      walk(argument, caller, group, all, params, components);
    }

    final var target = resolve(call, group);
    if (target == null || functions.get(target).hasDecreases()) {
      return;
    }

    verify(call, target, caller, all, params, components);
  }

  private String resolve(final FunctionCallNode call, final Set<String> group) {
    if (call.hasPrefix()) {
      return null;
    }
    return group.contains(call.name()) && !registry.isClosure(call) ? call.name() : null;
  }

  private void branch(
      final CaseBranchNode branch,
      final ASTNode subject,
      final String caller,
      final Set<String> group,
      final List<ParameterNode> all,
      final List<ParameterNode> params,
      final Map<String, Part> components) {
    final var extended = new HashMap<>(components);
    if (branch.pattern() instanceof EnumPatternNode pattern) {
      final var whole = part(name(subject), all, components);
      final var variant = whole != null ? variant(whole.type(), pattern.variant()) : null;
      final var bindings = pattern.bindings();
      for (int i = 0; i < bindings.size(); i++) {
        final var smaller =
            variant != null
                && i < variant.fields().size()
                && variant.fields().get(i).name().equals(whole.type());
        // A binding that proves nothing still hides an outer variable of the same name.
        extended.put(
            bindings.get(i),
            smaller
                ? new Part(whole.type(), whole.path() + "/" + pattern.variant() + "." + i, true)
                : HIDDEN);
      }
    }
    if (branch.hasGuard()) walk(branch.guard(), caller, group, all, params, extended);
    walk(branch.result(), caller, group, all, params, extended);
  }

  private void verify(
      final FunctionCallNode call,
      final String callee,
      final String caller,
      final List<ParameterNode> all,
      final List<ParameterNode> params,
      final Map<String, Part> components) {
    final var target = functions.get(callee);
    final var arguments = call.arguments();

    final var targets = new ArrayList<ParameterNode>();
    for (final var parameter : target.parameters()) {
      if (recursive.containsKey(parameter.type().name())) {
        targets.add(parameter);
      }
    }

    if (targets.isEmpty()) {
      return;
    }

    boolean strict = false;
    final var passed = new ArrayList<Part>();
    for (final var parameter : targets) {
      final int position = target.parameters().indexOf(parameter);
      if (position >= arguments.size()) {
        error(
            "Recursive call to '"
                + call.name()
                + "' uses the default value of parameter '"
                + parameter.name()
                + "', which may be larger than the current value. Pass the argument, or add a"
                + " decreases clause",
            call);
      }

      final var name = name(arguments.get(position));
      final var part = part(name, all, components);
      if (part == null || !parameter.type().name().equals(part.type())) {
        final var reason =
            name != null && (changed.contains(name) || components.get(name) == HIDDEN)
                ? ". Here '" + name + "' is changed or hidden by another variable"
                : "";
        error(
            "Recursive call to '"
                + call.name()
                + "' does not structurally decrease. Argument for parameter '"
                + parameter.name()
                + "' (type "
                + parameter.type().name()
                + ") must be a pattern-bound sub-component or parameter"
                + reason,
            call);
      }
      if (passed.stream().anyMatch(part::overlaps)) {
        error(
            "Recursive call to '"
                + call.name()
                + "' passes two arguments that contain the same part of a parameter, so together they"
                + " may grow. Add a decreases clause",
            call);
      }
      passed.add(part);
      strict |= part.smaller();
    }

    if (!strict) {
      nonStrict.add(caller + "→" + callee);
    }
  }

  /** What {@code name} holds: a parameter, a smaller part of one, or null for anything else. */
  private Part part(
      final String name, final List<ParameterNode> all, final Map<String, Part> components) {
    if (name == null || changed.contains(name)) return null;
    final var known = components.get(name);
    if (known != null) return known == HIDDEN ? null : known;
    for (final var parameter : all) {
      if (parameter.name().equals(name)) return new Part(parameter.type().name(), name, false);
    }
    return null;
  }

  /**
   * A parameter of the enum {@code type}, or a smaller part of it. The {@code path} starts with the
   * parameter and adds the variant and field of every match on the way to the part.
   */
  private record Part(String type, String path, boolean smaller) {

    boolean overlaps(final Part other) {
      final var left = path + "/";
      final var right = other.path + "/";
      return left.startsWith(right) || right.startsWith(left);
    }
  }

  private EnumVariantNode variant(final String name, final String label) {
    final var enumeration = recursive.get(name);
    if (enumeration == null) {
      return null;
    }
    for (final var variant : enumeration.variants()) {
      if (variant.name().equals(label)) {
        return variant;
      }
    }
    return null;
  }

  private String name(final ASTNode node) {
    if (node instanceof VariableReferenceNode reference) {
      final var parts = reference.parts();
      if (!reference.hasPrefix() && parts.size() == 1) {
        return parts.get(0);
      }
    }
    return null;
  }

  private void arithmetic(final String name, final FunctionDeclarationNode function) {
    visible = literals(function);

    // In module context, skip functions that merely delegate to a same-named builtin
    // (e.g., sqrt(x) { return sqrt(x); }) — these are not true self-recursion
    if (module && isBuiltinWrapper(name, function)) return;

    // If a decreases clause is provided, the user has given an explicit termination
    // measure — skip automatic arithmetic decrease checking but still verify base case
    if (function.hasDecreases()) {
      final var calls = new ArrayList<FunctionCallNode>();
      for (final var node : function.body()) {
        self(node, name, calls);
      }
      if (!calls.isEmpty() && !hasBaseCase(function.body(), name)) {
        error(
            "Self-recursive function '"
                + name
                + "' has no base case (missing non-recursive branch in conditional)",
            function);
      }
      return;
    }

    final var calls = new ArrayList<FunctionCallNode>();
    // A single collector accumulates variable→function aliases across
    // parameter defaults, contracts, and body statements so a `var foo =
    // knownFn;` in the body is honoured for later `foo()` calls.
    final var collector = new SelfReferenceCollector(name, calls);
    for (final var parameter : function.parameters()) {
      if (parameter.hasDefault()) {
        collector.walk(parameter.initial());
      }
    }
    if (function.hasRequires()) collector.walk(function.requires());
    if (function.hasEnsures()) collector.walk(function.ensures());
    for (final var node : function.body()) {
      collector.walk(node);
    }
    if (calls.isEmpty()) return;

    new NumericRecursion(function, calls, visible).check();
  }

  /**
   * The constants with a literal value that {@code function} sees under their own name. A constant
   * of the body counts only if no code before its declaration names it.
   */
  private Map<String, ASTNode> literals(final FunctionDeclarationNode function) {
    final var names = Declarations.of(function.code());
    final var found = new HashMap<>(constants);
    found.keySet().removeAll(names);
    function.parameters().forEach(parameter -> found.remove(parameter.name()));
    final var local = local(function.body());
    final var mentioned = new HashSet<String>();
    final var mentions =
        new TraversingASTVisitor<Void>() {
          @Override
          public Void visitVariableReference(final VariableReferenceNode node) {
            mentioned.add(node.parts().getFirst());
            return null;
          }
        };
    for (final var node : function.code()) {
      if (node instanceof VariableDeclarationNode variable
          && local.containsKey(variable.name())
          && Collections.frequency(names, variable.name()) == 1
          && !mentioned.contains(variable.name())) {
        found.put(variable.name(), variable.initializer());
      }
      node.accept(mentions);
    }
    return found;
  }

  /** True when some conditional in {@code body} has a branch that does not call {@code name}. */
  private boolean hasBaseCase(final List<ASTNode> body, final String name) {
    final var finder = new BaseCaseFinder(name);
    body.forEach(node -> node.accept(finder));
    return finder.found;
  }

  private final class BaseCaseFinder extends TraversingASTVisitor<Void> {

    private final String name;
    private boolean found;

    BaseCaseFinder(final String name) {
      this.name = name;
    }

    private boolean calls(final ASTNode node) {
      return AstReferences.contains(node, name);
    }

    @Override
    public Void visitIfExpression(final IfExpressionNode node) {
      if (!calls(node.condition())) {
        found |= !calls(node.then()) && !isTriviallyFalse(node.condition());
        found |=
            (!node.hasOtherwise() || !calls(node.otherwise()))
                && !(node.hasOtherwise() && isTriviallyTrue(node.condition()));
      }
      return super.visitIfExpression(node);
    }

    @Override
    public Void visitBinaryExpression(final BinaryExpressionNode node) {
      final var logical = "&&".equals(node.operator()) || "||".equals(node.operator());
      found |= logical && !calls(node.left()) && evaluate(node.left()) == null;
      return super.visitBinaryExpression(node);
    }

    @Override
    public Void visitCaseExpression(final CaseExpressionNode node) {
      if (!calls(node.subject())) {
        for (final var branch : node.branches()) {
          final var guarded =
              branch.hasGuard() && (isTriviallyFalse(branch.guard()) || calls(branch.guard()));
          found |= !guarded && !calls(branch.result());
        }
        found |= node.hasFallback() && !calls(node.fallback());
      }
      return super.visitCaseExpression(node);
    }
  }

  private boolean isTriviallyFalse(final ASTNode node) {
    final var result = evaluate(node);
    return result != null && !result;
  }

  private boolean isTriviallyTrue(final ASTNode node) {
    final var result = evaluate(node);
    return result != null && result;
  }

  /** Attempt to evaluate a constant boolean expression. Returns null if not determinable. */
  private Boolean evaluate(final ASTNode node) {
    if (node instanceof LiteralNode.BoolLiteral lit) {
      return lit.value();
    }
    if (node instanceof LiteralNode) {
      return null;
    }
    // Resolve const variable references
    if (node instanceof VariableReferenceNode ref && !ref.hasPrefix() && ref.parts().size() == 1) {
      final var initializer = visible.get(ref.parts().get(0));
      if (initializer != null) {
        return evaluate(initializer);
      }
    }
    // !expr
    if (node instanceof UnaryExpressionNode unary && "!".equals(unary.operator())) {
      final var inner = evaluate(unary.operand());
      return inner != null ? !inner : null;
    }
    // binary: &&, ||, ==, !=, <, >, <=, >= on constant operands
    if (node instanceof BinaryExpressionNode binary) {
      final var operator = binary.operator();
      // Boolean operators
      if ("&&".equals(operator) || "||".equals(operator)) {
        final var left = evaluate(binary.left());
        final var right = evaluate(binary.right());
        if (left != null && right != null) {
          return "&&".equals(operator) ? left && right : left || right;
        }
        // Short-circuit: false && x = false, true || x = true
        if (left != null) {
          if ("&&".equals(operator) && !left) return false;
          if ("||".equals(operator) && left) return true;
        }
        return null;
      }
      // Comparison operators on literal numbers/strings
      final var left = literal(binary.left());
      final var right = literal(binary.right());
      if (left != null && right != null) {
        return comparison(operator, left, right);
      }
    }
    return null;
  }

  /** Extract a constant comparable value from a literal or const variable. */
  private Comparable<?> literal(final ASTNode node) {
    if (node instanceof LiteralNode lit) {
      return switch (lit) {
        case LiteralNode.IntLiteral i -> i.value();
        case LiteralNode.UintLiteral u -> u.value();
        case LiteralNode.FloatLiteral f -> f.value();
        case LiteralNode.StringLiteral s -> s.value();
        case LiteralNode.BoolLiteral b -> b.value();
      };
    }
    // Resolve const variable references
    if (node instanceof VariableReferenceNode ref && !ref.hasPrefix() && ref.parts().size() == 1) {
      final var initializer = visible.get(ref.parts().get(0));
      if (initializer != null) {
        return literal(initializer);
      }
    }
    return null;
  }

  private boolean number(final ASTNode node) {
    return node instanceof LiteralNode
        || node instanceof UnaryExpressionNode unary
            && "-".equals(unary.operator())
            && unary.operand() instanceof LiteralNode;
  }

  private Map<String, ASTNode> local(final List<ASTNode> body) {
    final var found = new HashMap<String, ASTNode>();
    for (final var node : body) {
      if (node instanceof VariableDeclarationNode variable
          && variable.isConstant()
          && variable.hasInitializer()
          && number(variable.initializer())) {
        found.put(variable.name(), variable.initializer());
      }
    }
    return found;
  }

  @SuppressWarnings("unchecked")
  private Boolean comparison(
      final String operator, final Comparable<?> left, final Comparable<?> right) {
    // Integral fast-path: compare as long to avoid precision loss above 2^53
    if (left instanceof Long a && right instanceof Long b) {
      final long x = a;
      final long y = b;
      return switch (operator) {
        case "==" -> x == y;
        case "!=" -> x != y;
        case "<" -> x < y;
        case ">" -> x > y;
        case "<=" -> x <= y;
        case ">=" -> x >= y;
        default -> null;
      };
    }
    // Mixed or floating-point numeric comparison via double
    if (left instanceof Number && right instanceof Number) {
      final var a = ((Number) left).doubleValue();
      final var b = ((Number) right).doubleValue();
      return switch (operator) {
        case "==" -> a == b;
        case "!=" -> a != b;
        case "<" -> a < b;
        case ">" -> a > b;
        case "<=" -> a <= b;
        case ">=" -> a >= b;
        default -> null;
      };
    }
    if (left.getClass().equals(right.getClass())) {
      @SuppressWarnings("rawtypes")
      final var cmp = ((Comparable) left).compareTo(right);
      return switch (operator) {
        case "==" -> cmp == 0;
        case "!=" -> cmp != 0;
        case "<" -> cmp < 0;
        case ">" -> cmp > 0;
        case "<=" -> cmp <= 0;
        case ">=" -> cmp >= 0;
        default -> null;
      };
    }
    return null;
  }

  private void self(final ASTNode node, final String name, final List<FunctionCallNode> calls) {
    if (node == null) return;
    new SelfReferenceCollector(name, calls).walk(node);
  }

  /**
   * Full-tree visitor that records self-calls and function-value references for the target function
   * {@code name}. Inherits recursion from {@link TraversingASTVisitor}; only the three nodes that
   * matter — variable reference, function call, variable declaration (for aliasing) — need custom
   * behaviour.
   */
  private final class SelfReferenceCollector extends TraversingASTVisitor<Void> {

    private final String name;
    private final List<FunctionCallNode> calls;
    private final Map<String, String> tracked = new HashMap<>();

    SelfReferenceCollector(final String name, final List<FunctionCallNode> calls) {
      this.name = name;
      this.calls = calls;
    }

    void walk(final ASTNode node) {
      node.accept(this);
    }

    @Override
    public Void visitVariableReference(final VariableReferenceNode reference) {
      if (!reference.hasPrefix()
          && reference.parts().size() == 1
          && name.equals(reference.parts().get(0))) {
        // The function is used as a value (HOF arg, stored in a collection,
        // etc.); synthesise a zero-arg call so the termination check still
        // observes the reference and flags the lack of decrease.
        calls.add(
            new FunctionCallNode(reference.line(), reference.column(), null, name, List.of()));
      }
      return null;
    }

    @Override
    public Void visitFunctionCall(final FunctionCallNode call) {
      final var target = call.hasPrefix() ? null : call.name();
      if (name.equals(target) && !registry.isClosure(call)
          || (target != null && name.equals(tracked.get(target)))) {
        calls.add(call);
      }
      return super.visitFunctionCall(call);
    }

    @Override
    public Void visitVariableDeclaration(final VariableDeclarationNode declaration) {
      if (declaration.hasInitializer()) {
        final var initializer = declaration.initializer();
        if (initializer instanceof VariableReferenceNode reference
            && !reference.hasPrefix()
            && reference.parts().size() == 1
            && name.equals(reference.parts().get(0))) {
          tracked.put(declaration.name(), name);
        }
      }
      return super.visitVariableDeclaration(declaration);
    }
  }

  private boolean isBuiltinWrapper(final String name, final FunctionDeclarationNode function) {
    // A builtin wrapper is: single return statement calling a builtin with the same name
    if (function.body().size() != 1) return false;
    final var only = function.body().get(0);
    ASTNode expression = null;
    if (only instanceof ReturnNode r && r.hasExpression()) {
      expression = r.expression();
    } else if (only instanceof ExpressionStatementNode e) {
      expression = e.expression();
    }
    if (expression instanceof FunctionCallNode call) {
      return call.name().equals(name) && BuiltinRegistry.isBuiltin(name);
    }
    return false;
  }

  private void error(final String message, final ASTNode node) {
    throw new SemanticException(message, node.line(), node.column());
  }
}
