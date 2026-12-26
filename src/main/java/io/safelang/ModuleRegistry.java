package io.safelang;

import io.safelang.ast.*;
import java.util.*;

/** Holds loaded module programs plus their exported (public) declarations. */
public class ModuleRegistry {

  private final Map<String, Map<String, FunctionDeclarationNode>> functions = new LinkedHashMap<>();
  private final Map<String, Map<String, TypeDeclarationNode>> types = new LinkedHashMap<>();
  private final Map<String, Map<String, EnumDeclarationNode>> enums = new LinkedHashMap<>();
  private final Map<String, Map<String, TypeAliasNode>> aliases = new LinkedHashMap<>();
  private final Map<String, Map<String, VariableDeclarationNode>> constants = new LinkedHashMap<>();
  private final Map<String, ProgramNode> programs = new LinkedHashMap<>();
  private final Set<FunctionCallNode> closures;
  private final Set<VariableReferenceNode> variables; // fields of variables that hide a module
  private final Set<VariableReferenceNode> system;
  private final Map<FunctionCallNode, TypeNode> results;
  private final Map<ASTNode, List<TypeNode>> reads;
  private final Map<ASTNode, EnumDeclarationNode> owners;
  private final Set<CaseExpressionNode> partial;

  public ModuleRegistry() {
    this.closures = Collections.newSetFromMap(new IdentityHashMap<>());
    this.variables = Collections.newSetFromMap(new IdentityHashMap<>());
    this.system = Collections.newSetFromMap(new IdentityHashMap<>());
    this.results = new IdentityHashMap<>();
    this.reads = new IdentityHashMap<>();
    this.owners = new IdentityHashMap<>();
    this.partial = Collections.newSetFromMap(new IdentityHashMap<>());
  }

  /** An empty registry that records calls in {@code shared}. */
  public ModuleRegistry(final ModuleRegistry shared) {
    this.closures = shared.closures;
    this.variables = shared.variables;
    this.system = shared.system;
    this.results = shared.results;
    this.reads = shared.reads;
    this.owners = shared.owners;
    this.partial = shared.partial;
  }

  /** Record that {@code call} runs the function held by a variable. The analyzer decides this. */
  public void record(final FunctionCallNode call) {
    closures.add(call);
  }

  /**
   * True when {@code call} runs the function held by a variable, which hides a function or builtin
   * of the same name. Calls are compared by identity, since two calls in different files can be
   * equal.
   */
  public boolean isClosure(final FunctionCallNode call) {
    return closures.contains(call);
  }

  /** Record that {@code reference} reads a field of a variable with the name of a module. */
  public void record(final VariableReferenceNode reference) {
    variables.add(reference);
  }

  /** Record that {@code reference} reads a system value such as {@code OS}. */
  public void system(final VariableReferenceNode reference) {
    system.add(reference);
  }

  /** True when {@code reference} reads a system value, which no variable or constant hides. */
  public boolean isSystem(final VariableReferenceNode reference) {
    return system.contains(reference);
  }

  /** True when {@code a.b} reads a constant of the module {@code a}, which no variable hides. */
  public boolean isQualified(final VariableReferenceNode reference) {
    return !reference.hasPrefix()
        && reference.parts().size() > 1
        && has(reference.parts().getFirst())
        && !variables.contains(reference);
  }

  /** Record that {@code call} of a generic function gives a {@code type}. */
  public void record(final FunctionCallNode call, final TypeNode type) {
    results.put(call, type);
  }

  /** The type that a call of a generic function gives, or null if the analyzer does not know it. */
  public TypeNode result(final FunctionCallNode call) {
    return results.get(call);
  }

  /**
   * Record the types of a read through a field whose declared type is a type parameter: for a
   * reference the type after each of its parts, for a field access the type of the field.
   */
  public void read(final ASTNode node, final List<TypeNode> types) {
    reads.put(node, types);
  }

  /** The types of {@link #read(ASTNode, List)}, or null if the declared types say everything. */
  public List<TypeNode> read(final ASTNode node) {
    return reads.get(node);
  }

  /**
   * Record that {@code node}, a call, a reference or a pattern, names a variant of {@code owner}.
   */
  public void record(final ASTNode node, final EnumDeclarationNode owner) {
    owners.put(node, owner);
  }

  /**
   * The enum whose variant {@code node} names, or null if it names something else. Several enums
   * can have a variant with the same name, so nothing after the analyzer looks for the name again.
   */
  public EnumDeclarationNode owner(final ASTNode node) {
    return owners.get(node);
  }

  /** Record that {@code node} may match no branch although its value is needed. */
  public void record(final CaseExpressionNode node) {
    partial.add(node);
  }

  /** True if the program must stop when no branch of {@code node} matches. */
  public boolean isPartial(final CaseExpressionNode node) {
    return partial.contains(node);
  }

  /** Register a module and index its exported declarations for cross-module lookup. */
  public void register(final String name, final ProgramNode program) {
    programs.put(name, program);
    final Map<String, FunctionDeclarationNode> moduleFunctions = new LinkedHashMap<>();
    final Map<String, TypeDeclarationNode> moduleTypes = new LinkedHashMap<>();
    final Map<String, EnumDeclarationNode> moduleEnums = new LinkedHashMap<>();
    final Map<String, TypeAliasNode> moduleAliases = new LinkedHashMap<>();
    final Map<String, VariableDeclarationNode> moduleConstants = new LinkedHashMap<>();

    for (final var declaration : program.declarations()) {
      switch (declaration) {
        case FunctionDeclarationNode function -> {
          if (function.isPublic()) {
            moduleFunctions.put(function.name(), function);
          }
        }
        case TypeDeclarationNode type -> {
          if (type.isPublic()) {
            moduleTypes.put(type.name(), type);
          }
        }
        case EnumDeclarationNode enumeration -> {
          if (enumeration.isPublic()) {
            moduleEnums.put(enumeration.name(), enumeration);
          }
        }
        case TypeAliasNode alias -> {
          if (alias.isPublic()) {
            moduleAliases.put(alias.name(), alias);
          }
        }
        case VariableDeclarationNode constant -> {
          if (constant.isConstant() && constant.isPublic()) {
            moduleConstants.put(constant.name(), constant);
          }
        }
        default -> {}
      }
    }

    functions.put(name, moduleFunctions);
    types.put(name, moduleTypes);
    enums.put(name, moduleEnums);
    aliases.put(name, moduleAliases);
    constants.put(name, moduleConstants);
  }

  public boolean has(final String module) {
    return programs.containsKey(module);
  }

  public ProgramNode program(final String module) {
    return programs.get(module);
  }

  public FunctionDeclarationNode function(final String module, final String name) {
    final var map = functions.get(module);
    return map != null ? map.get(name) : null;
  }

  public Map<String, FunctionDeclarationNode> functions(final String module) {
    return Collections.unmodifiableMap(functions.getOrDefault(module, Map.of()));
  }

  public Map<String, TypeDeclarationNode> types(final String module) {
    return Collections.unmodifiableMap(types.getOrDefault(module, Map.of()));
  }

  public Map<String, EnumDeclarationNode> enums(final String module) {
    return Collections.unmodifiableMap(enums.getOrDefault(module, Map.of()));
  }

  /** The enum of a module that has the given variant, or null. */
  public EnumDeclarationNode variant(final String module, final String name) {
    return enums(module).values().stream()
        .filter(owner -> owner.variants().stream().anyMatch(item -> item.name().equals(name)))
        .findFirst()
        .orElse(null);
  }

  /** True if one of the modules declares this enum. */
  public boolean declares(final EnumDeclarationNode enumeration) {
    return enums.values().stream()
        .anyMatch(module -> module.get(enumeration.name()) == enumeration);
  }

  public Map<String, TypeAliasNode> aliases(final String module) {
    return Collections.unmodifiableMap(aliases.getOrDefault(module, Map.of()));
  }

  public Map<String, VariableDeclarationNode> constants(final String module) {
    return Collections.unmodifiableMap(constants.getOrDefault(module, Map.of()));
  }

  public VariableDeclarationNode constant(final String module, final String name) {
    final var map = constants.get(module);
    return map != null ? map.get(name) : null;
  }

  public Set<String> modules() {
    return Collections.unmodifiableSet(programs.keySet());
  }
}
