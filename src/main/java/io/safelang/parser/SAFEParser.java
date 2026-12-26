package io.safelang.parser;

import io.safelang.ast.ProgramNode;
import io.safelang.ast.TypeNode;
import io.safelang.parser.generated.SAFEGrammarLexer;
import io.safelang.parser.generated.SAFEGrammarParser;
import java.util.Map;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;

public class SAFEParser {

  public static ProgramNode parse(final String source) {
    return parse(source, Map.of());
  }

  /** Parse {@code source}, replacing its own type aliases and {@code imported} by their targets. */
  public static ProgramNode parse(final String source, final Map<String, TypeNode> imported) {
    return parse(source, imported, Map.of());
  }

  /**
   * Parse {@code source}. The types that it declares, by name, and the types that it imports, by
   * {@code module.name}, get the names in {@code unique}.
   */
  public static ProgramNode parse(
      final String source, final Map<String, TypeNode> imported, final Map<String, String> unique) {
    final var lexer = new SAFEGrammarLexer(CharStreams.fromString(source));
    lexer.removeErrorListeners();
    lexer.addErrorListener(ThrowingErrorListener.INSTANCE);

    final var tokens = new CommonTokenStream(lexer);
    final var parser = new SAFEGrammarParser(tokens);
    parser.removeErrorListeners();
    parser.addErrorListener(ThrowingErrorListener.INSTANCE);

    final var tree = parser.program();
    final var builder = new ASTBuilder(imported, unique);
    return (ProgramNode) builder.visit(tree);
  }

  public static CommonTokenStream tokenize(final String source) {
    final var lexer = new SAFEGrammarLexer(CharStreams.fromString(source));
    lexer.removeErrorListeners();
    lexer.addErrorListener(ThrowingErrorListener.INSTANCE);

    final var tokens = new CommonTokenStream(lexer);
    tokens.fill();
    return tokens;
  }
}
