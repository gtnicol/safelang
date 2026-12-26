package io.safelang.scripting;

import io.safelang.ModuleRegistry;
import io.safelang.SAFEException;
import io.safelang.SafeFrontend;
import io.safelang.analyzer.SemanticException;
import io.safelang.ast.ProgramNode;
import io.safelang.compiler.CompilerFrontEnd;
import io.safelang.interpreter.ExitException;
import io.safelang.interpreter.Interpreter;
import io.safelang.interpreter.InterpreterException;
import io.safelang.parser.ParserException;
import io.safelang.parser.SAFEParser;
import io.safelang.runtime.Limits;
import io.safelang.runtime.SAFEValue;
import java.io.IOException;
import java.io.Reader;
import java.util.*;
import javax.script.*;

public class SAFEScriptEngine extends AbstractScriptEngine implements Compilable {

  private final SAFEScriptEngineFactory factory;

  SAFEScriptEngine(final SAFEScriptEngineFactory factory) {
    this.factory = factory;
  }

  static SAFEValue convert(final Object value) {
    switch (value) {
      case null -> {
        return SAFEValue.ofVoid();
      }
      case SAFEValue safeValue -> {
        return safeValue;
      }
      case Integer i -> {
        return SAFEValue.ofInt(i);
      }
      case Long l -> {
        return SAFEValue.ofInt(l);
      }
      case Double v -> {
        return SAFEValue.ofFloat(v);
      }
      case Float v -> {
        return SAFEValue.ofFloat(v);
      }
      case String s -> {
        return SAFEValue.ofString(s);
      }
      case Boolean b -> {
        return SAFEValue.ofBoolean(b);
      }
      case byte[] bytes -> {
        return SAFEValue.ofBytes(bytes.clone());
      }
      case Set<?> objects -> {
        final var items = new LinkedHashSet<SAFEValue>();
        for (final var item : objects) {
          items.add(convert(item));
        }
        return SAFEValue.ofSet(items);
      }
      case List<?> objects -> {
        final var items = new ArrayList<SAFEValue>();
        for (final var item : objects) {
          items.add(convert(item));
        }
        return SAFEValue.ofList(items);
      }
      case Map<?, ?> map1 -> {
        final var map = new LinkedHashMap<SAFEValue, SAFEValue>();
        for (final var entry : map1.entrySet()) {
          map.put(convert(entry.getKey()), convert(entry.getValue()));
        }
        return SAFEValue.ofMap(map);
      }
      default -> {}
    }
    throw new IllegalArgumentException(
        "Cannot convert " + value.getClass().getName() + " to SAFEValue");
  }

  static Object unconvert(final SAFEValue value) {
    if (value == null) {
      return null;
    }
    return switch (value) {
      case SAFEValue.VoidValue ignored -> null;
      case SAFEValue.IntValue i -> i.value();
      case SAFEValue.UintValue u -> u.value();
      case SAFEValue.FloatValue f -> f.value();
      case SAFEValue.StringValue s -> s.value();
      case SAFEValue.BoolValue b -> b.value();
      case SAFEValue.ListValue list -> {
        final var result = new ArrayList<>();
        for (final var item : list.asList()) result.add(unconvert(item));
        yield result;
      }
      case SAFEValue.TupleValue tuple -> {
        final var result = new ArrayList<>();
        for (final var item : tuple.asTuple()) result.add(unconvert(item));
        yield result;
      }
      case SAFEValue.MapValue map -> {
        final var result = new LinkedHashMap<>();
        for (final var entry : map.asMap().entrySet()) {
          result.put(unconvert(entry.getKey()), unconvert(entry.getValue()));
        }
        yield result;
      }
      case SAFEValue.SetValue set -> {
        final var result = new LinkedHashSet<>();
        for (final var item : set.asSet()) result.add(unconvert(item));
        yield result;
      }
      case SAFEValue.BytesValue bytes -> bytes.value();
      case SAFEValue.EnumValue ignored -> value;
      case SAFEValue.ObjectValue ignored -> value;
      case SAFEValue.FunctionValue ignored -> value;
    };
  }

  /**
   * Pre-walk a parsed script and add every identifier referenced as a variable-reference head into
   * {@code into}. The analyzer checks local scope and the function/type/enum registries before
   * falling back to the external set, so adding ALL referenced names here is safe — names that ARE
   * locally defined still resolve to their local binding.
   */
  private static void collectReferences(final ProgramNode program, final Set<String> into) {
    final var collector = new IdentifierCollector(into);
    program.accept(collector);
  }

  @Override
  public Object eval(final String script, final ScriptContext context) throws ScriptException {
    try {
      final var result = bootstrap(script, bindings(context));
      return execute(result.program(), result.registry(), context);
    } catch (final ExitException exit) {
      // exit(N) inside the script becomes a typed ScriptException whose
      // cause is the original ExitException — embedders can pattern-match
      // the cause to read the exit code instead of parsing the message.
      final var translated = new ScriptException("SAFE program called exit(" + exit.code() + ")");
      translated.initCause(exit);
      throw translated;
    } catch (ParserException | SemanticException | InterpreterException exception) {
      throw new ScriptException(exception.getMessage());
    } catch (final SAFEException exception) {
      final var translated = new ScriptException(exception.getMessage());
      translated.initCause(exception);
      throw translated;
    } catch (final StackOverflowError error) {
      // A runaway script must not crash the embedding host thread with a raw Error.
      throw new ScriptException("SAFE program exceeded the stack limit (possible deep recursion)");
    } catch (final Error error) {
      throw new ScriptException("SAFE program failed: " + error);
    }
  }

  /** Run the shared frontend pipeline for a script with the given bindings. */
  private CompilerFrontEnd.ParseResult bootstrap(final String script, final Set<String> bindings) {
    final var options = SafeFrontend.Options.defaults().withBindings(bindings);
    return SafeFrontend.bootstrap(wrap(script), options);
  }

  @Override
  public Object eval(final Reader reader, final ScriptContext context) throws ScriptException {
    try {
      final var builder = new StringBuilder();
      final var buffer = new char[4096];
      int read;
      while ((read = reader.read(buffer)) != -1) {
        builder.append(buffer, 0, read);
      }
      return eval(builder.toString(), context);
    } catch (IOException exception) {
      throw new ScriptException("Failed to read script: " + exception.getMessage());
    }
  }

  @Override
  public Bindings createBindings() {
    return new SimpleBindings();
  }

  @Override
  public ScriptEngineFactory getFactory() {
    return factory;
  }

  @Override
  public CompiledScript compile(final String script) throws ScriptException {
    try {
      // JSR-223 contract: compile once, eval many times with different
      // bindings. We can't snapshot the engine's CURRENT bindings here
      // because the eventual eval(context) call may supply different ones.
      // Instead, pre-walk the script to collect every identifier reference
      // and treat them all as `external` (allowed-but-typeless) during
      // semantic analysis. The actual binding lookup happens at eval time.
      final var wrapped = wrap(script);
      final var program = SAFEParser.parse(wrapped);
      final var external = new HashSet<>(bindings(getContext()));
      collectReferences(program, external);
      final var options = SafeFrontend.Options.defaults().withBindings(external);
      // Re-bootstrap with the augmented bindings — the analyzer accepts any
      // unresolved identifier in the external set instead of erroring.
      // We pass the already-parsed program by re-feeding the wrapped source;
      // SafeFrontend re-parses internally which is cheap for a script.
      final var result = SafeFrontend.bootstrap(wrapped, options);
      return new SAFECompiledScript(this, result.program(), result.registry());
    } catch (ParserException | SemanticException exception) {
      throw new ScriptException(exception.getMessage());
    } catch (final SAFEException exception) {
      final var translated = new ScriptException(exception.getMessage());
      translated.initCause(exception);
      throw translated;
    }
  }

  @Override
  public CompiledScript compile(final Reader reader) throws ScriptException {
    try {
      final var builder = new StringBuilder();
      final var buffer = new char[4096];
      int read;
      while ((read = reader.read(buffer)) != -1) {
        builder.append(buffer, 0, read);
      }
      return compile(builder.toString());
    } catch (IOException exception) {
      throw new ScriptException("Failed to read script: " + exception.getMessage());
    }
  }

  /** Engine/global-scope bindings through which an embedder configures the host policy. */
  public static final String CAPABILITIES = "safe.capabilities";

  public static final String FS_ROOT = "safe.fs.root";
  public static final String NET_ALLOW = "safe.net.allow";
  public static final String EXEC_ALLOW = "safe.exec.allow";
  public static final String ENV_SCRUB = "safe.env.scrub";
  public static final String SERVE_BIND = "safe.serve.bind";

  /** A {@link Limits}, or text for {@link Limits#parse}. */
  public static final String LIMITS = "safe.limits";

  Object execute(
      final ProgramNode program, final ModuleRegistry registry, final ScriptContext context) {
    final var policy = policy(context);
    final var interpreter = new Interpreter(java.util.List.of(), policy);
    interpreter.setRegistry(registry);

    final var writer = context.getWriter();
    if (writer != null) {
      interpreter.setOutput(writer);
    }

    final var bound = new HashMap<String, SAFEValue>();
    for (final var name : bindings(context)) {
      // convert(null) returns SAFE void, so null bindings are a legitimate
      // signal from the embedder and must reach the interpreter; silently
      // dropping them would surface as an "undefined variable" error.
      final var value = policy.limits().run(() -> convert(lookup(name, context)));
      bound.put(name, value);
      interpreter.bind(name, value);
    }

    // Don't catch ExitException here — let SAFECompiledScript.eval translate
    // it to a typed ScriptException with the exit code, so embedders can
    // distinguish "program exited" from "program crashed".
    final var result = interpreter.interpret(program);
    sync(interpreter, bound, context);
    return unconvert(result);
  }

  /**
   * Assemble the host policy from engine bindings. Deny-by-default for embedded/untrusted code:
   * with no {@code safe.capabilities} binding the script gets no host access; the embedder opts in
   * and may further constrain a granted capability via {@code safe.fs.root} / {@code
   * safe.net.allow} / {@code safe.exec.allow} / {@code safe.env.scrub} / {@code safe.serve.bind}.
   * {@code safe.limits} changes how much the script can use.
   */
  private io.safelang.runtime.HostPolicy policy(final ScriptContext context) {
    final var capabilities =
        context.getAttribute(CAPABILITIES) instanceof String caps
            ? io.safelang.runtime.Capabilities.parse(caps)
            : io.safelang.runtime.Capabilities.none();
    final var builder =
        io.safelang.runtime.HostPolicy.sandbox().toBuilder().capabilities(capabilities);
    if (context.getAttribute(FS_ROOT) instanceof String root && !root.isBlank()) {
      builder.fsRoot(java.nio.file.Path.of(root));
    }
    if (context.getAttribute(NET_ALLOW) instanceof String hosts) {
      builder.netAllow(split(hosts));
    }
    if (context.getAttribute(EXEC_ALLOW) instanceof String commands) {
      builder.execAllow(split(commands));
    }
    if (context.getAttribute(ENV_SCRUB) instanceof String scrub) {
      builder.scrubEnv(Boolean.parseBoolean(scrub));
    }
    if (context.getAttribute(SERVE_BIND) instanceof String bind && !bind.isBlank()) {
      builder.serveBind(bind);
    }
    return builder.limits(limits(context.getAttribute(LIMITS))).build();
  }

  private static Limits limits(final Object value) {
    if (value == null || value instanceof Limits) return (Limits) value;
    try {
      return Limits.parse(value.toString());
    } catch (final IllegalArgumentException invalid) {
      throw new SAFEException(LIMITS + ": " + invalid.getMessage(), invalid);
    }
  }

  private static java.util.List<String> split(final String list) {
    final var result = new java.util.ArrayList<String>();
    for (final var token : list.split(",")) {
      if (!token.isBlank()) {
        result.add(token.trim());
      }
    }
    return result;
  }

  private String wrap(final String script) {
    final var trimmed = script.strip();
    if (trimmed.startsWith("program ") || trimmed.startsWith("module ")) {
      return script;
    }
    // Prepend program header; leave the original text intact so multiline
    // strings and other syntax are not corrupted by line-level rewriting.
    return "program script;\n" + script;
  }

  private Set<String> bindings(final ScriptContext context) {
    final var names = new HashSet<String>();
    final var engine = context.getBindings(ScriptContext.ENGINE_SCOPE);
    if (engine != null) {
      names.addAll(engine.keySet());
    }
    final var global = context.getBindings(ScriptContext.GLOBAL_SCOPE);
    if (global != null) {
      names.addAll(global.keySet());
    }
    names.remove(LIMITS); // for the engine, and no value of the script
    return names;
  }

  private Object lookup(final String name, final ScriptContext context) {
    final var engine = context.getBindings(ScriptContext.ENGINE_SCOPE);
    if (engine != null && engine.containsKey(name)) {
      return engine.get(name);
    }
    final var global = context.getBindings(ScriptContext.GLOBAL_SCOPE);
    if (global != null && global.containsKey(name)) {
      return global.get(name);
    }
    return null;
  }

  /**
   * Stores the variables that the script has written to, like the engines of other languages.
   * Values are immutable, so a write always puts another object there. Equal values can still
   * differ, such as 0.0 and -0.0, or sets with another order.
   */
  private void sync(
      final Interpreter interpreter,
      final Map<String, SAFEValue> bound,
      final ScriptContext context) {
    final var global = interpreter.global();
    final var engine = context.getBindings(ScriptContext.ENGINE_SCOPE);
    if (engine == null) {
      return;
    }
    for (final var entry : bound.entrySet()) {
      final var name = entry.getKey();
      if (global.has(name) && global.get(name) != entry.getValue()) {
        engine.put(name, unconvert(global.get(name)));
      }
    }
  }

  /**
   * AST walker that records every {@link VariableReferenceNode}'s head name. Used by {@link
   * #compile(String)} to populate the analyzer's external set for late-bound JSR-223 bindings.
   *
   * <p>Inherits full-tree recursion from {@link io.safelang.ast.TraversingASTVisitor}, so a new
   * node kind becomes visible automatically — no silent drops when the grammar grows.
   */
  private static final class IdentifierCollector
      extends io.safelang.ast.TraversingASTVisitor<Void> {

    private final Set<String> into;

    IdentifierCollector(final Set<String> into) {
      this.into = into;
    }

    @Override
    public Void visitVariableReference(final io.safelang.ast.VariableReferenceNode node) {
      if (!node.parts().isEmpty()) {
        into.add(node.parts().getFirst());
      }
      return null;
    }

    @Override
    public Void visitAssignment(final io.safelang.ast.AssignmentNode node) {
      // An assignment `x.y = ...` references `x` (head of the target) as an
      // external binding, in addition to whatever appears on the RHS.
      if (!node.parts().isEmpty()) {
        into.add(node.parts().getFirst());
      }
      return super.visitAssignment(node);
    }
  }
}
