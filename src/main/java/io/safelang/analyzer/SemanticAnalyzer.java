package io.safelang.analyzer;

import io.safelang.ModuleRegistry;
import io.safelang.ast.ASTNode;
import io.safelang.ast.ASTVisitor;
import io.safelang.ast.AssertNode;
import io.safelang.ast.AssignmentNode;
import io.safelang.ast.BinaryExpressionNode;
import io.safelang.ast.CaseBranchNode;
import io.safelang.ast.CaseExpressionNode;
import io.safelang.ast.DestructureNode;
import io.safelang.ast.DoExpressionNode;
import io.safelang.ast.EnumDeclarationNode;
import io.safelang.ast.EnumPatternNode;
import io.safelang.ast.EnumVariantNode;
import io.safelang.ast.ExpressionStatementNode;
import io.safelang.ast.FieldAccessNode;
import io.safelang.ast.FieldAssignmentNode;
import io.safelang.ast.FieldDeclarationNode;
import io.safelang.ast.ForStatementNode;
import io.safelang.ast.FunctionCallNode;
import io.safelang.ast.FunctionDeclarationNode;
import io.safelang.ast.IfExpressionNode;
import io.safelang.ast.ImportNode;
import io.safelang.ast.IndexAccessNode;
import io.safelang.ast.IndexAssignmentNode;
import io.safelang.ast.LambdaNode;
import io.safelang.ast.ListLiteralNode;
import io.safelang.ast.LiteralNode;
import io.safelang.ast.MapEntryNode;
import io.safelang.ast.MapLiteralNode;
import io.safelang.ast.ObjectCreationNode;
import io.safelang.ast.ParameterNode;
import io.safelang.ast.ProgramNode;
import io.safelang.ast.RangeNode;
import io.safelang.ast.ReturnNode;
import io.safelang.ast.SetLiteralNode;
import io.safelang.ast.StringInterpolationNode;
import io.safelang.ast.TraversingASTVisitor;
import io.safelang.ast.TupleLiteralNode;
import io.safelang.ast.TypeAliasNode;
import io.safelang.ast.TypeDeclarationNode;
import io.safelang.ast.TypeNode;
import io.safelang.ast.UnaryExpressionNode;
import io.safelang.ast.UniqueName;
import io.safelang.ast.VariableDeclarationNode;
import io.safelang.ast.VariableReferenceNode;
import io.safelang.ast.WhileStatementNode;
import io.safelang.runtime.BuiltinRegistry;
import io.safelang.runtime.SAFEValue;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

public class SemanticAnalyzer implements ASTVisitor<Void> {

  private static final Set<String> COLLECTIONS = Set.of("list", "map");

  private final Map<String, FunctionDeclarationNode> functions = new HashMap<>();
  private final Map<String, TypeDeclarationNode> types = new HashMap<>();
  private final Map<String, EnumDeclarationNode> enums = new HashMap<>();
  private final Map<String, TypeNode> aliases = new HashMap<>();
  private final Set<String> imported = new HashSet<>();
  private final Map<String, Set<String>> selective = new HashMap<>();
  private final Set<String> fullImports = new HashSet<>();
  private final Deque<TypeNode> subjects = new ArrayDeque<>();
  private final Map<String, String> typeModule = new HashMap<>();
  private final Map<String, String> variantModule = new HashMap<>();
  private final Set<String> usedModules = new HashSet<>();
  private final Map<ASTNode, TypeNode> cache = new IdentityHashMap<>();
  private final Map<CaseBranchNode, TypeNode> results = new IdentityHashMap<>();
  private final ModuleRegistry registry;
  private final List<String> warnings = new ArrayList<>();
  private final TypeResolver resolver;
  private final FunctionCycles cycles;
  private final Deque<Frame> frames = new ArrayDeque<>();
  private PurityChecker purity;
  private TypeEnvironment globals; // the system variables, which any other variable hides
  private Set<String> external = Set.of();
  private boolean module;
  private boolean strict;
  private Clause clause; // the contract clause that is analyzed, or null

  /** The scopes with the pattern variables of the guards that are analyzed. */
  private final Set<TypeEnvironment> guarded = new HashSet<>();

  public SemanticAnalyzer() {
    this(new ModuleRegistry());
  }

  public SemanticAnalyzer(final ModuleRegistry registry) {
    this.registry = registry;
    this.resolver = new TypeResolver(functions, types, enums, aliases, registry, cache);
    this.cycles = new FunctionCycles(types, enums, resolver);
    this.resolver.observe(
        (expected, actual, value, node) -> cycles.move(expected, actual, owner(), value, node));
    frames.push(new Frame(new TypeEnvironment(), null));
    this.resolver.setScope(scope());
  }

  /**
   * Walk a program's top-level statements and const initializer expressions for nondeterministic
   * builtin calls. Used by {@link io.safelang.SafeFrontend} to enforce strict mode on imported
   * module initialization code, which is otherwise invisible to the cross-module call walker —
   * module top-level work runs at import time, not via a function call from a strict main, so a
   * strict main importing a module with {@code const int t = std:time();} would silently execute
   * the impure call.
   *
   * <p>Function bodies inside the module are deliberately NOT checked here: stdlib modules
   * legitimately export wrappers around nondeterministic builtins (e.g. {@code file:read}), and the
   * cross-module call walker in {@link SemanticCallChecker} already rejects them at the call site
   * from a strict main. Only top-level work — which executes unconditionally during import — needs
   * the extra check.
   *
   * @throws SemanticException if any top-level expression transitively touches a {@code
   *     NONDETERMINISTIC} builtin
   */
  public static void checkTopLevelPurity(
      final ProgramNode program, final String moduleName, final ModuleRegistry registry) {
    final var purity = new PurityChecker(program, registry);
    for (final var declaration : program.declarations()) {
      if (declaration instanceof VariableDeclarationNode variable && variable.hasInitializer()) {
        final var cause = purity.cause(variable.initializer(), moduleName);
        if (cause != null) {
          final var subject = "Constant '" + variable.name() + "'";
          throw new SemanticException(refusal(subject, cause), variable.line(), variable.column());
        }
      }
    }
    final var causes = purity.causes(program, moduleName);
    for (int i = 0; i < causes.size(); i++) {
      final var statement = program.statements().get(i);
      final var cause = causes.get(i);
      if (cause != null) {
        throw new SemanticException(
            refusal("Top-level code", cause), statement.line(), statement.column());
      }
    }
  }

  private static String refusal(final String subject, final PurityChecker.Cause cause) {
    final var path = cause.user() == null ? "" : " through '" + cause.user() + "'";
    return subject + " is not allowed in strict mode: it uses '" + cause.name() + "'" + path;
  }

  /** Reject the use of a nondeterministic function in strict mode. */
  private void deterministic(
      final FunctionDeclarationNode function, final String module, final ASTNode node) {
    final var cause = strict ? purity.cause(function, module) : null;
    if (cause == null) return;
    final var name = module == null ? function.name() : module + ":" + function.name();
    final var own = name.equals(cause.user());
    error(
        refusal(
            "Function '" + name + "'", own ? new PurityChecker.Cause(cause.name(), null) : cause),
        node);
  }

  private TypeEnvironment scope() {
    return frames.peek().scope;
  }

  private FunctionDeclarationNode current() {
    return frames.peek().current;
  }

  /** The function whose {@code decreases} clause covers this code, or null if there is none. */
  private FunctionDeclarationNode owner() {
    return frames.peek().lambda ? null : current();
  }

  private void nested() {
    final var child = frames.peek().scope.child();
    final var frame = new Frame(child, frames.peek().current);
    frame.lambda = frames.peek().lambda;
    frames.push(frame);
    resolver.setScope(child);
  }

  private void unnest() {
    frames.pop();
    resolver.setScope(frames.peek().scope);
  }

  private void enter() {
    final var child = frames.peek().scope.child();
    frames.push(new Frame(child, null));
    resolver.setScope(child);
  }

  private void leave() {
    frames.pop();
    resolver.setScope(frames.peek().scope);
  }

  private SemanticImportProcessor importProcessor() {
    return new SemanticImportProcessor(
        registry,
        enums,
        types,
        aliases,
        imported,
        selective,
        fullImports,
        typeModule,
        new SemanticImportHooks() {
          @Override
          public void error(final String message, final ASTNode node) {
            SemanticAnalyzer.this.error(message, node);
          }

          @Override
          public void conflict(
              final EnumDeclarationNode declaration, final String module, final ASTNode node) {
            conflicts(declaration, module, node);
          }
        });
  }

  private SemanticAssignmentChecker assignmentChecker() {
    return new SemanticAssignmentChecker(
        resolver,
        types,
        typeModule,
        external,
        new SemanticAssignmentHooks() {
          @Override
          public TypeEnvironment scope() {
            return SemanticAnalyzer.this.scope();
          }

          @Override
          public boolean module() {
            return module;
          }

          @Override
          public void analyze(final ASTNode node) {
            node.accept(SemanticAnalyzer.this);
          }

          @Override
          public void error(final String message, final ASTNode node) {
            SemanticAnalyzer.this.error(message, node);
          }
        });
  }

  private SemanticCallChecker callChecker() {
    return new SemanticCallChecker(
        resolver,
        registry,
        functions,
        selective,
        new SemanticCallHooks() {
          @Override
          public FunctionDeclarationNode current() {
            return SemanticAnalyzer.this.current();
          }

          @Override
          public void analyze(final ASTNode node) {
            node.accept(SemanticAnalyzer.this);
          }

          @Override
          public void error(final String message, final ASTNode node) {
            SemanticAnalyzer.this.error(message, node);
          }

          @Override
          public void use(final String name) {
            usedModules.add(name);
          }

          @Override
          public TypeEnvironment scope() {
            return SemanticAnalyzer.this.scope();
          }

          @Override
          public boolean module() {
            return module;
          }

          @Override
          public boolean strict() {
            return strict;
          }

          @Override
          public void deterministic(
              final FunctionDeclarationNode function, final String module, final ASTNode node) {
            SemanticAnalyzer.this.deterministic(function, module, node);
          }

          @Override
          public void open() {
            frames.peek().opens++;
          }

          @Override
          public void close() {
            frames.peek().closes++;
          }
        });
  }

  public void analyze(final ProgramNode program) {
    analyze(program, false, Set.of());
  }

  public void analyze(final ProgramNode program, final boolean strict) {
    analyze(program, strict, Set.of());
  }

  public void analyze(final ProgramNode program, final boolean strict, final Set<String> external) {
    // The purity check follows calls into functions that come later in the program, so what every
    // call runs must be known first.
    if (strict) new SemanticAnalyzer(registry).analyze(program, false, external);
    this.strict = strict;
    this.external = external != null ? external : Set.of();
    // Reset mutable state so the analyzer can be reused across programs
    functions.clear();
    types.clear();
    enums.clear();
    aliases.clear();
    imported.clear();
    selective.clear();
    typeModule.clear();
    variantModule.clear();
    usedModules.clear();
    cache.clear();
    results.clear();
    warnings.clear();
    frames.clear();
    guarded.clear();
    globals = new TypeEnvironment();
    frames.push(new Frame(globals.child(), null));
    resolver.setScope(scope());
    module = false;
    program.accept(this);
  }

  public List<String> warnings() {
    return Collections.unmodifiableList(warnings);
  }

  @Override
  public Void visitProgram(final ProgramNode node) {
    module = "module".equals(node.header());

    // Register system globals so they are available for type checking
    final var integer = new TypeNode(0, 0, "int");
    final var text = new TypeNode(0, 0, "string");
    for (final var entry : BuiltinRegistry.variables().entrySet()) {
      final var type = entry.getValue().isString() ? text : integer;
      globals.define(entry.getKey(), type, true);
    }

    // Process imports first to register exported enums and types
    for (final var imp : node.imports()) {
      imp.accept(this);
    }

    for (final var declaration : node.declarations()) {
      switch (declaration) {
        case TypeDeclarationNode type -> {
          if (types.containsKey(type.name()) && !imported.contains(type.name())) {
            error("Duplicate type declaration: " + type.name(), type);
          }
          types.put(type.name(), type);
        }
        case EnumDeclarationNode enumeration -> {
          if (enums.containsKey(enumeration.name()) && !imported.contains(enumeration.name())) {
            error("Duplicate enum declaration: " + enumeration.name(), enumeration);
          }
          enums.put(enumeration.name(), enumeration);
        }
        case TypeAliasNode alias -> alias(alias);
        default -> {}
      }
    }

    for (final var declaration : node.declarations()) {
      if (declaration instanceof TypeAliasNode alias) endless(alias);
    }

    for (final var type : node.types()) known(type, node);

    for (final var declaration : node.declarations()) {
      if (declaration instanceof TypeDeclarationNode type
          && contains(type, type.name(), new HashSet<>())) {
        error("Type '" + type.name() + "' contains itself, so it cannot have a value", type);
      }
    }

    // Check for duplicate enum variant names across locally declared enums
    // (imported enums from modules may share variant names like Ok/Err)
    // Modules are allowed to have shared variant names across different enums
    // since they are always accessed via qualified syntax (e.g., OpenResult.Ok)
    if (!module) {
      final var variants = new HashMap<String, String>();
      for (final var entry : enums.entrySet()) {
        if (imported.contains(entry.getKey())) continue;
        for (final var variant : entry.getValue().variants()) {
          final var previous = variants.put(variant.name(), entry.getKey());
          if (previous != null) {
            error(
                "Duplicate enum variant name '"
                    + variant.name()
                    + "' found in enums '"
                    + previous
                    + "' and '"
                    + entry.getKey()
                    + "'",
                entry.getValue());
          }
        }
      }
    }

    for (final var declaration : node.declarations()) {
      if (declaration instanceof FunctionDeclarationNode function) {
        if (functions.containsKey(function.name()) && !imported.contains(function.name())) {
          error("Duplicate function declaration: " + function.name(), function);
        }
        functions.put(function.name(), function);
      }
    }
    purity = new PurityChecker(node, registry);

    for (final var declaration : node.declarations()) {
      declaration.accept(this);
    }

    for (final var entry : new ConstantOrder(node.declarations(), registry).early().entrySet()) {
      final var name = entry.getKey().name();
      final var later = entry.getValue();
      error(
          name.equals(later)
              ? "Constant '" + name + "' needs its own value"
              : "Constant '"
                  + name
                  + "' needs the value of constant '"
                  + later
                  + "', which is not calculated yet. Declare '"
                  + later
                  + "' first",
          entry.getKey());
    }

    for (final var statement : node.statements()) {
      statement.accept(this);
    }

    final var nodes = new ArrayList<ASTNode>();
    nodes.addAll(node.declarations());
    nodes.addAll(node.statements());
    final var checker = new TerminationChecker(registry, functions, enums, module, nodes);
    checker.check();

    // Warn about unused imports (skip modules that provide builtins or types)
    if (!module) {
      final var builtins = Set.of("io", "std");
      for (final var imp : node.imports()) {
        final var name = imp.module();
        if (!usedModules.contains(name) && !builtins.contains(name) && !imported.contains(name)) {
          // Check if any enum/type from this module is registered locally, or an alias, whose uses
          // the parser has replaced
          var typesUsed = !registry.aliases(name).isEmpty();
          for (final var entry : typeModule.entrySet()) {
            if (name.equals(entry.getValue())) {
              typesUsed = true;
              break;
            }
          }
          if (!typesUsed) {
            warnings.add("Unused import: " + name);
          }
        }
      }
    }

    return null;
  }

  @Override
  public Void visitTypeAlias(final TypeAliasNode node) {
    // Already registered during declaration scanning
    return null;
  }

  /** True if each value of {@code type} needs a value of the struct {@code name}. */
  private boolean contains(
      final TypeDeclarationNode type, final String name, final Set<String> seen) {
    for (final var field : type.fields()) {
      final var parts = field.type().isTuple() ? field.type().parameters() : List.of(field.type());
      for (final var part : parts) {
        if (name.equals(part.name())) return true;
        final var struct = types.get(part.name());
        if (struct != null && seen.add(part.name()) && contains(struct, name, seen)) return true;
      }
    }
    return false;
  }

  /** Rejects a type that {@code program} names but cannot see. */
  private void known(final TypeNode type, final ProgramNode program) {
    arguments(type);
    final var name = type.name();
    if (!type.isQualified()) {
      if (!COLLECTIONS.contains(name)
          && !types.containsKey(name)
          && !enums.containsKey(name)
          && !aliases.containsKey(name)) {
        error("Unknown type: " + name, type);
      }
      return;
    }
    final var owner = type.parts().getFirst();
    if (program.imports().stream().noneMatch(node -> node.module().equals(owner))) {
      error("Unknown type: " + name + ". Module '" + owner + "' is not imported", type);
    }
    final var last = name.substring(owner.length() + 1);
    if (!registry.types(owner).containsKey(last)
        && !registry.enums(owner).containsKey(last)
        && !registry.aliases(owner).containsKey(last)) {
      error("Module '" + owner + "' has no public type '" + last + "'", type);
    }
  }

  /** Rejects a type with another number of type parameters than its declaration has. */
  private void arguments(final TypeNode type) {
    final var name = type.name().substring(type.name().lastIndexOf('.') + 1);
    final var struct = types.get(name);
    final var enumeration = enums.get(name);
    if (type.parameters().isEmpty() || struct == null && enumeration == null) return;
    final var expected =
        struct != null ? struct.parameters().size() : enumeration.parameters().size();
    if (type.parameters().size() != expected) {
      error(
          "Type '"
              + type.name()
              + "' has "
              + expected
              + " type parameter(s) but got "
              + type.parameters().size(),
          type);
    }
  }

  private void alias(final TypeAliasNode node) {
    if (aliases.containsKey(node.name())) {
      error("Duplicate type alias: " + node.name(), node);
      return;
    }
    aliases.put(node.name(), node.target());
    // Post-registration cycle check: walk the chain from the new alias
    final var seen = new HashSet<String>();
    seen.add(node.name());
    var check = node.target();
    while (check != null && aliases.containsKey(check.name()) && !check.isParameterized()) {
      if (!seen.add(check.name())) {
        aliases.remove(node.name());
        error("Cyclic type alias: " + node.name(), node);
        return;
      }
      check = aliases.get(check.name());
    }
  }

  /** Rejects an alias that contains itself through a function, such as {@code type F = fn(F)}. */
  private void endless(final TypeAliasNode node) {
    if (endless(node.target(), node.name(), false, new HashSet<>())) {
      error("Cyclic type alias: " + node.name(), node);
    }
  }

  private boolean endless(
      final TypeNode type, final String name, final boolean crossed, final Set<String> seen) {
    if (crossed && name.equals(type.name())) return true;
    final var target = aliases.get(type.name());
    if (target != null && seen.add(type.name() + crossed)) {
      if (endless(target, name, crossed, seen)) return true;
    }
    final var parts = type.isUnion() ? type.members() : type.parameters();
    return parts.stream().anyMatch(part -> endless(part, name, crossed || type.isFunction(), seen));
  }

  @Override
  public Void visitTypeDeclaration(final TypeDeclarationNode node) {
    return null;
  }

  @Override
  public Void visitFieldDeclaration(final FieldDeclarationNode node) {
    return null;
  }

  @Override
  public Void visitEnumDeclaration(final EnumDeclarationNode node) {
    return null;
  }

  @Override
  public Void visitEnumVariant(final EnumVariantNode node) {
    return null;
  }

  @Override
  public Void visitFunctionDeclaration(final FunctionDeclarationNode node) {
    enter();
    frames.peek().current = node;
    try {
      var seenDefault = false;
      for (final var parameter : node.parameters()) {
        if (parameter.hasDefault()) {
          seenDefault = true;
          resolver.expect(parameter.type(), parameter.initial());
          parameter.initial().accept(this);
          final var resolved = resolver.resolve(parameter.initial());
          if (!resolver.accepts(parameter.type(), resolved, parameter.initial(), parameter)) {
            error(
                "Default value type mismatch for parameter '"
                    + parameter.name()
                    + "': expected "
                    + parameter.type().fullName()
                    + " but got "
                    + resolved.fullName(),
                parameter);
          }
        } else if (seenDefault) {
          error(
              "Required parameter '"
                  + parameter.name()
                  + "' cannot follow a parameter with a default value",
              parameter);
        }
        scope().define(parameter.name(), parameter.type(), parameter.isConst());
      }

      // The clauses are analyzed before the body, because they do not see its variables.
      if (node.hasRequires()) {
        clause("requires", node.requires());
        final var resolved = resolver.resolve(node.requires());
        if (resolved != null && !"boolean".equals(resolved.name())) {
          error("Requires contract must be boolean, got " + resolved.fullName(), node);
        }
      }

      if (node.hasEnsures()) {
        nested();
        scope().define("result", node.returns(), false);
        clause("ensures", node.ensures());
        final var resolved = resolver.resolve(node.ensures());
        if (resolved != null && !"boolean".equals(resolved.name())) {
          error("Ensures contract must be boolean, got " + resolved.fullName(), node);
        }
        unnest();
      }

      if (node.hasDecreases()) {
        clause("decreases", node.decreases());
        final var resolved = resolver.resolve(node.decreases());
        if (resolved != null && !"int".equals(resolved.name()) && !"uint".equals(resolved.name())) {
          error(
              "Decreases expression must be of type int or uint, got " + resolved.fullName(), node);
        }
      }

      for (int i = 0; i < node.body().size(); i++) {
        final var statement = node.body().get(i);
        if (i > 0 && node.body().get(i - 1) instanceof ReturnNode) {
          error("Unreachable code after return in function '" + node.name() + "'", statement);
        }
        statement.accept(this);
      }

      // Check return path completeness for non-void functions
      if (node.returns() != null && !"void".equals(node.returns().name())) {
        if (!returns(node.body())) {
          error("Function '" + node.name() + "' may not return a value on all paths", node);
        }
      }

      // Warn about unused variables in this function scope
      for (final var unused : scope().unused()) {
        if (!unused.startsWith("_") && !"result".equals(unused)) {
          warnings.add("Unused variable '" + unused + "' in function '" + node.name() + "'");
        }
      }

      // Warn about potential resource leaks
      if (frames.peek().opens > frames.peek().closes) {
        warnings.add(
            "Potential resource leak in function '"
                + node.name()
                + "': "
                + frames.peek().opens
                + " open(s) but only "
                + frames.peek().closes
                + " close(s)");
      }
    } finally {
      leave();
    }
    return null;
  }

  @Override
  public Void visitParameter(final ParameterNode node) {
    return null;
  }

  @Override
  public Void visitVariableDeclaration(final VariableDeclarationNode node) {
    final var declared = node.type();

    if (node.hasInitializer()) {
      resolver.expect(declared, node.initializer());
      node.initializer().accept(this);
      final var resolved = resolver.resolve(node.initializer());
      if (declared != null && !resolver.accepts(declared, resolved, node.initializer(), node)) {
        error(
            "Type mismatch: expected " + declared.fullName() + " but got " + resolved.fullName(),
            node);
      }
      resolver.validateStructural(declared, node.initializer());
    }

    // Reject mutable map key types in type annotations
    if (declared != null && "map".equals(declared.name()) && !declared.parameters().isEmpty()) {
      final var key = declared.parameters().get(0);
      final var resolved = resolver.resolveAlias(key).name();
      if ("list".equals(resolved)
          || "map".equals(resolved)
          || "set".equals(resolved)
          || "tuple".equals(resolved)
          || types.containsKey(resolved)) {
        error("Mutable type '" + key.fullName() + "' cannot be used as a map key", node);
      }
    }

    // Reject mutable set element types in type annotations
    if (declared != null && "set".equals(declared.name()) && !declared.parameters().isEmpty()) {
      final var element = declared.parameters().get(0);
      final var resolved = resolver.resolveAlias(element).name();
      if ("list".equals(resolved)
          || "map".equals(resolved)
          || "set".equals(resolved)
          || "tuple".equals(resolved)
          || types.containsKey(resolved)) {
        error("Mutable type '" + element.fullName() + "' cannot be used as a set element", node);
      }
    }

    scope().define(node.name(), declared, node.isConstant());
    return null;
  }

  @Override
  public Void visitDestructure(final DestructureNode node) {
    node.initializer().accept(this);
    final var resolved = resolver.resolve(node.initializer());
    if (node.type() != null) {
      if (!"tuple".equals(node.type().name()) || !node.type().isTuple()) {
        error("Destructuring requires a tuple type", node);
      } else if (node.type().parameters().size() != node.names().size()) {
        error(
            "Destructuring arity mismatch: type has "
                + node.type().parameters().size()
                + " element(s) but got "
                + node.names().size()
                + " name(s)",
            node);
      }
    }
    if (node.type() != null && node.type().isTuple()) {
      for (int i = 0; i < node.names().size() && i < node.type().parameters().size(); i++) {
        scope().define(node.names().get(i), node.type().parameters().get(i), node.isConstant());
      }
    } else if (resolved != null && "tuple".equals(resolved.name()) && resolved.isTuple()) {
      for (int i = 0; i < node.names().size() && i < resolved.parameters().size(); i++) {
        scope().define(node.names().get(i), resolved.parameters().get(i), node.isConstant());
      }
    } else {
      warnings.add(
          "Cannot infer tuple element types for destructuring; consider adding a type annotation");
      for (final var name : node.names()) {
        scope().define(name, null, node.isConstant());
      }
    }
    return null;
  }

  private void clause(final String name, final ASTNode node) {
    clause = new Clause(name, scope());
    try {
      node.accept(this);
    } finally {
      clause = null;
    }
  }

  /**
   * Rejects a write in a clause to a variable that the clause does not declare itself, and one in a
   * guard to a variable of its pattern.
   */
  private void change(final String name, final ASTNode node) {
    final var owner = scope().owner(name);
    if (owner != null && guarded.contains(owner)) {
      error(
          "A guard cannot change '" + name + "'. Guards only check the values of a pattern", node);
    }
    if (clause == null) return;
    if (owner == null ? !external.contains(name) : clause.scope().owner(name) != owner) return;
    error(
        "A '"
            + clause.name()
            + "' clause cannot change '"
            + name
            + "'. Contracts only check values",
        node);
  }

  @Override
  public Void visitAssignment(final AssignmentNode node) {
    change(node.parts().getFirst(), node);
    assignmentChecker().check(node);
    return null;
  }

  @Override
  public Void visitIndexAssignment(final IndexAssignmentNode node) {
    if (node.container() instanceof VariableReferenceNode reference) {
      change(reference.parts().getFirst(), node);
    }
    assignmentChecker().check(node);
    return null;
  }

  @Override
  public Void visitForStatement(final ForStatementNode node) {
    node.iterable().accept(this);
    final var iterable = resolver.resolve(node.iterable());
    TypeNode element = null;
    if (iterable != null) {
      if ("list".equals(iterable.name())) {
        if (!iterable.parameters().isEmpty()) {
          element = iterable.parameters().get(0);
        }
      } else if ("string".equals(iterable.name())) {
        element = resolver.simple(node.line(), node.column(), "string");
      } else if ("set".equals(iterable.name())) {
        if (!iterable.parameters().isEmpty()) {
          element = iterable.parameters().get(0);
        }
      } else if ("map".equals(iterable.name())) {
        if (!iterable.parameters().isEmpty()) {
          element = iterable.parameters().get(0);
        }
      } else {
        error(
            "For loop requires a list, string, set, or map iterable, got " + iterable.fullName(),
            node);
      }
    }
    nested();
    try {
      scope().define(node.variable(), element, false);
      scope().markUsed(node.variable()); // Loop variables are always used
      for (final var statement : node.body()) {
        statement.accept(this);
      }
    } finally {
      unnest();
    }
    return null;
  }

  @Override
  public Void visitWhileStatement(final WhileStatementNode node) {
    node.condition().accept(this);
    final var condition = resolver.resolve(node.condition());
    if (condition != null && !"boolean".equals(condition.name())) {
      error("While condition must be boolean, got " + condition.fullName(), node);
    }
    node.bound().accept(this);
    final var bound = resolver.resolve(node.bound());
    if (bound != null && !"int".equals(bound.name()) && !"uint".equals(bound.name())) {
      error("While bound must be int or uint, got " + bound.fullName(), node);
    }
    // Reject an out-of-range literal bound at compile time so every backend (including the AOT C/
    // JVM/WASM artifacts, which lack the interpreter/VM runtime cap) rejects it uniformly.
    if (node.bound() instanceof io.safelang.ast.LiteralNode.IntLiteral literal
        && literal.value() > io.safelang.runtime.SAFEValue.MAX_WHILE_BOUND) {
      error(
          "While loop bound "
              + literal.value()
              + " exceeds the maximum of "
              + io.safelang.runtime.SAFEValue.MAX_WHILE_BOUND,
          node);
    }
    // Collect variables referenced anywhere in the bound expression, then check that none of
    // them are assigned inside the loop body — the bound is evaluated once, so mutating an input
    // would silently change the termination guarantee.
    final var bounded = new HashSet<String>();
    node.bound().accept(new BoundCollector(bounded));
    final var checker = new BoundMutationChecker(bounded, node);
    for (final var statement : node.body()) {
      statement.accept(checker);
    }
    nested();
    try {
      for (final var statement : node.body()) {
        statement.accept(this);
      }
    } finally {
      unnest();
    }
    return null;
  }

  private SemanticObjectValidator objectValidator() {
    return new SemanticObjectValidator(resolver, types, typeModule, this::error);
  }

  private SemanticBinaryChecker binaryChecker() {
    return new SemanticBinaryChecker(resolver, this::error);
  }

  /**
   * Collects every unqualified, single-part variable name referenced anywhere in a {@code while}
   * bound expression. By extending {@link TraversingASTVisitor} it descends into every expression
   * form (if/case/do/lambda, list/map/set literals, interpolation) automatically — a hand-rolled
   * switch silently skipped the newer forms.
   */
  private static final class BoundCollector extends TraversingASTVisitor<Void> {
    private final Set<String> names;

    BoundCollector(final Set<String> names) {
      this.names = names;
    }

    @Override
    public Void visitVariableReference(final VariableReferenceNode node) {
      if (!node.hasPrefix() && node.parts().size() == 1) {
        names.add(node.parts().get(0));
      }
      return null;
    }
  }

  /**
   * Flags any assignment, index assignment, or destructuring inside a {@code while} body whose
   * target is a name used in the bound. Traversal of every other node (including nested loops and
   * the bodies of if/case/do expressions) comes from {@link TraversingASTVisitor}.
   */
  private final class BoundMutationChecker extends TraversingASTVisitor<Void> {
    private final Set<String> bounded;
    private final ASTNode origin;

    BoundMutationChecker(final Set<String> bounded, final ASTNode origin) {
      this.bounded = bounded;
      this.origin = origin;
    }

    private void check(final String name) {
      if (bounded.contains(name)) {
        error(
            "Cannot assign to '"
                + name
                + "' inside while loop — it is used in the bound expression",
            origin);
      }
    }

    @Override
    public Void visitAssignment(final AssignmentNode node) {
      check(node.parts().get(0));
      return super.visitAssignment(node);
    }

    @Override
    public Void visitIndexAssignment(final IndexAssignmentNode node) {
      if (node.container() instanceof VariableReferenceNode reference) {
        check(reference.parts().get(0));
      }
      return super.visitIndexAssignment(node);
    }

    @Override
    public Void visitDestructure(final DestructureNode node) {
      for (final var name : node.names()) {
        check(name);
      }
      return super.visitDestructure(node);
    }
  }

  @Override
  public Void visitReturn(final ReturnNode node) {
    if (current() == null) {
      return null;
    }
    final var expected = current().returns();
    if (node.hasExpression()) {
      resolver.expect(expected, node.expression());
      node.expression().accept(this);
      if (expected != null && "void".equals(expected.name())) {
        error("Cannot return a value from void function '" + current().name() + "'", node);
        return null;
      }
      if (expected != null) {
        final var resolved = resolver.resolve(node.expression());
        if (!resolver.accepts(expected, resolved, node.expression(), node)) {
          error(
              "Return type mismatch: expected "
                  + expected.fullName()
                  + " but got "
                  + resolved.fullName(),
              node);
        }
      }
    } else {
      if (expected != null && !"void".equals(expected.name())) {
        error(
            "Missing return value: function '"
                + current().name()
                + "' expects "
                + expected.fullName(),
            node);
      }
    }
    return null;
  }

  /** The expressions whose value nothing uses, compared by identity. */
  private final Set<ASTNode> unused = Collections.newSetFromMap(new IdentityHashMap<>());

  /** Note that nothing uses the value of {@code node}, and so of the parts that can become it. */
  private void discard(final ASTNode node) {
    if (node == null) return;
    unused.add(node);
    switch (node) {
      case IfExpressionNode choice -> {
        discard(choice.then());
        discard(choice.otherwise());
      }
      case CaseExpressionNode choice -> {
        choice.branches().forEach(branch -> discard(branch.result()));
        discard(choice.fallback());
      }
      case DoExpressionNode block -> discard(block.expression());
      default -> {}
    }
  }

  @Override
  public Void visitExpressionStatement(final ExpressionStatementNode node) {
    discard(node.expression());
    node.expression().accept(this);
    return null;
  }

  @Override
  public Void visitAssert(final AssertNode node) {
    node.condition().accept(this);
    final var resolved = resolver.resolve(node.condition());
    if (resolved != null && !"boolean".equals(resolved.name())) {
      error("Assert condition must be boolean, got " + resolved.fullName(), node);
    }
    if (node.hasMessage()) {
      node.message().accept(this);
    }
    return null;
  }

  @Override
  public Void visitFunctionCall(final FunctionCallNode node) {
    callChecker().check(node);
    return null;
  }

  @Override
  public Void visitObjectCreation(final ObjectCreationNode node) {
    final var declaration = types.get(node.type());
    for (final var field : node.fields()) {
      final var target =
          declaration == null ? null : resolver.findField(declaration, field.field());
      if (target != null) resolver.expect(target.type(), field.value());
      field.accept(this);
    }
    objectValidator().validate(node, module);
    return null;
  }

  // Field name validation, type checking, and access control are handled by visitObjectCreation,
  // which iterates all fields with full struct type context. FieldAssignmentNode only appears
  // inside ObjectCreationNode per the grammar, so this visitor only needs to analyze the value
  // sub-expression for scope and type resolution within the value itself.
  @Override
  public Void visitFieldAssignment(final FieldAssignmentNode node) {
    node.value().accept(this);
    return null;
  }

  @Override
  public Void visitBinaryExpression(final BinaryExpressionNode node) {
    final var operator = node.operator();
    if ("==".equals(operator) || "!=".equals(operator)) {
      resolver.expect(resolver.resolve(node.left()), node.right());
      resolver.expect(resolver.resolve(node.right()), node.left());
    }
    node.left().accept(this);
    node.right().accept(this);

    final var left = resolver.resolve(node.left());
    final var right = resolver.resolve(node.right());

    if (left != null && right != null) {
      final boolean leftInferred = "?".equals(left.name()) || left.isVariable();
      final boolean rightInferred = "?".equals(right.name()) || right.isVariable();
      binaryChecker().check(node, operator, left, right, leftInferred, rightInferred);
    }

    return null;
  }

  @Override
  public Void visitUnaryExpression(final UnaryExpressionNode node) {
    node.operand().accept(this);
    if ("~".equals(node.operator())) {
      final var resolved = resolver.resolve(node.operand());
      if (resolved != null && !resolver.isIntegral(resolved)) {
        error("Operator '~' requires int or uint operand, got " + resolved.fullName(), node);
      }
    }
    return null;
  }

  @Override
  public Void visitIfExpression(final IfExpressionNode node) {
    node.condition().accept(this);
    final var condition = resolver.resolve(node.condition());
    if (condition != null && !"boolean".equals(condition.name())) {
      error("If condition must be boolean, got " + condition.fullName(), node);
    }
    node.then().accept(this);
    if (node.hasOtherwise()) {
      node.otherwise().accept(this);
      joined(List.of(node.then(), node.otherwise()));
    }
    return null;
  }

  @Override
  public Void visitCaseExpression(final CaseExpressionNode node) {
    node.subject().accept(this);
    final var subjectType = resolver.resolve(node.subject());
    final var known = subjectType != null && enums.containsKey(subjectType.name());
    subjects.push(known ? subjectType : new TypeNode(node.line(), node.column(), ""));
    try {
      for (final var branch : node.branches()) {
        branch.accept(this);
      }
    } finally {
      subjects.pop();
    }
    if (node.hasFallback()) {
      node.fallback().accept(this);
    }
    if (!node.branches().isEmpty()) {
      final var first = results.get(node.branches().getFirst());
      for (final var branch : node.branches()) {
        cycles.move(first, results.get(branch), owner(), branch.result(), branch);
      }
      if (node.hasFallback()) {
        final var fallback = resolver.resolve(node.fallback());
        cycles.move(first, fallback, owner(), node.fallback(), node);
      }
    }

    if (!unused.contains(node)
        && !node.hasFallback()
        && node.branches().stream().allMatch(b -> !b.isWildcard() || b.hasGuard())) {
      final var type = resolver.resolve(node);
      if (type == null || !"void".equals(type.name())) registry.record(node);
    }

    // Exhaustiveness checking for enum subjects
    final var subject = resolver.resolve(node.subject());
    if (subject != null && enums.containsKey(subject.name())) {
      final var declaration = enums.get(subject.name());
      final var all = new HashSet<String>();
      for (final var variant : declaration.variants()) {
        all.add(variant.name());
      }
      final var covered = new HashSet<String>();
      var wildcard = node.hasFallback();
      for (final var branch : node.branches()) {
        if (branch.isWildcard()) {
          wildcard = true;
        } else if (!branch.hasGuard() && branch.pattern() instanceof EnumPatternNode pattern) {
          covered.add(pattern.variant());
        }
      }
      if (!wildcard) {
        final var missing = new HashSet<>(all);
        missing.removeAll(covered);
        if (!missing.isEmpty()) {
          warnings.add(
              "Non-exhaustive case expression at line "
                  + node.line()
                  + ": missing variant(s) "
                  + missing);
        }
      }
    }

    return null;
  }

  @Override
  public Void visitCaseBranch(final CaseBranchNode node) {
    if (node.pattern() instanceof EnumPatternNode pattern) {
      final var subject = subjects.peek();
      final var caseEnum = subject.name();
      final var enumeration =
          caseEnum.isEmpty() ? resolver.owner(pattern.variant()) : enums.get(caseEnum);
      if (enumeration != null) registry.record(pattern, enumeration);
      final var variant =
          caseEnum.isEmpty()
              ? resolver.findVariant(pattern.variant())
              : resolver.findVariant(caseEnum, pattern.variant());
      if (variant == null) {
        error("Unknown enum variant: " + pattern.variant(), node);
      } else if (pattern.hasBindings() && variant.fields().size() != pattern.bindings().size()) {
        error(
            "Enum variant '"
                + pattern.variant()
                + "' expects "
                + variant.fields().size()
                + " binding(s) but got "
                + pattern.bindings().size(),
            node);
      }
      nested();
      try {
        final var fields = resolver.fields(enumeration, variant, subject);
        final var owned = caseEnum.isEmpty() ? resolver.findEnumType(pattern.variant()) : subject;
        for (int i = 0; i < pattern.bindings().size(); i++) {
          final var binding = pattern.bindings().get(i);
          final var type = i < fields.size() ? fields.get(i) : null;
          scope().bind(binding, type, type != null ? variant.fields().get(i) : null);
          cycles.read(owned, type, owner(), node);
          if (type != null) cycles.move(type, variant.fields().get(i), owner(), null, node);
        }
        if (node.hasGuard()) {
          guarded.add(scope());
          node.guard().accept(this);
          guarded.remove(scope());
          final var resolved = resolver.resolve(node.guard());
          if (resolved != null && !"boolean".equals(resolved.name())) {
            error("Guard condition must be boolean, got " + resolved.fullName(), node);
          }
        }
        node.result().accept(this);
        results.put(node, resolver.resolve(node.result()));
      } finally {
        unnest();
      }
    } else {
      if (node.hasGuard()) {
        node.guard().accept(this);
        final var resolved = resolver.resolve(node.guard());
        if (resolved != null && !"boolean".equals(resolved.name())) {
          error("Guard condition must be boolean, got " + resolved.fullName(), node);
        }
      }
      node.result().accept(this);
      results.put(node, resolver.resolve(node.result()));
    }
    return null;
  }

  /**
   * True when {@code module} declares a constant named {@code member} that is not {@code public}.
   * Qualified access to such a constant is rejected — the registry's export maps already hide it
   * from cross-module function/type/enum resolution, so this closes the same gap for constants.
   */
  /** Check the use of a function of a module as a value. */
  private void function(final VariableReferenceNode node, final String name) {
    final var prefix = node.prefix();
    final var function = registry.function(prefix, name);
    final var builtin =
        BuiltinRegistry.isBuiltin(name) && prefix.equals(BuiltinRegistry.module(name));
    if (function == null) {
      final var hidden =
          registry.program(prefix).declarations().stream()
              .anyMatch(
                  declaration ->
                      declaration instanceof FunctionDeclarationNode candidate
                          && candidate.name().equals(name));
      if (hidden) {
        error("Cannot access private function '" + name + "' in module '" + prefix + "'", node);
      } else if (builtin) {
        error(
            "Built-in '" + prefix + ":" + name + "' cannot be used as a value. Use a lambda", node);
      } else if (!declares(registry.program(prefix), name)) {
        error("Undefined variable '" + name + "' in module '" + prefix + "'", node);
      }
      return;
    }
    deterministic(function, prefix, node);
  }

  /** Record that {@code node} is the value {@code name} of {@code enumeration}, if it is one. */
  private void unit(
      final VariableReferenceNode node, final String name, final EnumDeclarationNode enumeration) {
    if (enumeration != null && !resolver.findVariant(enumeration, name).hasFields()) {
      registry.record(node, enumeration);
    }
  }

  /** True if a module has a variable or an enum variant called {@code name}. */
  private static boolean declares(final ProgramNode program, final String name) {
    return Stream.concat(program.declarations().stream(), program.statements().stream())
        .anyMatch(
            node ->
                switch (node) {
                  case VariableDeclarationNode variable -> variable.name().equals(name);
                  case EnumDeclarationNode enumeration ->
                      enumeration.variants().stream()
                          .anyMatch(variant -> variant.name().equals(name));
                  default -> false;
                });
  }

  private boolean privateConstant(final String module, final String member) {
    if (member == null || registry == null || !registry.has(module)) {
      return false;
    }
    final var program = registry.program(module);
    if (program == null) {
      return false;
    }
    for (final var declaration : program.declarations()) {
      if (declaration instanceof VariableDeclarationNode constant
          && constant.isConstant()
          && constant.name().equals(member)) {
        return !constant.isPublic();
      }
    }
    return false;
  }

  @Override
  public Void visitVariableReference(final VariableReferenceNode node) {
    if (node.hasPrefix()) {
      usedModules.add(node.prefix());
      if (!registry.has(node.prefix())) {
        error("Unknown module: " + node.prefix(), node);
      } else {
        final var allowed = selective.get(node.prefix());
        final var target = node.parts().isEmpty() ? null : node.parts().get(0);
        if (allowed != null && target != null && !allowed.contains(target)) {
          error(
              "Variable '"
                  + target
                  + "' was not included in selective import of module '"
                  + node.prefix()
                  + "'",
              node);
        }
        if (privateConstant(node.prefix(), target)) {
          error(
              "Cannot access private constant '" + target + "' of module '" + node.prefix() + "'",
              node);
        }
        final var enumeration = target != null ? registry.variant(node.prefix(), target) : null;
        if (node.parts().size() == 1) unit(node, target, enumeration);
        function(node, target);
      }
      return null;
    }
    final var parts = node.parts();
    if (parts.isEmpty()) {
      return null;
    }
    final var name = parts.get(0);

    // Mark variable as used for unused-variable tracking
    scope().markUsed(name);

    if (scope().owner(name) == globals) registry.system(node);

    // Block non-deterministic globals in strict mode
    if (strict && BuiltinRegistry.isHost(name) && registry.isSystem(node)) {
      error("Non-deterministic variable '" + name + "' not allowed in strict mode", node);
      return null;
    }

    if (!scope().has(name)
        && !functions.containsKey(name)
        && !types.containsKey(name)
        && resolver.findVariant(name) == null
        && !resolver.isEnumName(name)
        && !registry.has(name)
        && !external.contains(name)) {
      error("Undefined variable: " + name, node);
      return null;
    }
    final var variable = scope().has(name) && scope().owner(name) != globals;
    if (parts.size() == 1 && !variable && !functions.containsKey(name)) {
      unit(node, name, resolver.constructed(node, name, List.of()));
    }
    // Check selective imports for module variable access (e.g., math.PI). A variable hides a
    // module.
    final var qualified = registry.has(name) && !scope().has(name);
    if (qualified) {
      usedModules.add(name);
    } else if (parts.size() > 1 && registry.has(name)) {
      registry.record(node);
    }
    if (parts.size() > 1 && qualified) {
      final var allowed = selective.get(name);
      final var target = parts.get(1);
      if (allowed != null && !allowed.contains(target)) {
        error(
            "Variable '"
                + target
                + "' was not included in selective import of module '"
                + name
                + "'",
            node);
      }
      if (privateConstant(name, target)) {
        error("Cannot access private constant '" + target + "' of module '" + name + "'", node);
      }
      if (registry.function(name, target) != null) {
        error(
            "Function '" + target + "' of module '" + name + "' is written " + name + ":" + target,
            node);
      }
    }
    // Validate field chain for multi-part references (e.g., p.x.y)
    if (parts.size() > 1 && scope().has(name)) {
      final var root = scope().variable(name);
      if (root != null) {
        var type = types.get(root.name());
        var place = root;
        for (int i = 1; i < parts.size(); i++) {
          if (type == null) break;
          final var field = resolver.findField(type, parts.get(i));
          if (field == null) {
            error("Unknown field '" + parts.get(i) + "' in type '" + type.name() + "'", node);
            break;
          }
          if (!field.isPublic() && !module && typeModule.containsKey(type.name())) {
            error(
                "Cannot access private field '" + parts.get(i) + "' of type '" + type.name() + "'",
                node);
            break;
          }
          final var found = resolver.field(field, place);
          cycles.read(place, found, owner(), node);
          cycles.move(found, field.type(), owner(), null, node);
          place = found;
          type = types.get(found.name());
        }
      }
    }
    resolver.resolve(node); // notes the types of its parts
    return null;
  }

  @Override
  public Void visitLiteral(final LiteralNode node) {
    return null;
  }

  @Override
  public Void visitListLiteral(final ListLiteralNode node) {
    for (final var element : node.elements()) {
      element.accept(this);
    }
    joined(node.elements());
    return null;
  }

  /** Checks {@code nodes} that share one type, which is the type of the first. */
  private void joined(final List<ASTNode> nodes) {
    if (nodes.size() < 2) return;
    final var first = resolver.resolve(nodes.getFirst());
    for (final var node : nodes.subList(1, nodes.size())) {
      cycles.move(first, resolver.resolve(node), owner(), node, node);
    }
  }

  @Override
  public Void visitMapLiteral(final MapLiteralNode node) {
    for (final var entry : node.entries()) {
      entry.accept(this);
    }
    // Reject mutable key types (list, map, set, tuple) — they corrupt HashMap internals
    if (!node.entries().isEmpty()) {
      final var resolved = resolver.resolve(node.entries().get(0).key());
      if (resolved != null) {
        final var name = resolver.resolveAlias(resolved).name();
        if ("list".equals(name)
            || "map".equals(name)
            || "set".equals(name)
            || "tuple".equals(name)
            || types.containsKey(name)) {
          error("Mutable type '" + resolved.fullName() + "' cannot be used as a map key", node);
        }
      }
    }
    return null;
  }

  @Override
  public Void visitMapEntry(final MapEntryNode node) {
    node.key().accept(this);
    node.value().accept(this);
    return null;
  }

  @Override
  public Void visitIndexAccess(final IndexAccessNode node) {
    node.container().accept(this);
    node.index().accept(this);
    final var container = resolver.resolve(node.container());
    if (container != null) {
      final var name = container.fullName();
      if (name.startsWith("list<") || "string".equals(name) || name.startsWith("tuple<")) {
        final var index = resolver.resolve(node.index());
        if (index != null && !"int".equals(index.name()) && !"uint".equals(index.name())) {
          error("Index must be int or uint, got " + index.fullName(), node);
        }
        if (name.startsWith("tuple<") && !(node.index() instanceof LiteralNode)) {
          error("Tuple index must be a literal integer", node);
        }
        if (name.startsWith("tuple<") && node.index() instanceof LiteralNode.IntLiteral literal) {
          final var size = container.parameters().size();
          if (literal.value() < 0 || literal.value() >= size) {
            error("Tuple index out of bounds: " + literal.value() + " (size " + size + ")", node);
          }
        }
      } else if (name.startsWith("map<") && !container.parameters().isEmpty()) {
        final var expected = container.parameters().get(0);
        final var actual = resolver.resolve(node.index());
        if (actual != null && !resolver.matches(expected, actual)) {
          error(
              "Map key type mismatch: expected "
                  + expected.fullName()
                  + " but got "
                  + actual.fullName(),
              node);
        }
      } else if (!name.startsWith("map<")) {
        error("Cannot index type " + name, node);
      }
    }
    return null;
  }

  @Override
  public Void visitStringInterpolation(final StringInterpolationNode node) {
    for (final var part : node.parts()) {
      part.accept(this);
    }
    return null;
  }

  @Override
  public Void visitImport(final ImportNode node) {
    importProcessor().process(node);
    return null;
  }

  private void conflicts(
      final EnumDeclarationNode declaration, final String module, final ASTNode node) {
    for (final var variant : declaration.variants()) {
      final var name = variant.name();
      final var existing = variantModule.get(name);
      if (existing != null && !existing.equals(module)) {
        warnings.add(
            "Enum variant '"
                + name
                + "' from module '"
                + module
                + "' conflicts with variant from module '"
                + existing
                + "' at line "
                + node.line());
      }
      variantModule.put(name, module);
    }
  }

  @Override
  public Void visitTupleLiteral(final TupleLiteralNode node) {
    if (node.elements().size() > SAFEValue.MAX_TUPLE_SIZE) {
      throw new SemanticException(
          "Tuple size "
              + node.elements().size()
              + " exceeds maximum of "
              + SAFEValue.MAX_TUPLE_SIZE,
          node.line(),
          node.column());
    }
    for (final var element : node.elements()) {
      element.accept(this);
    }
    return null;
  }

  @Override
  public Void visitSetLiteral(final SetLiteralNode node) {
    for (final var element : node.elements()) {
      element.accept(this);
    }
    // Reject mutable element types — they corrupt HashSet internals after mutation
    if (!node.elements().isEmpty()) {
      final var resolved = resolver.resolve(node.elements().get(0));
      if (resolved != null) {
        final var name = resolver.resolveAlias(resolved).name();
        if ("list".equals(name)
            || "map".equals(name)
            || "set".equals(name)
            || "tuple".equals(name)
            || types.containsKey(name)) {
          error("Mutable type '" + resolved.fullName() + "' cannot be used as a set element", node);
        }
      }
    }
    return null;
  }

  @Override
  public Void visitLambda(final LambdaNode node) {
    nested();
    frames.peek().lambda = true;
    try {
      for (final var parameter : node.parameters()) {
        if (parameter.type() != null) {
          scope().define(parameter.name(), parameter.type(), false);
        } else {
          // Untyped param — define with a placeholder so it's in scope
          scope()
              .define(
                  parameter.name(),
                  resolver.simple(parameter.line(), parameter.column(), "?"),
                  false);
        }
      }
      node.body().accept(this);
    } finally {
      unnest();
    }
    return null;
  }

  @Override
  public Void visitDoExpression(final DoExpressionNode node) {
    nested();
    try {
      for (final var statement : node.statements()) {
        statement.accept(this);
      }
      node.expression().accept(this);
      cache.put(node, resolver.resolve(node.expression()));
    } finally {
      unnest();
    }
    return null;
  }

  @Override
  public Void visitRange(final RangeNode node) {
    node.start().accept(this);
    node.end().accept(this);
    final var start = resolver.resolve(node.start());
    final var end = resolver.resolve(node.end());
    if (start != null && !"int".equals(start.name()) && !"uint".equals(start.name())) {
      error("Range start must be int or uint, got " + start.fullName(), node);
    }
    if (end != null && !"int".equals(end.name()) && !"uint".equals(end.name())) {
      error("Range end must be int or uint, got " + end.fullName(), node);
    }
    if (node.hasStep()) {
      node.step().accept(this);
      final var step = resolver.resolve(node.step());
      if (step != null && !"int".equals(step.name())) {
        error("Range step must be int, got " + step.fullName(), node);
      }
      if (node.step() instanceof LiteralNode.IntLiteral lit && lit.value() == 0) {
        error("Range step cannot be zero", node);
      }
    }
    return null;
  }

  @Override
  public Void visitType(final TypeNode node) {
    return null;
  }

  @Override
  public Void visitEnumPattern(final EnumPatternNode node) {
    return null;
  }

  @Override
  public Void visitFieldAccess(final FieldAccessNode node) {
    node.receiver().accept(this);
    final var receiver = resolver.resolve(node.receiver());
    if (receiver != null) {
      final var declaration = types.get(receiver.name());
      if (declaration != null) {
        final var field = resolver.findField(declaration, node.field());
        if (field == null) {
          error("Unknown field '" + node.field() + "' in type '" + receiver.name() + "'", node);
        } else if (!field.isPublic() && !module && typeModule.containsKey(receiver.name())) {
          error(
              "Cannot access private field '"
                  + node.field()
                  + "' of type '"
                  + receiver.name()
                  + "'",
              node);
        } else {
          final var found = resolver.field(field, receiver);
          cycles.read(receiver, found, owner(), node);
          cycles.move(found, field.type(), owner(), null, node);
        }
      }
    }
    return null;
  }

  private boolean returns(final List<ASTNode> body) {
    if (body.isEmpty()) return false;
    for (final var statement : body) {
      if (returns(statement)) return true;
    }
    return false;
  }

  private boolean returns(final ASTNode node) {
    if (node instanceof ReturnNode) return true;
    if (node instanceof ExpressionStatementNode expression) {
      return returns(expression.expression());
    }
    if (node instanceof IfExpressionNode conditional) {
      if (!conditional.hasOtherwise()) return false;
      return returns(conditional.then()) && returns(conditional.otherwise());
    }
    if (node instanceof CaseExpressionNode match) {
      if (!match.hasFallback()) return false;
      for (final var branch : match.branches()) {
        if (!returns(branch.result())) return false;
      }
      return returns(match.fallback());
    }
    return false;
  }

  private void error(final String message, final ASTNode node) {
    throw new SemanticException(UniqueName.qualify(message), node.line(), node.column());
  }

  /** A clause with the scope of its function, whose variables it cannot change. */
  private record Clause(String name, TypeEnvironment scope) {}

  private static final class Frame {
    final TypeEnvironment scope;
    FunctionDeclarationNode current;
    int opens;
    int closes;
    boolean lambda;

    Frame(final TypeEnvironment scope, final FunctionDeclarationNode current) {
      this.scope = scope;
      this.current = current;
      this.opens = 0;
      this.closes = 0;
    }
  }
}
