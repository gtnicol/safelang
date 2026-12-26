package io.safelang.compiler.c;

import io.safelang.ModuleRegistry;
import io.safelang.analyzer.ImportResolver;
import io.safelang.ast.*;
import io.safelang.compiler.CompilerException;
import io.safelang.runtime.BuiltinRegistry;
import io.safelang.runtime.Capability;
import io.safelang.runtime.Limits;
import io.safelang.runtime.SAFEValue;
import io.safelang.runtime.StringEscapes;
import java.util.*;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * C Code Generator for the SAFE programming language. Implements ASTVisitor<String> to generate
 * compilable C code from the AST.
 *
 * <p>The generated C code includes a reference to safe_runtime.h (header-only runtime) and flattens
 * module boundaries at compile time using name mangling.
 */
public class CCodeGenerator implements ASTVisitor<String> {

  private final CNameMangler mangler;
  private final CTypeMapper mapper;
  private final CTypeInferer inferer;
  private final CEnumGenerator enums;
  private final CBuiltinResolver builtins;
  private final CCollectionEmitter collections;
  private final CForCompiler loops;
  private final CCaseCompiler cases;
  private final CIndexCompiler indexing;
  private final CCallCompiler calls;
  private final CBoxing boxing;
  private final COwnership ownership;
  private final CGenerics generics;
  private final Set<String> emitted;
  private final Set<String> declared;
  private final Map<String, TypeDeclarationNode> structs;
  private final Map<String, FunctionDeclarationNode> functions;
  private final Set<String> imported = new HashSet<>();
  private final Set<String> modules;
  private final List<String> initializers;
  // The runtime function that returns each host value.
  private static final Map<String, String> HOST =
      new TreeMap<>(
          Map.of(
              "OS", "safe_os",
              "ARCH", "safe_arch",
              "OS_VERSION", "safe_osversion",
              "PLATFORM", "safe_platform"));

  private final List<String> definitions;
  private final List<String> wrappers;
  private final Map<LambdaNode, String> closures;
  private final Map<LambdaNode, List<String>> captures;
  private final Map<String, EnumDeclarationNode> enumerations;
  private final Set<String> recursive;
  private final io.safelang.compiler.refcount.RefcountPolicy rc;
  private final Deque<Frame> frames = new ArrayDeque<>();
  // Recursive value→string helpers generated on demand (one per compound type).
  private final Map<String, String> stringifiers = new HashMap<>();
  private final List<String> stringifierDecls = new ArrayList<>();
  private final List<String> stringifierDefs = new ArrayList<>();
  private final Map<String, String> texts = new LinkedHashMap<>();
  private StringBuilder output;
  private int indent;
  private ModuleRegistry registry;
  private int counter;

  // Builtins that accept a value of any type.
  private static final Set<String> READERS = Set.of("println", "print", "str");

  private final Map<ASTNode, String> emitOverrides = new IdentityHashMap<>();
  private final Map<ASTNode, String> typeOverrides = new IdentityHashMap<>();
  private final Map<ASTNode, String> checks = new IdentityHashMap<>(); // the function that checks
  private final Map<ParameterNode, String> parameters = new IdentityHashMap<>();
  // AOT capability set, fixed at build time. Default permits nothing; a build refuses to emit a
  // builtin whose capability it was not given.
  private io.safelang.runtime.Capabilities capabilities = io.safelang.runtime.Capabilities.none();

  public CCodeGenerator() {
    this.output = new StringBuilder();
    this.indent = 0;
    this.mangler = new CNameMangler();
    this.emitted = new HashSet<>();
    this.declared = new HashSet<>();
    this.structs = new HashMap<>();
    this.modules = new HashSet<>();
    this.initializers = new ArrayList<>();
    this.functions = new HashMap<>();
    this.counter = 0;
    this.definitions = new ArrayList<>();
    this.wrappers = new ArrayList<>();
    this.closures = new IdentityHashMap<>();
    this.captures = new IdentityHashMap<>();
    this.enumerations = new HashMap<>();
    this.recursive = new HashSet<>();
    this.rc = new io.safelang.compiler.refcount.RefcountPolicy(recursive);
    this.mapper = new CTypeMapper(recursive, enumerations);
    this.inferer = new CTypeInferer(new InferAdapter());
    this.builtins = new CBuiltinResolver(new BuiltinAdapter());
    this.ownership = new COwnership(new OwnershipAdapter());
    this.generics = new CGenerics(new GenericAdapter(), ownership);
    this.enums = new CEnumGenerator(new EnumAdapter(), ownership);
    this.collections = new CCollectionEmitter(new CollectionAdapter(), ownership);
    this.loops = new CForCompiler(new ForAdapter(), ownership);
    this.cases = new CCaseCompiler(new CaseAdapter(), ownership);
    this.indexing = new CIndexCompiler(new IndexAdapter(), ownership);
    this.calls = new CCallCompiler(new CallAdapter(), ownership);
    this.boxing = new CBoxing(new BoxingAdapter(), ownership);
  }

  private boolean scoped() {
    return !frames.isEmpty() && frames.peek().scoped;
  }

  private FunctionDeclarationNode currentFunction() {
    return frames.isEmpty() ? null : frames.peek().function;
  }

  private String currentFunctionCName() {
    return frames.isEmpty() ? null : frames.peek().name;
  }

  private Map<String, String> variables() {
    // Unlike scoped()/currentFunction()/currentModule() — which all tolerate
    // an empty frame stack and return null/false — every call site that
    // reaches this method writes to the result via .put(...), so a missing
    // frame would NPE. Fail loudly with a clear message instead.
    if (frames.isEmpty()) {
      throw new IllegalStateException("CCodeGenerator: variables() called with no active frame");
    }
    return frames.peek().variables;
  }

  private String currentModule() {
    return frames.isEmpty() ? null : frames.peek().module;
  }

  public void setRegistry(final ModuleRegistry registry) {
    this.registry = registry;
  }

  public void setCapabilities(final io.safelang.runtime.Capabilities capabilities) {
    if (capabilities != null) {
      this.capabilities = capabilities;
    }
  }

  /** Refuse, at compile time, to emit a builtin whose host capability the build did not grant. */
  /** True if the program calls the server that needs OpenSSL. */
  private boolean tls;

  private String gatedResolve(final String name, final List<ASTNode> arguments) {
    for (final var capability : BuiltinRegistry.capabilities(name)) {
      if (capabilities.granted(capability)) continue;
      throw new io.safelang.SAFEException(
          "builtin '"
              + name
              + "' requires capability "
              + capability
              + ", which this build did not grant; rebuild with --allow "
              + capability.name().toLowerCase(Locale.ROOT));
    }
    if ("http_serve_tls".equals(name)) tls = true;
    if ("typeof".equals(name)) return generics.builtin(name, arguments, null);
    if (READERS.contains(name) && !arguments.isEmpty()) {
      final var argument = arguments.getFirst();
      final var declared = declared(argument);
      if (declared != null) {
        typeOverrides.put(argument, declared);
        try {
          return generics.builtin(name, arguments, declared);
        } finally {
          typeOverrides.remove(argument);
        }
      }
    }
    if (BuiltinRegistry.isBuiltin(name) && !"append".equals(name)) {
      if (arguments.stream().map(this::infer).anyMatch(ownership::isManaged)
          || general(name, arguments)) {
        final var code = generics.builtin(name, arguments, infer(arguments.getFirst()));
        return code != null ? code : specific(name, arguments);
      }
    }
    if (!BuiltinRegistry.isBuiltin(name) || "append".equals(name) || READERS.contains(name)) {
      return builtins.resolve(name, arguments);
    }
    return read(name, arguments);
  }

  /** Call a builtin through its module, which stops the program if an argument is NaN. */
  private String library(final String name, final List<ASTNode> arguments) {
    final var label = BuiltinRegistry.module(name) + ":" + name;
    final var checked = new ArrayList<ASTNode>();
    final var inits = new StringBuilder();
    final var releases = new StringBuilder();
    for (final var argument : arguments) {
      final var type = infer(argument);
      if (!"float".equals(type) && !CTypes.variable(type)) continue;
      checked.add(argument);
      if (CTypes.variable(type) && ownership.branches(argument)) {
        // The parts of this value are emitted on their own, so it needs a variable to check.
        final var temp = "__ba_" + counter++ + "__";
        inits.append("SAFEGeneric ").append(temp).append(" = ");
        inits.append(ownership.own(argument, type)).append("; ");
        inits
            .append("safe_generic_reject(")
            .append(temp)
            .append(", \"")
            .append(label)
            .append("\"); ");
        releases.append(ownership.release(temp, type));
        emitOverrides.put(argument, temp);
      } else {
        checks.put(argument, label);
      }
    }
    try {
      final var call = gatedResolve(name, arguments);
      if (call == null || inits.isEmpty()) return call;
      if ("void".equals(BuiltinRegistry.returns(name))) {
        return "({ " + inits + call + "; " + releases + "})";
      }
      return "({ " + inits + "__auto_type __bret__ = (" + call + "); " + releases + "__bret__; })";
    } finally {
      checked.forEach(checks::remove);
      checked.forEach(emitOverrides::remove);
    }
  }

  /**
   * The declared result type of a call if it contains type variables, or null. A caller that can
   * read a value of any type uses the result as it is, whatever the arguments say about its type.
   */
  private String declared(final ASTNode node) {
    final var function = node instanceof FunctionCallNode call ? callee(call) : null;
    final var type = function != null ? CTypes.text(function.returns()) : null;
    return CTypes.open(type) ? type : null;
  }

  /** Call a builtin with arguments of type {@code ?T} converted to the types it declares. */
  private String specific(final String name, final List<ASTNode> arguments) {
    final var expected = BuiltinRegistry.signature(name).parameters();
    final var inits = new StringBuilder();
    final var releases = new StringBuilder();
    for (int i = 0; i < arguments.size() && i < expected.size(); i++) {
      final var argument = arguments.get(i);
      final var type = CTypes.text(expected.get(i).type());
      if (!CTypes.variable(infer(argument)) || CTypes.variable(type)) continue;
      final var temp = "__ba_" + counter++ + "__";
      inits.append(translate(type)).append(" ").append(temp).append(" = ");
      inits.append(ownership.own(argument, type)).append("; ");
      releases.append(ownership.release(temp, type));
      emitOverrides.put(argument, temp);
      typeOverrides.put(argument, type);
    }
    try {
      final var call = read(name, arguments);
      if (call == null || inits.isEmpty()) return call;
      if (releases.isEmpty()) return "({ " + inits + call + "; })";
      return "({ " + inits + "__auto_type __bret__ = (" + call + "); " + releases + "__bret__; })";
    } finally {
      arguments.forEach(typeOverrides::remove);
      arguments.forEach(emitOverrides::remove);
    }
  }

  /** Call a builtin that reads its arguments, and release those that nothing else holds. */
  private String read(final String name, final List<ASTNode> arguments) {
    return ownership.reading(
        arguments,
        () -> builtins.resolve(name, arguments),
        !"void".equals(BuiltinRegistry.returns(name)));
  }

  /** True for a builtin that compares elements for which the runtime has no function of its own. */
  private boolean general(final String name, final List<ASTNode> arguments) {
    final var type = arguments.isEmpty() ? null : infer(arguments.getFirst());
    if (type == null) return false;
    return switch (name) {
      case "contains" ->
          !type.contains("<") && CTypes.unknown(type)
              || ownership.isCompound(infer(arguments.getLast()));
      case "sort" -> type.startsWith("list<") && ownership.isCompound(inner(type));
      default -> false;
    };
  }

  /** The text of the value of {@code node}, as a string that the receiver owns. */
  private String render(final ASTNode node) {
    if (node instanceof IfExpressionNode choice && !choice.hasOtherwise()) {
      final var condition = ownership.value(choice.condition(), "boolean");
      return "((" + condition + ") ? " + render(choice.then()) + " : " + text("void") + ")";
    }
    final var type = infer(node);
    if ("string".equals(type)) return ownership.own(node, type);
    if (CTypes.open(type) || ownership.isManaged(type) || declared(node) != null) {
      return gatedResolve("str", List.of(node));
    }
    return ownership.reading(List.of(node), () -> stringify(emit(node), type), true);
  }

  /** The name of a function in messages. */
  private String label(final FunctionDeclarationNode function) {
    final var owner = currentModule();
    return owner != null ? owner + ":" + function.name() : function.name();
  }

  /** The end of the test of a contract, which stops the program if the condition is false. */
  private String failure(final String contract, final FunctionDeclarationNode function) {
    return ")) safe_fail(\""
        + contract
        + " contract failed for function: "
        + label(function)
        + "\");\n";
  }

  /** The code for {@code node}, or the C variable that holds its value already. */
  private String emit(final ASTNode node) {
    final var name = emitOverrides.get(node);
    if (name != null) return name;
    final var function = checks.get(node);
    if (function == null) return node.accept(this);
    final var check = "float".equals(infer(node)) ? "safe_float_accept(" : "safe_generic_accept(";
    return check + node.accept(this) + ", \"" + function + "\")";
  }

  private String mangle(final String module, final String name) {
    return mangler.module(module, name);
  }

  private CLambdaCompiler lambdaCompiler() {
    return new CLambdaCompiler(
        new CLambdaContext() {
          @Override
          public boolean closure(final FunctionCallNode call) {
            return CCodeGenerator.this.closure(call);
          }

          @Override
          public String user(final String name) {
            return mangler.user(name);
          }

          @Override
          public boolean has(final LambdaNode node) {
            return closures.containsKey(node);
          }

          @Override
          public String name(final LambdaNode node) {
            return closures.get(node);
          }

          @Override
          public void name(final LambdaNode node, final String name) {
            closures.put(node, name);
          }

          @Override
          public List<String> captures(final LambdaNode node) {
            return captures.getOrDefault(node, List.of());
          }

          @Override
          public void captures(final LambdaNode node, final List<String> names) {
            captures.put(node, names);
          }

          @Override
          public String next() {
            return "__lambda_" + counter++;
          }

          @Override
          public Map<String, String> variables() {
            return CCodeGenerator.this.variables();
          }

          @Override
          public String translate(final String type) {
            return CCodeGenerator.this.translate(type);
          }

          @Override
          public boolean isHeapRc(final String type) {
            return CCodeGenerator.this.isHeapRc(type);
          }

          @Override
          public String infer(final ASTNode node) {
            return CCodeGenerator.this.infer(node);
          }

          @Override
          public String type(final ParameterNode parameter) {
            return inferer.parameter(parameter, "int");
          }

          @Override
          public String result(final LambdaNode node) {
            return inferer.result(node);
          }

          @Override
          public String body(final LambdaNode node) {
            frames.push(
                new Frame(
                    true,
                    currentFunction(),
                    currentFunctionCName(),
                    new HashMap<>(variables()),
                    currentModule()));
            try {
              for (final var param : node.parameters()) {
                variables().put(param.name(), type(param));
              }
              return ownership.own(node.body(), infer(node.body()));
            } finally {
              frames.pop();
            }
          }

          @Override
          public void define(final String code) {
            definitions.add(code);
          }

          @Override
          public void indent(final StringBuilder builder) {
            CCodeGenerator.this.indent++;
            CCodeGenerator.this.indent(builder);
            CCodeGenerator.this.indent--;
          }

          @Override
          public void pad(final StringBuilder builder) {
            CCodeGenerator.this.indent(builder);
          }
        },
        ownership);
  }

  private CFormatResolver formatResolver() {
    return new CFormatResolver(
        new CFormatContext() {
          @Override
          public boolean closure(final FunctionCallNode call) {
            return CCodeGenerator.this.closure(call);
          }

          @Override
          public String infer(final ASTNode node) {
            return CCodeGenerator.this.infer(node);
          }

          @Override
          public boolean stringlike(final ASTNode node) {
            return CCodeGenerator.this.isStringLike(node);
          }

          @Override
          public Map<String, String> variables() {
            return CCodeGenerator.this.variables();
          }

          @Override
          public FunctionDeclarationNode function(final String name) {
            return functions != null ? functions.get(name) : null;
          }
        });
  }

  /** Generate complete C code from a program AST. */
  public String generate(final ProgramNode program) {
    output = new StringBuilder();
    indent = 0;
    emitted.clear();
    declared.clear();
    structs.clear();
    initializers.clear();
    functions.clear();
    counter = 0;
    definitions.clear();
    wrappers.clear();
    texts.clear();
    closures.clear();
    captures.clear();
    enumerations.clear();
    recursive.clear();
    modules.clear();
    imported.clear();
    frames.clear();
    frames.push(new Frame(false, null, null, new HashMap<>(), null));

    // Collect type, enum, and function declarations for mapping
    final var declarations = new ArrayList<ASTNode>();
    if (registry != null) {
      for (final var name : registry.modules()) {
        declarations.addAll(registry.program(name).declarations());
      }
    }
    declarations.addAll(program.declarations());
    final var layout = new CLayout(declarations);
    recursive.addAll(layout.recursive());
    for (final var declaration : layout.order()) {
      switch (declaration) {
        case TypeDeclarationNode struct -> structs.put(struct.name(), struct);
        case EnumDeclarationNode definition -> enumerations.put(definition.name(), definition);
        default -> {}
      }
    }
    for (final var declaration : program.declarations()) {
      if (declaration instanceof FunctionDeclarationNode function) {
        functions.put(function.name(), function);
      }
    }
    final var bodies = new StringBuilder(); // functions of modules, emitted after the lambdas

    // Generate include for runtime header. The feature placeholder is replaced at the end with
    // #define markers (SAFE_ENABLE_HTTP / SAFE_ENABLE_TLS) gating the optional libcurl/OpenSSL
    // sections of safe_runtime.h, derived from a scan of the emitted body.
    line(FEATURE_DEFINES_MARKER);
    line("#include \"safe_runtime.h\"");
    line(TEXTS_MARKER);
    line("");

    // System globals (matching BuiltinRegistry.variables). VERSION is a language constant;
    // MAX_TUPLE_SIZE is a fixed limit, and main sets MAX_LIST_SIZE to the limit of the run.
    // OS/ARCH/OS_VERSION/PLATFORM are host state, so main
    // sets them when the program starts and a binary reflects the machine it runs on. They are
    // variables, so that a parameter or local variable of the same name hides them.
    line("char* VERSION = " + text("1.0") + ";");
    line("int64_t MAX_LIST_SIZE = " + Limits.defaults().list() + ";");
    line("const int64_t MAX_TUPLE_SIZE = " + SAFEValue.MAX_TUPLE_SIZE + ";");
    variables().put("VERSION", "string");
    variables().put("MAX_LIST_SIZE", "int");
    variables().put("MAX_TUPLE_SIZE", "int");
    // Host-dependent globals require ENVIRONMENT — only emit them when granted, so a restricted
    // build refuses to expose host state (a reference then fails to compile, matching the AOT
    // builtin gate). VERSION/MAX_* are deterministic constants and stay ungated.
    if (capabilities.granted(Capability.ENVIRONMENT)) {
      for (final var name : HOST.keySet()) {
        // A constant of the program with this name replaces the host value.
        if (declares(program, name)) continue;
        line("static char* " + name + ";");
        variables().put(name, "string");
      }
    }
    line("");

    // The types of the modules and of the program
    for (final var name : recursive) line("typedef struct " + name + "_s " + name + ";");
    for (final var declaration : layout.order()) {
      line(declaration.accept(this));
      line("");
    }

    // Phase 0: Flatten imported modules
    if (registry != null) {
      // Build selective import filter: module name -> set of allowed symbols (null means import
      // all). Non-selective imports grant full access; selective imports compose additively.
      final var selective = ImportResolver.needed(program.imports(), registry);

      for (final var name : registry.modules()) {
        modules.add(name);
        final var module = registry.program(name);
        final var allowed = selective.get(name);

        // Forward declare all module functions
        // Private helpers always pass through — only filter public functions
        for (final var declaration : module.declarations()) {
          if (declaration instanceof FunctionDeclarationNode function) {
            if (allowed != null && function.isPublic() && !allowed.contains(function.name()))
              continue;
            final var mangled = mangle(name, function.name());
            forward(function, mangled);
            emitted.add(mangled);
            functions.put(mangled, function);
            functions.put(name + ":" + function.name(), function);
          }
        }

        // Pre-register and declare module constants before function bodies
        frames.peek().module = name;
        for (final var declaration : module.declarations()) {
          if (declaration instanceof VariableDeclarationNode variable) {
            if (allowed != null && !allowed.contains(variable.name())) continue;
            final var mangled = mangle(name, variable.name());
            variables().put(mangled, CTypes.text(variable.type()));
            final var type = translate(CTypes.text(variable.type()));
            line(type + " " + mangled + ";");
            if (variable.hasInitializer()) {
              initializers.add(mangled + " = " + owned(variable) + ";");
            }
          }
        }
        for (final var statement : module.statements()) {
          if (statement instanceof VariableDeclarationNode variable) {
            if (allowed != null && !allowed.contains(variable.name())) continue;
            final var mangled = mangle(name, variable.name());
            variables().put(mangled, CTypes.text(variable.type()));
            final var type = translate(CTypes.text(variable.type()));
            line(type + " " + mangled + ";");
            if (variable.isConstant() && variable.hasInitializer()) {
              initializers.add(mangled + " = " + owned(variable) + ";");
            } else if (!variable.isConstant()) {
              if (variable.hasInitializer()) {
                initializers.add(mangled + " = " + owned(variable) + ";");
              }
            }
          }
        }

        // Declare decreases stacks for module functions
        for (final var declaration : module.declarations()) {
          if (declaration instanceof FunctionDeclarationNode function
              && function.decreases() != null) {
            if (allowed != null && function.isPublic() && !allowed.contains(function.name()))
              continue;
            final var mangled = mangle(name, function.name());
            line("static SAFEDecreasesStack __decreases_stack_" + mangled + " = { .sp = 0 };");
          }
        }

        // Compile module function bodies
        final var start = output.length();
        imported.clear();
        for (final var declaration : module.declarations()) {
          if (declaration instanceof EnumDeclarationNode definition) {
            imported.add(definition.name());
          }
        }
        for (final var declaration : module.declarations()) {
          if (declaration instanceof FunctionDeclarationNode function) {
            if (allowed != null && function.isPublic() && !allowed.contains(function.name()))
              continue;
            final var mangled = mangle(name, function.name());
            definition(function, mangled);
            line("");
          }
        }
        frames.peek().module = null;
        imported.clear();
        bodies.append(output, start, output.length());
        output.setLength(start);

        // (module constants already emitted above, before function bodies)
      }
      if (!modules.isEmpty()) {
        line("");
      }
    }

    // Forward declarations for user functions
    forwards(program);

    // Hoist program-level const/var declarations to file scope so functions can reference them
    final var initializations = new ArrayList<String>();
    for (final ASTNode declaration : program.declarations()) {
      if (declaration instanceof VariableDeclarationNode variable) {
        final var type = translate(variable.type() != null ? CTypes.text(variable.type()) : "int");
        final var name = variable.name();
        final var mangled = mangle(name);
        variables().put(name, variable.type() != null ? CTypes.text(variable.type()) : "int");
        line(type + " " + mangled + ";");
        if (variable.hasInitializer()) {
          initializations.add(mangled + " = " + owned(variable) + ";");
        }
      }
    }

    // Marker for lambda/wrapper definitions (spliced in after codegen)
    final var marker = "/* __LAMBDA_DEFS__ */";
    line(marker);

    // Function definitions
    for (final ASTNode declaration : program.declarations()) {
      if (declaration instanceof FunctionDeclarationNode function) {
        line(declaration.accept(this));
        partials(function, mangleFunction(function.name()));
        line("");
      }
    }

    // Check for const declarations in declarations block
    boolean initialized = !initializations.isEmpty();

    // Main function for top-level statements
    if (!program.statements().isEmpty() || !initializers.isEmpty() || initialized) {
      line("int main(int argc, char* argv[]) {");
      indent++;
      line("safe_init_args(argc, argv);");
      line("safe_init_policy_from_env();");
      if (!declares(program, "MAX_LIST_SIZE")) line("MAX_LIST_SIZE = safe_policy.limits.list;");
      if (capabilities.granted(Capability.ENVIRONMENT)) {
        HOST.forEach(
            (name, value) -> {
              if (!declares(program, name)) line(name + " = " + value + "();");
            });
      }

      // Module initialization code (const vars from modules)
      for (final var init : initializers) {
        line(init);
      }

      // Initialize program-level const/var declarations
      for (final var init : initializations) {
        line(init);
      }

      for (final ASTNode statement : program.statements()) {
        final var code = statement.accept(this);
        if (!code.trim().isEmpty()) {
          line(code);
        }
      }
      line("safe_collect_cycles();");
      line("return 0;");
      indent--;
      line("}");
    }

    raw(bodies.toString());

    // Splice lambda, wrapper, and stringifier definitions at the marker. Stringifier forward
    // declarations come first so the generated helpers may reference one another (and recurse).
    final var defs = new StringBuilder();
    for (final var decl : stringifierDecls) {
      defs.append(decl).append("\n");
    }
    if (!stringifierDecls.isEmpty()) {
      defs.append("\n");
    }
    for (final var wrapper : wrappers) {
      defs.append(wrapper).append("\n\n");
    }
    for (final var lambda : definitions) {
      defs.append(lambda).append("\n\n");
    }
    for (final var stringifier : stringifierDefs) {
      defs.append(stringifier).append("\n\n");
    }
    final var spliced = output.toString().replace(marker + "\n", defs.toString());
    final var features = new StringBuilder();
    if (spliced.contains("safe_http_request(")) {
      features.append("#define SAFE_ENABLE_HTTP\n");
    }
    if (tls) {
      features.append("#define SAFE_ENABLE_TLS\n");
    }
    if (spliced.contains(", .counted=0") || spliced.contains("__box__->counted")) {
      features.append("#define SAFE_MAX_TUPLE_SIZE ").append(SAFEValue.MAX_TUPLE_SIZE).append("\n");
    }
    final var blocks = new StringBuilder();
    texts.forEach(
        (value, name) ->
            blocks
                .append("SAFE_TEXT_BLOCK(")
                .append(name)
                .append(", \"")
                .append(escape(value))
                .append("\");\n"));
    return spliced
        .replace(FEATURE_DEFINES_MARKER + "\n", features.toString())
        .replace(TEXTS_MARKER + "\n", blocks.toString());
  }

  /** The string {@code value} as a value of the program. Equal texts share one block. */
  private String text(final String value) {
    return "((char*)"
        + texts.computeIfAbsent(value, key -> "__text" + texts.size() + "__")
        + ".text)";
  }

  private static final String TEXTS_MARKER = "/*__SAFE_TEXTS__*/";

  private static final String FEATURE_DEFINES_MARKER = "/*__SAFE_FEATURE_DEFINES__*/";

  private void forward(final FunctionDeclarationNode function, final String name) {
    final var count = function.parameters().size();
    line(signature(function, name, count) + ";");
    for (int given = 0; given < count; given++) {
      if (!function.parameters().get(given).hasDefault()) continue;
      line("static " + signature(function, CCallCompiler.partial(name, given), given) + ";");
    }
  }

  /** The head of a C function that takes the first {@code count} parameters. */
  private String signature(
      final FunctionDeclarationNode function, final String name, final int count) {
    return translate(CTypes.text(function.returns()))
        + " "
        + name
        + function.parameters().stream()
            .limit(count)
            .map(this::visitParameter)
            .collect(Collectors.joining(", ", "(", ")"));
  }

  private void definition(final FunctionDeclarationNode function, final String name) {
    line(body(function, name));
    partials(function, name);
  }

  /**
   * For each number of arguments that a call can give, a function that calculates the default
   * values of the others and calls the real one. It takes over its arguments and passes them on.
   */
  private void partials(final FunctionDeclarationNode function, final String name) {
    final var params = function.parameters();
    for (int given = 0; given < params.size(); given++) {
      if (!params.get(given).hasDefault()) continue;
      final var partial = CCallCompiler.partial(name, given);
      final var builder = new StringBuilder("static inline ");
      builder.append(signature(function, partial, given)).append(" {\n");
      indent++;
      frames.push(new Frame(true, function, partial, new HashMap<>(variables()), currentModule()));
      try {
        for (final var param : params.subList(0, given)) {
          variables().put(param.name(), CTypes.text(param.type()));
        }
        // The default values belong to the call, which counts again when it starts.
        indent(builder);
        builder.append("safe_check_recursion(\"").append(label(function)).append("\");\n");
        indent(builder);
        builder.append("{\n");
        for (final var param : params.subList(given, params.size())) {
          final var variable =
              new VariableDeclarationNode(
                  param.line(), param.column(), param.type(), param.name(), param.initial());
          indent(builder);
          builder.append(variable.accept(this)).append("\n");
        }
        indent(builder);
        builder.append("__safe_recursion_depth--;\n");
        indent(builder);
        if (!"void".equals(CTypes.text(function.returns()))) builder.append("return ");
        builder
            .append(name)
            .append(
                params.stream()
                    .map(param -> mangle(param.name()))
                    .collect(Collectors.joining(", ", "(", ");\n")));
        indent(builder);
        builder.append("}\n");
      } finally {
        frames.pop();
        indent--;
      }
      line(builder.append("}").toString());
    }
  }

  private String body(final FunctionDeclarationNode function, final String name) {
    final var builder = new StringBuilder();
    final var returns = translate(CTypes.text(function.returns()));
    final var params = function.parameters();
    builder.append(signature(function, name, params.size())).append(" {\n");

    indent++;
    frames.push(new Frame(true, function, name, new HashMap<>(variables()), currentModule()));
    try {
      // Track parameter types
      for (final var param : params) {
        variables().put(param.name(), CTypes.text(param.type()));
      }

      // Recursion depth guard
      indent(builder);
      builder.append("safe_check_recursion(\"").append(label(function)).append("\");\n");

      // NaN guard for float parameters (matches interpreter rejectNaN behavior)
      for (final var param : params) {
        final var type = CTypes.text(param.type());
        if ("float".equals(type)) {
          indent(builder);
          builder
              .append("if (isnan((double)")
              .append(mangle(param.name()))
              .append(")) safe_fail(\"NaN is not allowed as an argument to function '")
              .append(label(function))
              .append("'\");\n");
        }
      }

      for (final var param : params) {
        if (!CTypes.variable(CTypes.text(param.type()))) continue;
        indent(builder);
        builder
            .append("safe_generic_reject(")
            .append(mangle(param.name()))
            .append(", \"")
            .append(label(function))
            .append("\");\n");
      }

      if (function.hasRequires()) {
        indent(builder);
        builder.append("if (!(");
        builder.append(function.requires().accept(this));
        builder.append(failure("Requires", function));
      }

      // Decreases clause runtime check (stack-based for reentrant safety)
      if (function.hasDecreases()) {
        indent(builder);
        builder.append("int64_t __decreases_curr = ");
        builder.append(function.decreases().accept(this));
        builder.append(";\n");
        indent(builder);
        builder
            .append(
                "if (__decreases_curr < 0) safe_fail(\"Decreases measure must be non-negative for: ")
            .append(label(function))
            .append("\");\n");
        indent(builder);
        builder
            .append("if (__decreases_stack_")
            .append(name)
            .append(".sp > 0 && __decreases_curr >= __decreases_stack_")
            .append(name)
            .append(".values[__decreases_stack_")
            .append(name)
            .append(".sp - 1]) safe_fail(\"Decreases clause not satisfied for: ")
            .append(label(function))
            .append(
                " (measure %lld >= previous %lld)\", (long long)__decreases_curr, (long long)__decreases_stack_")
            .append(name)
            .append(".values[__decreases_stack_")
            .append(name)
            .append(".sp - 1]);\n");
        indent(builder);
        builder
            .append("safe_check_decreases_push(&__decreases_stack_")
            .append(name)
            .append(", __decreases_curr, \"")
            .append(name)
            .append("\");\n");
      }

      final var type = CTypes.text(function.returns());
      final var last = function.body().isEmpty() ? null : function.body().getLast();
      final var exit = last instanceof ReturnNode node && node.hasExpression() ? node : null;
      if (exit != null) {
        indent(builder);
        builder.append(returns).append(" __result__;\n");
      }

      // The body is a block of its own, so its variables can hide parameters, and the ensures
      // clause does not see them. A return is always its last statement.
      final var outer = new HashMap<>(variables());
      indent(builder);
      builder.append("{\n");
      indent++;
      for (final ASTNode statement : function.body()) {
        if (statement instanceof ReturnNode) continue;
        final var code = statement.accept(this);
        if (!code.trim().isEmpty()) {
          indent(builder);
          builder.append(code).append("\n");
        }
      }
      if (exit != null) {
        indent(builder);
        builder.append("__result__ = ").append(returned(exit)).append(";\n");
      }
      // A returned variable hands its reference over to the caller.
      final var returned = exit == null ? null : returnedVariableName(exit);
      for (final var statement : function.body()) {
        if (statement instanceof VariableDeclarationNode variable
            && !variable.name().equals(returned)) {
          releases(builder, variable.name(), CTypes.text(variable.type()));
        }
        parts(builder, statement, returned);
      }
      indent--;
      indent(builder);
      builder.append("}\n");
      variables().clear();
      variables().putAll(outer);

      indent(builder);
      builder.append("__safe_recursion_depth--;\n");

      if (function.hasEnsures()) {
        // A void function has a result too, so that a clause that names it compiles.
        final var nothing = "void".equals(type);
        variables().put("result", nothing ? "int" : type);
        indent(builder);
        builder
            .append("{ ")
            .append(nothing ? "int64_t" : returns)
            .append(" ")
            .append(mangle("result"))
            .append(" = ")
            .append(exit == null ? "0" : "__result__")
            .append("; if (!(")
            .append(function.ensures().accept(this))
            .append(failure("Ensures", function).stripTrailing())
            .append(" }\n");
        variables().remove("result");
      }

      // The measure stays active through the ensures clause, as in the interpreter.
      if (function.hasDecreases()) {
        indent(builder);
        builder.append("__decreases_stack_").append(name).append(".sp--;\n");
      }

      emitParamReleases(builder, params, declares(function.body(), returned) ? null : returned);
      if (exit != null) {
        indent(builder);
        builder.append("return __result__;\n");
      }
    } finally {
      frames.pop();
      indent--;
    }

    builder.append("}");
    return builder.toString();
  }

  private String mangle(final String name) {
    return mangler.user(name);
  }

  /** Mangle a user-defined function name; always prefixed (collision-proof against libc). */
  private String mangleFunction(final String name) {
    return mangler.function(name);
  }

  /**
   * Is the SAFE type one of the heap-allocated, refcounted value kinds that carries a SAFEHeader?
   * Scalars, strings (no header yet), and user struct/enum value types return false. This decides
   * where retain/release calls need to be emitted.
   */
  boolean isHeapRc(final String type) {
    return rc.isHeap(CTypes.filled(type));
  }

  /**
   * Map a SAFE type name to the SAFE_KIND_* constant used in SAFEHeader.kind / .meta. Returns 0 for
   * scalar/value types, indicating "no refcount". Used by codegen to emit typed container
   * constructors so the runtime can retain-on-insert and release-on-dispose.
   */
  String safeKindOf(final String type) {
    return rc.kindOf(CTypes.filled(type));
  }

  /** Emit the statements that release what a variable holds, if anything. */
  private void releases(final StringBuilder builder, final String name, final String type) {
    final var release = ownership.release(mangle(name), type);
    if (release.isEmpty()) return;
    indent(builder);
    builder.append(release).append("\n");
  }

  /** Release the names that a statement takes a tuple apart into, except {@code skipName}. */
  private void parts(final StringBuilder builder, final ASTNode statement, final String skipName) {
    if (!(statement instanceof DestructureNode node)) return;
    for (final var name : node.names()) {
      final var type = variables().get(name);
      if (type != null && !name.equals(skipName)) releases(builder, name, type);
    }
  }

  /**
   * Release every parameter at a function exit. The caller passed each one with a reference of its
   * own. Skips {@code skipName}, the variable being returned, whose reference goes to the caller.
   */
  private void emitParamReleases(
      final StringBuilder builder, final List<ParameterNode> params, final String skipName) {
    for (final var param : params) {
      if (param.name().equals(skipName)) continue;
      releases(builder, param.name(), CTypes.text(param.type()));
    }
  }

  /** The initial value of a variable, owned by the variable. */
  private String owned(final VariableDeclarationNode node) {
    return node.type() != null
        ? ownership.own(node.initializer(), CTypes.text(node.type()))
        : ownership.own(node.initializer());
  }

  /** The returned value, owned by the caller. A returned local or parameter hands over its own. */
  private String returned(final ReturnNode node) {
    final var name = returnedVariableName(node);
    final var type = CTypes.text(Objects.requireNonNull(currentFunction()).returns());
    if (name != null && isLocal(name)) {
      return generics.convert(node.expression().accept(this), infer(node.expression()), type);
    }
    return ownership.own(node.expression(), type);
  }

  /**
   * True for a parameter of the current function or a variable of its body. Variables of blocks
   * inside it are gone when it returns.
   */
  private boolean isLocal(final String name) {
    final var function = currentFunction();
    if (function == null) return false;
    if (function.parameters().stream().anyMatch(param -> param.name().equals(name))) return true;
    return declares(function.body(), name);
  }

  /** True if a statement of {@code body} itself declares {@code name}. */
  private static boolean declares(final List<ASTNode> body, final String name) {
    return body.stream()
        .anyMatch(
            statement ->
                statement instanceof VariableDeclarationNode variable
                        && variable.name().equals(name)
                    || statement instanceof DestructureNode tuple && tuple.names().contains(name));
  }

  /** True if {@code program} has a constant with this name, which hides a system value. */
  private static boolean declares(final ProgramNode program, final String name) {
    return declares(program.declarations(), name);
  }

  private void forwards(final ProgramNode program) {
    for (final ASTNode declaration : program.declarations()) {
      if (declaration instanceof FunctionDeclarationNode function) {
        final var mangled = mangleFunction(function.name());
        forward(function, mangled);
        emitted.add(function.name());
        functions.put(function.name(), function);
      }
    }
    if (!emitted.isEmpty()) {
      line("");
    }
  }

  /** The function written in SAFE that a call runs, or null for builtins and other calls. */
  private FunctionDeclarationNode callee(final FunctionCallNode call) {
    final var name = call.name();
    if (call.hasPrefix()) {
      return call.prefix().equals(BuiltinRegistry.module(name))
          ? null
          : functions.get(call.prefix() + ":" + name);
    }
    if (closure(call) || isVariant(name)) return null;
    if (currentModule() == null) return functions.get(name);
    if (BuiltinRegistry.isBuiltin(name)) return null;
    final var local = functions.get(currentModule() + ":" + name);
    return local != null ? local : functions.get(name);
  }

  private boolean isVariant(final String name) {
    return enumerations.values().stream()
        .flatMap(declaration -> declaration.variants().stream())
        .anyMatch(variant -> variant.name().equals(name));
  }

  private String translate(final String type) {
    return mapper.translate(type);
  }

  private boolean closure(final FunctionCallNode call) {
    return registry != null && registry.isClosure(call);
  }

  @Override
  public String visitProgram(final ProgramNode node) {
    throw new UnsupportedOperationException(
        "visitProgram should not be called directly; use generate() instead");
  }

  @Override
  public String visitImport(final ImportNode node) {
    // Module imports are handled by Phase 0 flattening
    return "";
  }

  @Override
  public String visitType(final TypeNode node) {
    return translate(CTypes.text(node));
  }

  @Override
  public String visitTypeDeclaration(final TypeDeclarationNode node) {
    final var builder = new StringBuilder();
    builder.append("typedef struct {\n");

    indent++;
    for (final FieldDeclarationNode field : node.fields()) {
      indent(builder);
      builder
          .append(translate(CTypes.text(field.type())))
          .append(" ")
          .append(mangle(field.name()))
          .append(";\n");
    }
    indent--;

    builder.append("} ").append(node.name()).append(";");
    declared.add(node.name());
    final var references = ownership.references("(*v)", node.name());
    if (!references.isEmpty()) {
      final var name = node.name();
      builder
          .append("\nstatic void ")
          .append(name)
          .append("_visit(void* body, void (*visit)(void*)) {\n    ")
          .append(name)
          .append("* v = (")
          .append(name)
          .append("*)body;\n");
      for (final var reference : references) {
        builder.append("    visit(").append(reference).append(");\n");
      }
      builder
          .append("}\nstatic int ")
          .append(name)
          .append("_type_id = 0;\n__attribute__((constructor))\nstatic void ")
          .append(name)
          .append("_register(void) { ")
          .append(name)
          .append("_type_id = safe_register_enum(")
          .append(name)
          .append("_visit); }");
    }
    return builder.toString();
  }

  @Override
  public String visitTupleLiteral(final TupleLiteralNode node) {
    return collections.tuple(node);
  }

  @Override
  public String visitSetLiteral(final SetLiteralNode node) {
    return collections.set(node);
  }

  private String wrap(final String code, final String type) {
    return boxing.wrap(code, type);
  }

  private String unwrap(final String code, final String type) {
    return boxing.unwrap(code, type);
  }

  @Override
  public String visitLambda(final LambdaNode node) {
    return lambdaCompiler().closure(node);
  }

  @Override
  public String visitDestructure(final DestructureNode node) {
    final var builder = new StringBuilder();

    // Evaluate the initializer into a temp tuple variable
    final var wanted = node.type() != null ? CTypes.text(node.type()) : null;
    final var differs = CTypes.differ(infer(node.initializer()), wanted);
    final var temporary = differs || ownership.isTemporary(node.initializer());
    final var initializer =
        differs
            ? ownership.own(node.initializer(), wanted)
            : temporary ? ownership.own(node.initializer()) : node.initializer().accept(this);
    final var tuple = "__tup" + counter++ + "__";
    builder.append("SAFETuple ").append(tuple).append(" = ").append(initializer).append(";\n");

    // Extract element types from the tuple type (explicit or inferred)
    var full = node.type() != null ? CTypes.text(node.type()) : null;
    if (full == null) {
      full = infer(node.initializer());
    }
    List<String> types = null;
    if (full != null && full.startsWith("tuple<") && full.endsWith(">")) {
      final var inner = full.substring(6, full.length() - 1);
      types = split(inner);
    }

    // Declare each variable with the extracted tuple element
    for (int i = 0; i < node.names().size(); i++) {
      final var name = node.names().get(i);
      final var element = types != null && i < types.size() ? types.get(i).trim() : "int";
      final var mapped = translate(element);

      // Track variable type for later inference
      variables().put(name, element);

      builder
          .append(declare(mapped, node.isConstant()))
          .append(" ")
          .append(mangle(name))
          .append(" = ")
          .append(unwrap(tuple + ".elements[" + i + "]", element))
          .append(";\n");
      // Each name has its own reference, which is released at the end of the block.
      builder.append(ownership.retain(mangle(name), element)).append("\n");
    }
    if (temporary) builder.append(ownership.release(tuple, full));

    // Remove trailing newline — caller adds semicolon/newline
    final var result = builder.toString();
    return result.endsWith("\n") ? result.substring(0, result.length() - 1) : result;
  }

  @Override
  public String visitDoExpression(final DoExpressionNode node) {
    // Use GCC statement expression: ({ stmts; expr; })
    final var builder = new StringBuilder("({\n");
    final var snapshot = new HashMap<>(variables());
    indent++;
    for (final var statement : node.statements()) {
      indent(builder);
      builder.append(statement.accept(this)).append("\n");
    }
    indent(builder);
    final var result = ownership.arm(node, node.expression());
    final var type = infer(node.expression());
    final var releases = new StringBuilder();
    if (type != null && (ownership.isOwned(node) || ownership.references("", type).isEmpty())) {
      for (final var statement : node.statements()) {
        if (statement instanceof VariableDeclarationNode local) {
          releases.append(ownership.release(mangle(local.name()), CTypes.text(local.type())));
        } else if (statement instanceof DestructureNode tuple) {
          for (final var name : tuple.names()) {
            releases.append(ownership.release(mangle(name), variables().get(name)));
          }
        }
      }
    }
    if (releases.isEmpty()) {
      builder.append(result).append(";\n");
    } else if ("void".equals(type) && !ownership.isOwned(node)) {
      builder.append(result).append("; ").append(releases).append("\n");
    } else {
      builder.append("__auto_type __result__ = ").append(result).append("; ");
      builder.append(releases).append("__result__;\n");
    }
    variables().putAll(snapshot);
    indent--;
    indent(builder);
    builder.append("})");
    return builder.toString();
  }

  @Override
  public String visitRange(final RangeNode node) {
    final var nodes = new ArrayList<>(List.of(node.start(), node.end()));
    if (node.hasStep()) nodes.add(node.step());
    return ownership.reading(nodes, () -> range(node), true);
  }

  private String range(final RangeNode node) {
    final var start = ownership.value(node.start(), "int");
    final var end = ownership.value(node.end(), "int");

    if (node.hasStep()) {
      final var step = ownership.value(node.step(), "int");
      return "safe_range_step(" + start + ", " + end + ", " + step + ")";
    }

    return "safe_range_inclusive(" + start + ", " + end + ")";
  }

  @Override
  public String visitTypeAlias(final TypeAliasNode node) {
    return "typedef " + translate(CTypes.text(node.target())) + " " + node.name() + ";";
  }

  @Override
  public String visitFieldDeclaration(final FieldDeclarationNode node) {
    return translate(CTypes.text(node.type())) + " " + mangle(node.name());
  }

  @Override
  public String visitFunctionDeclaration(final FunctionDeclarationNode node) {
    final var mangled = mangleFunction(node.name());
    if (node.hasDecreases()) {
      line("static SAFEDecreasesStack __decreases_stack_" + mangled + " = { .sp = 0 };");
    }
    return body(node, mangled);
  }

  @Override
  public String visitParameter(final ParameterNode node) {
    return translate(CTypes.text(node.type())) + " " + mangle(node.name());
  }

  /**
   * The C type of a variable. For a constant pointer, the pointer is constant and not its target.
   */
  private static String declare(final String type, final boolean constant) {
    if (!constant) return type;
    return type.endsWith("*") ? type + " const" : "const " + type;
  }

  @Override
  public String visitVariableDeclaration(final VariableDeclarationNode node) {
    final var builder = new StringBuilder();
    final var full = CTypes.text(node.type());
    final var type = translate(full);

    // The initial value still sees an outer variable of the same name, which C would hide.
    var initial = node.hasInitializer() ? owned(node) : null;
    if (initial != null
        && FreeVariables.of(List.of(), List.of(node.initializer())).contains(node.name())) {
      final var temporary = "__initial" + counter++ + "__";
      builder.append(type).append(" ").append(temporary).append(" = ").append(initial);
      builder.append("; ");
      initial = temporary;
    }
    variables().put(node.name(), full);

    builder.append(declare(type, node.isConstant())).append(" ").append(mangle(node.name()));

    if (initial != null) {
      builder.append(" = ").append(initial);
    } else {
      builder.append(" = ");
      switch (full) {
        case "int":
        case "uint":
          builder.append("0");
          break;
        case "float":
          builder.append("0.0");
          break;
        case "string":
          builder.append(text(""));
          break;
        case "boolean":
          builder.append("false");
          break;
        default:
          final var empty = empty(full);
          if (CTypes.variable(full)) {
            builder.append("safe_generic_void()");
          } else if (empty != null) {
            builder.append(empty);
          } else if (full.startsWith("tuple")) {
            builder.append("(SAFETuple){.count=0}");
          } else if (full.startsWith("fn")) {
            // Closures are always boxed — NULL is the uninitialized value.
            builder.append("NULL");
          } else {
            builder.append("(").append(type).append("){}");
          }
      }
    }
    builder.append(";");
    return builder.toString();
  }

  @Override
  public String visitAssignment(final AssignmentNode node) {
    final var builder = new StringBuilder();
    final var target = place(node.parts());

    final var type = path(node.parts());
    if (!ownership.references("", type).isEmpty()) {
      return target + " = " + ownership.replace(node.value(), node.parts(), target, type) + ";";
    }

    builder.append(target).append(" = ").append(ownership.own(node.value(), type)).append(";");
    return builder.toString();
  }

  /** The C variable or field that {@code parts} name. */
  private String place(final List<String> parts) {
    return parts.stream().map(this::mangle).collect(Collectors.joining("."));
  }

  /** The type of a variable, or of the field that a dotted path leads to. */
  private String path(final List<String> parts) {
    var type = variables().get(parts.getFirst());
    for (final var field : parts.subList(1, parts.size())) type = structFieldType(type, field);
    return type;
  }

  @Override
  public String visitForStatement(final ForStatementNode node) {
    return loops.compile(node);
  }

  @Override
  public String visitWhileStatement(final WhileStatementNode node) {
    final var builder = new StringBuilder();
    final var limit = ownership.value(node.bound(), "int");
    final var condition = ownership.value(node.condition(), "boolean");

    builder.append("{\n");
    indent++;
    indent(builder);
    builder.append("int64_t __bound__ = ").append(limit).append(";\n");
    indent(builder);
    builder.append(
        "if (__bound__ < 0) safe_fail(\"While loop bound must be non-negative, got %lld\", (long long)__bound__);\n");
    indent(builder);
    builder.append(
        "if (__bound__ > "
            + SAFEValue.MAX_WHILE_BOUND
            + "LL) safe_fail(\"While loop bound %lld exceeds the maximum of "
            + SAFEValue.MAX_WHILE_BOUND
            + "\", (long long)__bound__);\n");
    indent(builder);
    builder
        .append("for (int64_t __i__ = 0; __i__ < __bound__ && (")
        .append(condition)
        .append("); __i__++) {\n");
    indent++;

    // Track heap-typed locals declared directly in the while body
    // and release them at end of each iteration (same discipline as for-loop).
    final var bodyDecls = new ArrayList<String>();
    for (final var stmt : node.body()) {
      if (stmt instanceof VariableDeclarationNode decl) {
        bodyDecls.add(decl.name());
      } else if (stmt instanceof DestructureNode tuple) {
        bodyDecls.addAll(tuple.names());
      }
    }
    final var snapshot = new HashMap<>(variables());
    for (final var statement : node.body()) {
      final var code = statement.accept(this);
      if (!code.trim().isEmpty()) {
        indent(builder);
        builder.append(code).append("\n");
      }
    }
    for (final String name : bodyDecls) {
      final String type = variables().get(name);
      if (type == null) continue;
      releases(builder, name, type);
    }
    variables().keySet().removeIf(k -> !snapshot.containsKey(k));
    variables().putAll(snapshot); // a name of the body can hide one with another type

    indent--;
    indent(builder);
    builder.append("}\n");
    indent--;
    indent(builder);
    builder.append("}");

    return builder.toString();
  }

  /** {@link #body} emits the return, which is the last statement of a function. */
  @Override
  public String visitReturn(final ReturnNode node) {
    throw new CompilerException("Return outside the end of a function");
  }

  /**
   * Return the name of the local being returned, if the return expression is a single variable
   * reference (so we can skip releasing it).
   */
  private String returnedVariableName(final ReturnNode node) {
    if (!node.hasExpression()) return null;
    if (node.expression() instanceof VariableReferenceNode ref
        && ref.parts().size() == 1
        && !ref.hasPrefix()) {
      return ref.parts().getFirst();
    }
    return null;
  }

  @Override
  public String visitExpressionStatement(final ExpressionStatementNode node) {
    return ownership.discard(node.expression());
  }

  @Override
  public String visitBinaryExpression(final BinaryExpressionNode node) {
    final var op = node.operator();
    if (generic(node)) return operate(node);
    if ("&&".equals(op) || "||".equals(op)) {
      final var left = ownership.value(node.left(), "boolean");
      return "(" + left + " " + op + " " + ownership.value(node.right(), "boolean") + ")";
    }
    final var operands = List.of(node.left(), node.right());
    if ("+".equals(op) && (isStringLike(node.left()) || isStringLike(node.right()))) {
      final Supplier<String> joined =
          () -> "safe_string_take(" + render(node.left()) + ", " + render(node.right()) + ")";
      return operands.stream().anyMatch(ownership::acts)
          ? ownership.reading(operands, joined, true)
          : joined.get();
    }
    return ownership.reading(operands, () -> combine(node), true);
  }

  private String combine(final BinaryExpressionNode node) {
    final var op = node.operator();
    final var left = emit(node.left());
    final var right = emit(node.right());

    switch (op) {
      case "in" -> {
        // An empty literal has nothing in it, and no type.
        if (COwnership.isEmptyLiteral(node.right())) return differ(left, right, "==");
        // Determine RHS type
        final var rhs = infer(node.right());
        if (CTypes.is("set", rhs)) {
          final var element = infer(node.left());
          return "safe_set_contains(" + right + ", " + wrap(left, element) + ")";
        }
        if (CTypes.is("map", rhs)) {
          final var key = keyed(rhs);
          if (isIntegerKeyed(key)) {
            return "(safe_map_find_ikey(" + right + ", " + left + ") != NULL)";
          }
          if (isFloatKeyed(key)) {
            return "(safe_map_find_fkey(" + right + ", " + left + ") != NULL)";
          }
          return "(safe_map_find(" + right + ", " + left + ") != NULL)";
        }
        if ("string".equals(rhs)) {
          return "(safe_string_find(" + right + ", " + left + ", 0) >= 0)";
        }
        // List: dispatch based on element type
        final var element = infer(node.left());
        if ("string".equals(element)) {
          return "safe_list_contains_str(" + right + ", " + left + ")";
        }
        if ("float".equals(element)) {
          return "safe_list_contains_float(" + right + ", " + left + ")";
        }
        return "safe_list_contains_int(" + right + ", " + left + ")";
      }
      case "==", "!=" -> {
        if (isStringLike(node.left()) || isStringLike(node.right())) {
          if (op.equals("==")) {
            return "safe_string_same(" + left + ", " + right + ")";
          } else {
            return "(!safe_string_same(" + left + ", " + right + "))";
          }
        }
      }
      default -> {
        // Other operators handled by the fall-through code below.
      }
    }

    if ("bytes".equals(infer(node.left())) && List.of("<", "<=", ">", ">=").contains(op)) {
      return "(safe_bytes_compare(" + left + ", " + right + ") " + op + " 0)";
    }

    final var lhs = infer(node.left());
    final var rhs = infer(node.right());
    if ("float".equals(lhs) || "float".equals(rhs)) {
      return switch (op) {
        case "/" -> "safe_float_div(" + left + ", " + right + ")";
        case "+", "-", "*" -> "(" + left + " " + op + " " + right + ")";
          // Numbers of different types are never equal.
        case "==", "!=" ->
            "float".equals(lhs) && "float".equals(rhs)
                ? "(safe_float_order(" + left + ", " + right + ") " + op + " 0)"
                : differ(left, right, op);
        default -> "(safe_float_order(" + left + ", " + right + ") " + op + " 0)";
      };
    }
    final var natural = "uint".equals(lhs) || "uint".equals(rhs);
    if (natural && !lhs.equals(rhs) && List.of("==", "!=").contains(op)) {
      return differ(left, right, op);
    }
    final var first = natural && !"uint".equals(lhs) ? "safe_uint_check(" + left + ")" : left;
    final var second = natural && !"uint".equals(rhs) ? "safe_uint_check(" + right + ")" : right;
    final var prefix = natural ? "safe_uint_" : "safe_int_";
    return switch (op) {
      case "+" -> prefix + "add(" + first + ", " + second + ")";
      case "-" -> prefix + "sub(" + first + ", " + second + ")";
      case "*" -> prefix + "mul(" + first + ", " + second + ")";
      case "/" -> prefix + "div(" + first + ", " + second + ")";
      case "%" -> prefix + "mod(" + first + ", " + second + ")";
      case "<<" -> prefix + "shl(" + first + ", " + right + ")";
      case ">>" -> prefix + "shr(" + first + ", " + right + ")";
      case "&", "|", "^" -> "(" + first + " " + op + " " + second + ")";
      default -> "((int64_t)" + left + " " + op + " (int64_t)" + right + ")";
    };
  }

  private static String differ(final String left, final String right, final String operator) {
    return "((void)" + left + ", (void)" + right + ", " + "!=".equals(operator) + ")";
  }

  /** True if the operands have to be compared or combined as generic values. */
  private boolean generic(final BinaryExpressionNode node) {
    final var left = infer(node.left());
    final var right = infer(node.right());
    return switch (node.operator()) {
      case "&&", "||" -> false;
      case "==", "!=" ->
          CTypes.variable(left)
              || CTypes.variable(right)
              || ownership.isCompound(left)
              || ownership.isCompound(right);
      case "in" ->
          CTypes.variable(left) || ownership.isManaged(right) || ownership.isCompound(left);
      default -> CTypes.variable(left) || CTypes.variable(right);
    };
  }

  private String operate(final BinaryExpressionNode node) {
    final var op = node.operator();
    final var text = "string".equals(infer(node));
    return ownership.inspect(
        List.of(node.left(), node.right()),
        views -> {
          final var operands = views.getFirst() + ", " + views.getLast() + ")";
          return switch (op) {
            case "==" -> "safe_generic_equals(" + operands;
            case "!=" -> "!safe_generic_equals(" + operands;
            case "<", ">", "<=", ">=" -> "(safe_generic_compare(" + operands + " " + op + " 0)";
            case "in" -> "safe_generic_in(" + operands;
            case "<<" -> "safe_generic_operate('l', " + operands;
            case ">>" -> "safe_generic_operate('r', " + operands;
            default ->
                text
                    ? "(char*)safe_generic_operate('+', " + operands + ".slot"
                    : "safe_generic_operate('" + op + "', " + operands;
          };
        });
  }

  @Override
  public String visitUnaryExpression(final UnaryExpressionNode node) {
    final var op = node.operator();
    if ("-".equals(op) && CTypes.variable(infer(node.operand()))) {
      return "safe_generic_negate(" + node.operand().accept(this) + ")";
    }
    if ("~".equals(op) && CTypes.variable(infer(node.operand()))) {
      return "safe_generic_complement(" + node.operand().accept(this) + ")";
    }
    final var operand = ownership.value(node.operand(), "boolean");

    // Bitwise NOT — cast to int64_t to match SAFE int semantics
    if ("~".equals(op)) {
      final var complement = "(~(int64_t)" + operand + ")";
      return "uint".equals(infer(node.operand())) ? "(" + complement + " & INT64_MAX)" : complement;
    }
    if ("-".equals(op) && "int".equals(infer(node.operand()))) {
      return "safe_int_sub(0, " + operand + ")";
    }
    if ("-".equals(op) && "uint".equals(infer(node.operand()))) {
      return "safe_uint_negate(" + operand + ")";
    }

    return "(" + op + operand + ")";
  }

  @Override
  public String visitIfExpression(final IfExpressionNode node) {
    final var condition = ownership.value(node.condition(), "boolean");
    if (node.hasOtherwise()) {
      final var then = ownership.arm(node, node.then());
      final var otherwise = ownership.arm(node, node.otherwise());
      return "((" + condition + ") ? (" + then + ") : (" + otherwise + "))";
    }
    return render(node);
  }

  @Override
  public String visitCaseExpression(final CaseExpressionNode node) {
    return cases.compile(node);
  }

  @Override
  public String visitCaseBranch(final CaseBranchNode node) {
    return "";
  }

  @Override
  public String visitFunctionCall(final FunctionCallNode node) {
    // The arguments determine the types of the parameters of lambdas, so this comes first.
    final var type = infer(node);
    final var code = calls.compile(node);
    final var function = callee(node);
    if (function == null || type == null) return code;
    return generics.convert(code, CTypes.text(function.returns()), type);
  }

  private String resolve(final String name, final List<ASTNode> arguments) {
    return gatedResolve(name, arguments);
  }

  @Override
  public String visitVariableReference(final VariableReferenceNode node) {
    final var enumeration = registry != null ? registry.owner(node) : null;
    if (enumeration != null) {
      return enumeration.name() + "_" + node.parts().getFirst() + "_new()";
    }

    // Module variable reference via prefix (colon syntax): mod:var
    if (node.hasPrefix() && modules.contains(node.prefix())) {
      final var name = node.parts().getFirst();
      final var mangled = mangle(node.prefix(), name);
      final var function = registry.function(node.prefix(), name);
      if (function != null && !variables().containsKey(mangled)) {
        return reference(mangled, mangled, function);
      }
      final var owner = registry.variant(node.prefix(), name);
      if (owner != null && !variables().containsKey(mangled)) {
        return owner.name() + "_" + name + "_new()";
      }
      return fields(mangled, node, 1);
    }

    final var parts = node.parts();

    // Module variable reference via dot syntax: math.PI -> safe__math_PI
    // A variable hides a module of the same name.
    if (registry != null && registry.isQualified(node)) {
      return fields(mangle(parts.getFirst(), parts.get(1)), node, 2);
    }

    // Function reference: name used as value, not called
    if (parts.size() == 1) {
      final var name = parts.getFirst();
      if (!variables().containsKey(name)) {
        final var mangled = currentModule() != null ? mangle(currentModule(), name) : null;
        if (functions.containsKey(mangled)) {
          return reference(mangled, mangled, functions.get(mangled));
        }
        if (functions.containsKey(name)) {
          return reference(name, mangleFunction(name), functions.get(name));
        }
      }
      // No-arg enum variant reference (e.g., None, Red)
      if (!variables().containsKey(name)) {
        for (final var entry : enumerations.entrySet()) {
          for (final var variant : entry.getValue().variants()) {
            if (variant.name().equals(name) && !variant.hasFields()) {
              return entry.getKey() + "_" + name + "_new()";
            }
          }
        }
      }
    }

    // Intra-module constant reference: SIZE -> safe__page_SIZE
    if (currentModule() != null && parts.size() == 1) {
      final var mangled = mangle(currentModule(), parts.getFirst());
      if (variables().containsKey(mangled)) {
        return mangled;
      }
    }

    return fields(mangle(parts.getFirst()), node, 1);
  }

  /**
   * The value of {@code reference}, whose parts before {@code start} are the variable {@code root}.
   */
  private String fields(final String root, final VariableReferenceNode reference, final int start) {
    final var parts = reference.parts();
    final var types = registry != null ? registry.read(reference) : null;
    var code = root;
    if (types != null && start == 1 && !reference.hasPrefix()) {
      final var declared = variables().get(parts.getFirst());
      code = ownership.field(code, declared, CTypes.text(types.getFirst()));
    }
    for (int i = start; i < parts.size(); i++) {
      code = code + "." + mangle(parts.get(i));
      if (types == null) continue;
      final var declared = structFieldType(CTypes.text(types.get(i - 1)), parts.get(i));
      code = ownership.field(code, declared, CTypes.text(types.get(i)));
    }
    return code;
  }

  /** True if {@code node} reads a field and converts it to a new value of another type. */
  private boolean isConverted(final ASTNode node) {
    final var types = registry != null ? registry.read(node) : null;
    return types != null && COwnership.isConverted(source(node), CTypes.text(types.getLast()));
  }

  /** The declared type of the field or variable that {@code node} reads, or null. */
  private String source(final ASTNode node) {
    if (node instanceof FieldAccessNode access) {
      return structFieldType(infer(access.receiver()), access.field());
    }
    if (!(node instanceof VariableReferenceNode reference)) return null;
    final var parts = reference.parts();
    if (parts.size() == 1) return variables().get(parts.getFirst());
    final var owner = registry.read(node).get(parts.size() - 2);
    return structFieldType(CTypes.text(owner), parts.getLast());
  }

  @Override
  public String visitObjectCreation(final ObjectCreationNode node) {
    final var assignments = node.fields();
    final var values = new ArrayList<String>();
    for (final var assignment : assignments) {
      final var declared = structFieldType(node.type(), assignment.field());
      values.add(
          declared != null
              ? ownership.own(assignment.value(), declared)
              : ownership.own(assignment.value()));
    }
    return ownership.ordered(
        assignments.stream().map(FieldAssignmentNode::value).toList(),
        values,
        parts -> {
          final var fields = new StringJoiner(", ", "(" + node.type() + "){", "}");
          for (int i = 0; i < parts.size(); i++) {
            fields.add("." + mangle(assignments.get(i).field()) + " = " + parts.get(i));
          }
          return fields.toString();
        });
  }

  @Override
  public String visitFieldAssignment(final FieldAssignmentNode node) {
    return "." + mangle(node.field()) + " = " + node.value().accept(this);
  }

  /** The declared SAFE type of {@code field} in struct {@code structType}, or null. */
  private String structFieldType(final String structType, final String field) {
    final var struct = structs.get(structType);
    if (struct == null) return null;
    for (final var declared : struct.fields()) {
      if (declared.name().equals(field)) return CTypes.text(declared.type());
    }
    return null;
  }

  /** A constructor for an empty collection that knows what its elements are, or null. */
  private String empty(final String type) {
    if (type == null) return null;
    if (ownership.isManaged(type)) {
      if (type.startsWith("list<")) return "safe_list_new()";
      if (type.startsWith("map<")) return "safe_map_new()";
      return type.startsWith("set<") ? "safe_set_new()" : null;
    }
    if (type.startsWith("map<")) {
      final var key = safeKindOf(keyed(type));
      final var value = ownership.kind(valued(type));
      return "0".equals(key) && "0".equals(value)
          ? "safe_map_new()"
          : "safe_map_new_typed(" + key + ", " + value + ")";
    }
    if (type.startsWith("list<")) {
      final var kind = ownership.kind(inner(type));
      return "0".equals(kind) ? "safe_list_new()" : "safe_list_new_typed(" + kind + ")";
    }
    if (type.startsWith("set<")) {
      final var kind = safeKindOf(type.substring(4, type.length() - 1).trim());
      return "0".equals(kind) ? "safe_set_new()" : "safe_set_new_typed(" + kind + ")";
    }
    return null;
  }

  @Override
  public String visitLiteral(final LiteralNode node) {
    return switch (node) {
      case LiteralNode.IntLiteral i -> Long.toString(i.value());
      case LiteralNode.UintLiteral u -> Long.toString(u.value());
      case LiteralNode.FloatLiteral f -> Double.toString(f.value());
      case LiteralNode.BoolLiteral b -> b.value() ? "true" : "false";
      case LiteralNode.StringLiteral s -> text(s.value());
    };
  }

  @Override
  public String visitListLiteral(final ListLiteralNode node) {
    return collections.list(node);
  }

  @Override
  public String visitMapLiteral(final MapLiteralNode node) {
    return collections.map(node);
  }

  @Override
  public String visitMapEntry(final MapEntryNode node) {
    return "";
  }

  @Override
  public String visitAssert(final AssertNode node) {
    final var builder = new StringBuilder();
    builder.append("if (!(").append(ownership.value(node.condition(), "boolean")).append(")) { ");

    if (node.hasMessage()) {
      builder.append("const char* __msg__ = ").append(render(node.message())).append("; ");
      builder.append("safe_fail_text(\"\", __msg__, \"%s\", \"\"); ");
    } else {
      builder.append("safe_fail(\"Assertion failed\"); ");
    }

    builder.append("}");
    return builder.toString();
  }

  @Override
  public String visitIndexAccess(final IndexAccessNode node) {
    return indexing.access(node);
  }

  @Override
  public String visitIndexAssignment(final IndexAssignmentNode node) {
    return indexing.assignment(node);
  }

  private String tuple(final String type, final ASTNode index) {
    // tuple<int, string, float> — extract the Nth type parameter
    if (type.startsWith("tuple<") && type.endsWith(">")) {
      final var inner = type.substring(6, type.length() - 1);
      final var parts = split(inner);
      if (index instanceof LiteralNode.IntLiteral literal) {
        final var position = (int) literal.value();
        if (position >= 0 && position < parts.size()) {
          return parts.get(position).trim();
        }
      }
      // Fallback: return first element type
      if (!parts.isEmpty()) return parts.getFirst().trim();
    }
    return "int";
  }

  private List<String> split(final String inner) {
    // Split on commas, respecting angle bracket nesting
    final var result = new ArrayList<String>();
    int depth = 0;
    int start = 0;
    for (int i = 0; i < inner.length(); i++) {
      final var ch = inner.charAt(i);
      if (ch == '<') depth++;
      else if (ch == '>') depth--;
      else if (ch == ',' && depth == 0) {
        result.add(inner.substring(start, i));
        start = i + 1;
      }
    }
    result.add(inner.substring(start));
    return result;
  }

  private String inner(final String type) {
    if (type != null && type.startsWith("list<") && type.endsWith(">")) {
      return type.substring(5, type.length() - 1);
    }
    return "int";
  }

  private String valued(final String type) {
    if (type == null || !type.startsWith("map<") || !type.endsWith(">")) {
      return "int";
    }
    final var inner = type.substring(4, type.length() - 1);
    final var comma = comma(inner);
    if (comma >= 0) {
      return inner.substring(comma + 1).trim();
    }
    return "int";
  }

  private String keyed(final String type) {
    if (type == null || !type.startsWith("map<") || !type.endsWith(">")) {
      return "string";
    }
    final var inner = type.substring(4, type.length() - 1);
    final var comma = comma(inner);
    if (comma >= 0) {
      return inner.substring(0, comma).trim();
    }
    return "string";
  }

  private int comma(final String text) {
    int depth = 0;
    for (int i = 0; i < text.length(); i++) {
      final var c = text.charAt(i);
      if (c == '<') depth++;
      else if (c == '>') depth--;
      else if (c == ',' && depth == 0) return i;
    }
    return -1;
  }

  private boolean isIntegerKeyed(final String key) {
    return "int".equals(key) || "uint".equals(key) || "boolean".equals(key);
  }

  private boolean isFloatKeyed(final String key) {
    return "float".equals(key);
  }

  private String putter(final String key) {
    if (isIntegerKeyed(key)) return "safe_map_ikey_put_";
    if (isFloatKeyed(key)) return "safe_map_fkey_put_";
    return "safe_map_put_";
  }

  private String getter(final String key) {
    if (isIntegerKeyed(key)) return "safe_map_ikey_get_";
    if (isFloatKeyed(key)) return "safe_map_fkey_get_";
    return "safe_map_get_";
  }

  // ---- Recursive value stringification (matches the interpreter's SAFEValue.asString) ----

  private static boolean isFunction(final String type) {
    return type.startsWith("fn<") || "fn".equals(type);
  }

  /** True for types whose text C cannot print directly. */
  private boolean stringifiable(final String type) {
    if (type == null) return false;
    return CTypes.variable(type)
        || type.startsWith("list<")
        || type.startsWith("tuple<")
        || "tuple".equals(type)
        || type.startsWith("map<")
        || type.startsWith("set<")
        || isFunction(type)
        || enumerations.containsKey(type)
        || structs.containsKey(type);
  }

  /**
   * A C expression of type {@code char*} rendering {@code expr} (whose SAFE type is {@code type})
   * exactly as the interpreter's {@code SAFEValue.asString}. Compound types delegate to a recursive
   * helper function generated once and spliced into the output.
   */
  private String stringify(final String expr, final String known) {
    final var type = CTypes.filled(known);
    if ("bytes".equals(type)) return "safe_bytes_hex(" + expr + ")";
    if (type == null) return "({ (void)(" + expr + "); " + text("void") + "; })";
    if (ownership.isManaged(type) && !type.startsWith("tuple<")) {
      return "safe_generic_text(" + generics.view(expr, type) + ")";
    }
    switch (type) {
      case "int":
        return "safe_string_val(" + expr + ")";
      case "uint":
        return "safe_string_val_uint(" + expr + ")";
      case "float":
        return "safe_string_val_float(" + expr + ")";
      case "boolean":
        return "safe_string_val_bool(" + expr + ")";
      case "string":
        return "(char*)safe_retain(" + expr + ")";
      case "void":
        return "({ (void)(" + expr + "); " + text("void") + "; })";
      default:
        break;
    }
    if (type.startsWith("list<")) return ensureListStr(type) + "(" + expr + ")";
    if (type.startsWith("tuple<") || "tuple".equals(type))
      return ensureTupleStr(type) + "(" + expr + ")";
    if (type.startsWith("map<")) return ensureMapStr(type) + "(" + expr + ")";
    if (type.startsWith("set<")) return ensureSetStr(type) + "(" + expr + ")";
    if (isFunction(type)) return "((void)(" + expr + "), " + text("fn") + ")";
    if (enumerations.containsKey(type)) return ensureEnumStr(type) + "(" + expr + ")";
    if (structs.containsKey(type)) return ensureStructStr(type) + "(" + expr + ")";
    return "safe_string_val(" + expr + ")";
  }

  /** Sanitize a SAFE type string into a valid C identifier suffix. */
  private String typeId(final String type) {
    final var builder = new StringBuilder();
    for (int i = 0; i < type.length(); i++) {
      final var c = type.charAt(i);
      builder.append(Character.isLetterOrDigit(c) ? c : '_');
    }
    return builder.toString();
  }

  /**
   * C expression reading element {@code index} of {@code container} (a SAFEList*) as type {@code
   * t}.
   */
  private String readElement(final String container, final String index, final String t) {
    return ownership.unpack("((void**)" + container + "->data)[" + index + "]", t);
  }

  private String ensureListStr(final String type) {
    final var elem = inner(type);
    return stringifier(
        type,
        "SAFEList* xs",
        body -> {
          body.append("  safe_builder_add(&__b, \"[\");\n");
          body.append("  for (int64_t __i = 0; __i < safe_list_len(xs); __i++) {\n");
          body.append("    if (__i > 0) safe_builder_add(&__b, \", \");\n");
          body.append("    ")
              .append(translate(elem))
              .append(" __e = ")
              .append(readElement("xs", "__i", elem))
              .append(";\n");
          part(body, "__e", elem);
          body.append("  }\n");
          body.append("  safe_builder_add(&__b, \"]\");\n");
        });
  }

  /**
   * The name of the function that creates the text of a value of {@code type}. {@code body} emits
   * the calls that add the parts to the builder {@code __b}.
   */
  private String stringifier(
      final String type, final String parameter, final Consumer<StringBuilder> body) {
    final var existing = stringifiers.get(type);
    if (existing != null) return existing;
    final var name = "safe_str__" + typeId(type);
    stringifiers.put(type, name);
    final var signature = "static char* " + name + "(" + parameter + ")";
    stringifierDecls.add(signature + ";");
    final var builder = new StringBuilder(signature);
    builder.append(" {\n  SAFEBuilder __b = safe_builder_new();\n");
    body.accept(builder);
    builder.append("  return safe_builder_finish(&__b);\n}");
    stringifierDefs.add(builder.toString());
    return name;
  }

  /** Add the text of the value {@code code} of {@code type} to the builder of a stringifier. */
  private void part(final StringBuilder body, final String code, final String type) {
    body.append("  safe_builder_take(&__b, ").append(stringify(code, type)).append(");\n");
  }

  /** Add {@code text} to the builder of a stringifier. */
  private static void label(final StringBuilder body, final String text) {
    body.append("  safe_builder_add(&__b, \"").append(text).append("\");\n");
  }

  private String ensureTupleStr(final String type) {
    final var elements =
        type.startsWith("tuple<")
            ? split(type.substring(6, type.length() - 1))
            : new ArrayList<String>();
    return stringifier(
        type,
        "SAFETuple t",
        body -> {
          label(body, "(");
          for (int i = 0; i < elements.size(); i++) {
            final var element = elements.get(i).trim();
            if (i > 0) label(body, ", ");
            part(body, unwrap("t.elements[" + i + "]", element), element);
          }
          label(body, ")");
        });
  }

  private String ensureMapStr(final String type) {
    return stringifier(
        type,
        "SAFEMap* m",
        body -> {
          label(body, "{");
          body.append(
              "  for (SAFEMapEntry* __e = m ? m->head : NULL; __e; __e = __e->order_next) {\n");
          body.append("    if (__e != m->head) safe_builder_add(&__b, \", \");\n");
          part(body, mapKey(keyed(type)), keyed(type));
          label(body, ": ");
          part(body, mapValue(valued(type)), valued(type));
          body.append("  }\n");
          label(body, "}");
        });
  }

  private String ensureSetStr(final String type) {
    final var element = type.substring(4, type.length() - 1).trim();
    final var value =
        switch (element) {
          case "float" -> "set->data[__i].float_val";
          case "string" -> "set->data[__i].string_val";
          case "boolean" -> "set->data[__i].bool_val";
          case "uint" -> "set->data[__i].uint_val";
          default -> "set->data[__i].int_val";
        };
    return stringifier(
        type,
        "SAFESet* set",
        body -> {
          label(body, "#{");
          body.append("  for (int64_t __i = 0; __i < safe_set_len(set); __i++) {\n");
          body.append("    if (__i > 0) safe_builder_add(&__b, \", \");\n");
          part(body, value, element);
          body.append("  }\n");
          label(body, "}");
        });
  }

  private String mapKey(final String keyType) {
    return switch (keyType) {
      case "string" -> "__e->key.string_key";
      case "float" -> "__e->key.float_key";
      case "uint" -> "(uint64_t)__e->key.int_key";
      default -> "__e->key.int_key";
    };
  }

  private String mapValue(final String valueType) {
    switch (valueType) {
      case "string":
        return "__e->value.string_val";
      case "float":
        return "__e->value.float_val";
      case "boolean":
        return "__e->value.bool_val";
      case "uint":
        return "(uint64_t)__e->value.int_val";
      case "int":
        return "__e->value.int_val";
      default:
        break;
    }
    if (valueType.startsWith("list<")
        || valueType.startsWith("map<")
        || valueType.startsWith("set<")) {
      return "(" + translate(valueType) + ")__e->value.ptr_val";
    }
    if (ownership.isBoxed(valueType) || isHeapRc(valueType)) {
      return ownership.unpack("__e->value.ptr_val", valueType);
    }
    return "__e->value.int_val";
  }

  private String ensureStructStr(final String type) {
    final var self = recursive.contains(type) ? "v->" : "v.";
    final var fields = structs.get(type).fields();
    return stringifier(
        type,
        translate(type) + " v",
        body -> {
          label(body, UniqueName.show(type) + " { ");
          for (int i = 0; i < fields.size(); i++) {
            final var field = fields.get(i);
            label(body, (i == 0 ? "" : ", ") + field.name() + ": ");
            part(body, self + mangle(field.name()), CTypes.text(field.type()));
          }
          label(body, " }");
        });
  }

  private String ensureEnumStr(final String type) {
    final var self = recursive.contains(type) ? "v->" : "v.";
    return stringifier(
        type,
        translate(type) + " v",
        body -> {
          body.append("  switch (").append(self).append("tag) {\n");
          for (final var variant : enumerations.get(type).variants()) {
            final var fields = variant.fields();
            body.append("  case ").append(type).append("_").append(variant.name()).append(":\n");
            label(
                body, UniqueName.show(type) + "." + variant.name() + (fields.isEmpty() ? "" : "("));
            for (int i = 0; i < fields.size(); i++) {
              if (i > 0) label(body, ", ");
              part(body, self + "data." + variant.name() + "._" + i, CTypes.text(fields.get(i)));
            }
            if (!fields.isEmpty()) label(body, ")");
            body.append("  break;\n");
          }
          body.append("  }\n");
        });
  }

  private boolean isPointerType(final String type) {
    return type != null
        && (type.startsWith("list")
            || type.startsWith("map")
            || type.startsWith("set")
            || type.startsWith("tuple")
            || "bytes".equals(type));
  }

  @Override
  public String visitFieldAccess(final FieldAccessNode node) {
    final var type = structFieldType(infer(node.receiver()), node.field());
    return ownership.part(
        node.receiver(),
        node,
        receiver -> ownership.field(receiver + "." + mangle(node.field()), type, infer(node)));
  }

  @Override
  public String visitEnumDeclaration(final EnumDeclarationNode node) {
    return enums.generate(node);
  }

  @Override
  public String visitEnumVariant(final EnumVariantNode node) {
    return "";
  }

  @Override
  public String visitEnumPattern(final EnumPatternNode node) {
    return "";
  }

  @Override
  public String visitStringInterpolation(final StringInterpolationNode node) {
    final var builder = new StringBuilder();
    builder.append("({\n");
    indent++;

    indent(builder);
    builder.append("SAFEBuilder __interp__ = safe_builder_new();\n");

    for (final ASTNode part : node.parts()) {
      indent(builder);
      if (part instanceof LiteralNode.StringLiteral literal) {
        builder.append("safe_builder_take(&__interp__, ").append(text(literal.value()));
      } else {
        builder.append("safe_builder_take(&__interp__, ").append(render(part));
      }
      builder.append(");\n");
    }

    indent(builder);
    builder.append("safe_builder_finish(&__interp__);\n");

    indent--;
    indent(builder);
    builder.append("})");

    return builder.toString();
  }

  // Helper methods

  private String infer(final ASTNode node) {
    final var type = typeOverrides.get(node);
    if (type != null) return type;
    return inferer.infer(node);
  }

  private boolean isStringLike(final ASTNode node) {
    return inferer.isStringLike(node);
  }

  private String reference(
      final String name, final String target, final FunctionDeclarationNode declaration) {
    final var wrapper = "__ref_" + name;
    // Only generate wrapper once
    if (wrappers.stream().noneMatch(w -> w.contains(wrapper + "("))) {
      final var ctype = translate(CTypes.text(declaration.returns()));
      final var builder = new StringBuilder();
      builder.append("static ").append(ctype).append(" ").append(wrapper).append("(");
      final var params = declaration.parameters();
      for (int i = 0; i < params.size(); i++) {
        if (i > 0) builder.append(", ");
        builder
            .append(translate(CTypes.text(params.get(i).type())))
            .append(" __p")
            .append(i)
            .append("__");
      }
      if (!params.isEmpty()) builder.append(", ");
      builder.append("void* __ctx) {\n");
      builder.append("    return ").append(target).append("(");
      for (int i = 0; i < params.size(); i++) {
        if (i > 0) builder.append(", ");
        builder.append(ownership.retained("__p" + i + "__", CTypes.text(params.get(i).type())));
      }
      builder.append(");\n}");
      wrappers.add(builder.toString());
    }
    // Box the function-reference closure so it matches the SAFEClosure*
    // type that `fn<...>` translates to.
    return "safe_closure_box(safe_closure_new((void*)"
        + wrapper
        + ", NULL, "
        + declaration.parameters().size()
        + "))";
  }

  private List<String> params(final String type) {
    // fn<int, int, int> -> ["int", "int", "int"]
    if (type.startsWith("fn<") && type.endsWith(">")) {
      return split(type.substring(3, type.length() - 1)).stream()
          .map(String::trim)
          .collect(Collectors.toList());
    }
    return List.of();
  }

  private boolean isBooleanExpression(final ASTNode node) {
    if (node instanceof LiteralNode.BoolLiteral) {
      return true;
    }
    if (node instanceof VariableReferenceNode ref && ref.parts().size() == 1) {
      return "boolean".equals(variables().get(ref.parts().getFirst()));
    }
    if (node instanceof BinaryExpressionNode bin) {
      final var op = bin.operator();
      return "==".equals(op)
          || "!=".equals(op)
          || "<".equals(op)
          || "<=".equals(op)
          || ">".equals(op)
          || ">=".equals(op)
          || "&&".equals(op)
          || "||".equals(op)
          || "in".equals(op);
    }
    if (node instanceof UnaryExpressionNode unary) {
      return "!".equals(unary.operator());
    }
    if (node instanceof FunctionCallNode call) {
      final var type = infer(call);
      if (closure(call) || type != null) return "boolean".equals(type);
      final var name = call.name();
      return "starts".equals(name)
          || "ends".equals(name)
          || "matches".equals(name)
          || "isdir".equals(name)
          || "mkdir".equals(name)
          || "rmdir".equals(name)
          || "contains".equals(name)
          || "empty".equals(name)
          || "blank".equals(name)
          || "prime".equals(name);
    }
    if (node instanceof VariableReferenceNode || node instanceof FieldAccessNode) {
      return "boolean".equals(infer(node));
    }
    return false;
  }

  private String escape(final String s) {
    return StringEscapes.cString(s);
  }

  private String format(final ASTNode node) {
    return formatResolver().format(node);
  }

  private String specifier(final String type) {
    return formatResolver().specifier(type);
  }

  private void line(final String line) {
    indent(output);
    output.append(line).append("\n");
  }

  private void raw(final String text) {
    output.append(text);
    if (!text.isEmpty() && !text.endsWith("\n")) {
      output.append("\n");
    }
  }

  private void indent(final StringBuilder builder) {
    builder.append("    ".repeat(Math.max(0, indent)));
  }

  private static final class Frame {
    final boolean scoped;
    final FunctionDeclarationNode function;
    final String name;
    final Map<String, String> variables;
    String module;

    Frame(
        final boolean scoped,
        final FunctionDeclarationNode function,
        final String name,
        final Map<String, String> variables,
        final String module) {
      this.scoped = scoped;
      this.function = function;
      this.name = name;
      this.variables = variables;
      this.module = module;
    }
  }

  /** Adapter exposing the visitor's read-only state to {@link CTypeInferer}. */
  private final class InferAdapter implements CInferContext {
    @Override
    public Set<String> imported() {
      return imported;
    }

    @Override
    public boolean closure(final FunctionCallNode call) {
      return CCodeGenerator.this.closure(call);
    }

    @Override
    public Map<String, String> variables() {
      return CCodeGenerator.this.variables();
    }

    @Override
    public Map<String, TypeDeclarationNode> structs() {
      return structs;
    }

    @Override
    public Map<String, EnumDeclarationNode> enumerations() {
      return enumerations;
    }

    @Override
    public Map<String, FunctionDeclarationNode> functions() {
      return functions;
    }

    @Override
    public Map<ParameterNode, String> parameters() {
      return parameters;
    }

    @Override
    public Set<String> modules() {
      return modules;
    }

    @Override
    public ModuleRegistry registry() {
      return registry;
    }

    @Override
    public String currentModule() {
      return CCodeGenerator.this.currentModule();
    }

    @Override
    public String mangle(final String module, final String name) {
      return CCodeGenerator.this.mangle(module, name);
    }

    @Override
    public String valued(final String type) {
      return CCodeGenerator.this.valued(type);
    }

    @Override
    public String keyed(final String type) {
      return CCodeGenerator.this.keyed(type);
    }

    @Override
    public String inner(final String type) {
      return CCodeGenerator.this.inner(type);
    }

    @Override
    public String tuple(final String type, final ASTNode index) {
      return CCodeGenerator.this.tuple(type, index);
    }

    @Override
    public List<String> params(final String fnType) {
      return CCodeGenerator.this.params(fnType);
    }

    @Override
    public List<String> split(final String types) {
      return CCodeGenerator.this.split(types).stream().map(String::trim).toList();
    }
  }

  /**
   * Adapter exposing the visitor's recursive-enum set + type translator to {@link CEnumGenerator}.
   */
  private final class EnumAdapter implements CEnumContext {
    @Override
    public Set<String> recursive() {
      return recursive;
    }

    @Override
    public String translate(final String type) {
      return CCodeGenerator.this.translate(type);
    }

    @Override
    public boolean isHeapRc(final String type) {
      return CCodeGenerator.this.isHeapRc(type);
    }
  }

  /**
   * Adapter for {@link CCallCompiler}: function-call dispatch needs the widest context surface —
   * function/enum registries, scope, mangling, builtin resolver fallback, and the
   * chained-default-argument alias map.
   */
  private final class CallAdapter implements CCallContext {
    @Override
    public boolean closure(final FunctionCallNode call) {
      return CCodeGenerator.this.closure(call);
    }

    @Override
    public String emit(final ASTNode node) {
      return node.accept(CCodeGenerator.this);
    }

    @Override
    public String translate(final String type) {
      return CCodeGenerator.this.translate(type);
    }

    @Override
    public String infer(final ASTNode node) {
      return CCodeGenerator.this.infer(node);
    }

    @Override
    public List<String> params(final String fnType) {
      return CCodeGenerator.this.params(fnType);
    }

    @Override
    public Map<String, String> variables() {
      return CCodeGenerator.this.variables();
    }

    @Override
    public Map<String, FunctionDeclarationNode> functions() {
      return functions;
    }

    @Override
    public String owner(final FunctionCallNode call) {
      return inferer.owner(call);
    }

    @Override
    public Set<String> modules() {
      return modules;
    }

    @Override
    public Set<String> emitted() {
      return emitted;
    }

    @Override
    public ModuleRegistry registry() {
      return registry;
    }

    @Override
    public String currentModule() {
      return CCodeGenerator.this.currentModule();
    }

    @Override
    public String mangle(final String module, final String name) {
      return CCodeGenerator.this.mangle(module, name);
    }

    @Override
    public String mangle(final String name) {
      return CCodeGenerator.this.mangleFunction(name);
    }

    @Override
    public String resolveBuiltin(final String name, final List<ASTNode> arguments) {
      return gatedResolve(name, arguments);
    }

    @Override
    public String resolveLibrary(final String name, final List<ASTNode> arguments) {
      return library(name, arguments);
    }

    @Override
    public String argument(final FunctionCallNode call, final int index) {
      return ownership.argument(call, index);
    }
  }

  /**
   * Adapter for {@link CIndexCompiler}: index access/assignment needs map/list type-string
   * utilities + the current scope's variable map.
   */
  private final class IndexAdapter implements CIndexContext {
    @Override
    public String path(final List<String> parts) {
      return CCodeGenerator.this.path(parts);
    }

    @Override
    public String place(final List<String> parts) {
      return CCodeGenerator.this.place(parts);
    }

    @Override
    public boolean isConverted(final ASTNode node) {
      return CCodeGenerator.this.isConverted(node);
    }

    @Override
    public String convert(final String code, final String from, final String to) {
      return generics.convert(code, from, to);
    }

    @Override
    public String emit(final ASTNode node) {
      return node.accept(CCodeGenerator.this);
    }

    @Override
    public boolean isHeapRc(final String type) {
      return CCodeGenerator.this.isHeapRc(type);
    }

    @Override
    public String infer(final ASTNode node) {
      return CCodeGenerator.this.infer(node);
    }

    @Override
    public String translate(final String type) {
      return CCodeGenerator.this.translate(type);
    }

    @Override
    public String unwrap(final String code, final String type) {
      return CCodeGenerator.this.unwrap(code, type);
    }

    @Override
    public String inner(final String type) {
      return CCodeGenerator.this.inner(type);
    }

    @Override
    public String valued(final String type) {
      return CCodeGenerator.this.valued(type);
    }

    @Override
    public String keyed(final String type) {
      return CCodeGenerator.this.keyed(type);
    }

    @Override
    public String tuple(final String type, final ASTNode index) {
      return CCodeGenerator.this.tuple(type, index);
    }

    @Override
    public String putter(final String key) {
      return CCodeGenerator.this.putter(key);
    }

    @Override
    public String getter(final String key) {
      return CCodeGenerator.this.getter(key);
    }
  }

  /**
   * Adapter for {@link CCaseCompiler}: pattern matching needs to bind variables into the current
   * scope and look up enum metadata.
   */
  private final class CaseAdapter implements CCaseContext {
    @Override
    public boolean isPartial(final CaseExpressionNode node) {
      return registry != null && registry.isPartial(node);
    }

    @Override
    public EnumDeclarationNode owner(final EnumPatternNode pattern) {
      return registry != null ? registry.owner(pattern) : null;
    }

    @Override
    public String emit(final ASTNode node) {
      return node.accept(CCodeGenerator.this);
    }

    @Override
    public String user(final String name) {
      return mangler.user(name);
    }

    @Override
    public String infer(final ASTNode node) {
      return CCodeGenerator.this.infer(node);
    }

    @Override
    public String translate(final String type) {
      return CCodeGenerator.this.translate(type);
    }

    @Override
    public Map<String, String> variables() {
      return CCodeGenerator.this.variables();
    }

    @Override
    public Map<String, EnumDeclarationNode> enumerations() {
      return enumerations;
    }

    @Override
    public Set<String> recursive() {
      return recursive;
    }
  }

  /**
   * Adapter for {@link CForCompiler}: for-loop emission needs scope binding + the same
   * emit/infer/predicates as the collection emitter.
   */
  private final class ForAdapter implements CForContext {

    @Override
    public String emit(final ASTNode node) {
      return node.accept(CCodeGenerator.this);
    }

    @Override
    public String user(final String name) {
      return mangler.user(name);
    }

    @Override
    public String infer(final ASTNode node) {
      return CCodeGenerator.this.infer(node);
    }

    @Override
    public String translate(final String type) {
      return CCodeGenerator.this.translate(type);
    }

    @Override
    public String keyed(final String type) {
      return CCodeGenerator.this.keyed(type);
    }

    @Override
    public Map<String, String> variables() {
      return CCodeGenerator.this.variables();
    }

    @Override
    public void indent(final StringBuilder builder) {
      CCodeGenerator.this.indent(builder);
    }

    @Override
    public void indentInc() {
      indent++;
    }

    @Override
    public void indentDec() {
      indent--;
    }
  }

  /**
   * Adapter for {@link CCollectionEmitter}: collection literal emission needs the same type-aware
   * emit/infer/wrap/predicates plus the visitor's mutable indent counter.
   */
  private final class CollectionAdapter implements CCollectionContext {
    @Override
    public String emit(final ASTNode node) {
      return node.accept(CCodeGenerator.this);
    }

    @Override
    public String infer(final ASTNode node) {
      return CCodeGenerator.this.infer(node);
    }

    @Override
    public String wrap(final String code, final String type) {
      return CCodeGenerator.this.wrap(code, type);
    }

    @Override
    public String keyed(final String type) {
      return CCodeGenerator.this.keyed(type);
    }

    @Override
    public String valued(final String type) {
      return CCodeGenerator.this.valued(type);
    }

    @Override
    public String inner(final String type) {
      return CCodeGenerator.this.inner(type);
    }

    @Override
    public String safeKindOf(final String type) {
      return CCodeGenerator.this.safeKindOf(type);
    }

    @Override
    public String putter(final String key) {
      return CCodeGenerator.this.putter(key);
    }

    @Override
    public void indent(final StringBuilder builder) {
      CCodeGenerator.this.indent(builder);
    }

    @Override
    public void indentInc() {
      indent++;
    }

    @Override
    public void indentDec() {
      indent--;
    }
  }

  /** Adapter for {@link CGenerics}. */
  private final class GenericAdapter implements CGenericContext {
    @Override
    public String translate(final String type) {
      return CCodeGenerator.this.translate(type);
    }

    @Override
    public String stringify(final String code, final String type) {
      return CCodeGenerator.this.stringify(code, type);
    }

    @Override
    public String user(final String name) {
      return mangler.user(name);
    }

    @Override
    public List<String> params(final String type) {
      return CCodeGenerator.this.params(type);
    }

    @Override
    public List<String> split(final String types) {
      return CCodeGenerator.this.split(types);
    }

    @Override
    public Map<String, TypeDeclarationNode> structs() {
      return structs;
    }

    @Override
    public Map<String, EnumDeclarationNode> enumerations() {
      return enumerations;
    }

    @Override
    public void define(final String declaration, final String definition) {
      if (!declaration.isEmpty()) stringifierDecls.add(declaration);
      stringifierDefs.add(definition);
    }
  }

  /** Adapter for {@link COwnership}. */
  private final class OwnershipAdapter implements COwnershipContext {
    @Override
    public String render(final ASTNode node) {
      return CCodeGenerator.this.render(node);
    }

    @Override
    public boolean closure(final FunctionCallNode call) {
      return CCodeGenerator.this.closure(call);
    }

    @Override
    public String emit(final ASTNode node) {
      return CCodeGenerator.this.emit(node);
    }

    @Override
    public void bind(final ASTNode node, final String name) {
      if (name == null) emitOverrides.remove(node);
      else emitOverrides.put(node, name);
    }

    @Override
    public boolean isBound(final ASTNode node) {
      return emitOverrides.containsKey(node);
    }

    @Override
    public String infer(final ASTNode node) {
      return CCodeGenerator.this.infer(node);
    }

    @Override
    public String translate(final String type) {
      return CCodeGenerator.this.translate(type);
    }

    @Override
    public String user(final String name) {
      return mangler.user(name);
    }

    @Override
    public boolean isHeap(final String type) {
      return isHeapRc(type);
    }

    @Override
    public String kind(final String type) {
      return safeKindOf(type);
    }

    @Override
    public String empty(final String type) {
      return CCodeGenerator.this.empty(type);
    }

    @Override
    public String inner(final String type) {
      return CCodeGenerator.this.inner(type);
    }

    @Override
    public Map<String, TypeDeclarationNode> structs() {
      return structs;
    }

    @Override
    public Map<String, EnumDeclarationNode> enumerations() {
      return enumerations;
    }

    @Override
    public boolean isConverted(final ASTNode node) {
      return CCodeGenerator.this.isConverted(node);
    }

    @Override
    public boolean isConstructor(final VariableReferenceNode reference) {
      if (reference.parts().size() != 1) return false;
      final var name = reference.parts().getFirst();
      if (reference.hasPrefix()) {
        return modules.contains(reference.prefix())
            && registry.function(reference.prefix(), name) != null
            && !variables().containsKey(mangle(reference.prefix(), name));
      }
      if (variables().containsKey(name)) return false;
      return functions.containsKey(name)
          || currentModule() != null && functions.containsKey(mangle(currentModule(), name))
          || isVariant(name);
    }

    @Override
    public FunctionDeclarationNode callee(final FunctionCallNode call) {
      return CCodeGenerator.this.callee(call);
    }

    @Override
    public String convert(final String code, final String from, final String to) {
      return generics.convert(code, from, to);
    }

    @Override
    public String view(final String place, final String type) {
      return generics.view(place, type);
    }

    @Override
    public String describe(final String type) {
      return generics.describe(type);
    }

    @Override
    public void expect(final LambdaNode lambda, final String type) {
      if (type != null && lambda.parameters().stream().noneMatch(parameters::containsKey)) {
        inferer.expect(lambda, type);
      }
    }

    @Override
    public String payload(final FunctionCallNode call, final int index) {
      if (CCodeGenerator.this.closure(call)) return null;
      final var declaration = enumerations.get(inferer.owner(call));
      if (declaration == null) return null;
      return declaration.variants().stream()
          .filter(variant -> variant.name().equals(call.name()))
          .filter(variant -> index < variant.fields().size())
          .map(variant -> CTypes.text(variant.fields().get(index)))
          .findFirst()
          .orElse(null);
    }
  }

  /**
   * Adapter for {@link CBuiltinResolver}: gives the builtin dispatch helper read-only access to
   * type inference, recursive emit, value wrapping, and the format helpers.
   */
  private final class BuiltinAdapter implements CBuiltinContext {
    @Override
    public String emit(final ASTNode node) {
      return CCodeGenerator.this.emit(node);
    }

    @Override
    public String own(final ASTNode node) {
      return ownership.own(node);
    }

    @Override
    public String release(final String value, final String type) {
      return ownership.release(value, type);
    }

    @Override
    public boolean isTemporary(final ASTNode node) {
      return ownership.isTemporary(node);
    }

    @Override
    public String kind(final String type) {
      return safeKindOf(type);
    }

    @Override
    public String render(final ASTNode node) {
      return CCodeGenerator.this.render(node);
    }

    @Override
    public String infer(final ASTNode node) {
      return CCodeGenerator.this.infer(node);
    }

    @Override
    public String append(final List<ASTNode> arguments) {
      return ownership.append(arguments);
    }

    @Override
    public String wrap(final String code, final String type) {
      return CCodeGenerator.this.wrap(code, type);
    }

    @Override
    public String valued(final String type) {
      return CCodeGenerator.this.valued(type);
    }

    @Override
    public String keyed(final String type) {
      return CCodeGenerator.this.keyed(type);
    }

    @Override
    public boolean isCompound(final String type) {
      return ownership.isCompound(type);
    }

    @Override
    public boolean isIntegerKeyed(final String key) {
      return CCodeGenerator.this.isIntegerKeyed(key);
    }

    @Override
    public boolean isFloatKeyed(final String key) {
      return CCodeGenerator.this.isFloatKeyed(key);
    }

    @Override
    public String format(final ASTNode node) {
      return CCodeGenerator.this.format(node);
    }

    @Override
    public boolean isBooleanExpression(final ASTNode node) {
      return CCodeGenerator.this.isBooleanExpression(node);
    }

    @Override
    public String escape(final String text) {
      return CCodeGenerator.this.escape(text);
    }

    @Override
    public String text(final String value) {
      return CCodeGenerator.this.text(value);
    }

    @Override
    public boolean stringifiable(final String type) {
      return CCodeGenerator.this.stringifiable(type);
    }

    @Override
    public String stringify(final String code, final String type) {
      return CCodeGenerator.this.stringify(code, type);
    }
  }

  /** Adapter exposing CCodeGenerator's translate/struct state to {@link CBoxing}. */
  private final class BoxingAdapter implements CBoxingContext {
    @Override
    public String translate(final String type) {
      return CCodeGenerator.this.translate(type);
    }

    @Override
    public boolean isHeap(final String type) {
      return isHeapRc(type);
    }
  }
}
