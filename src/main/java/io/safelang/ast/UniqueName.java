package io.safelang.ast;

import java.util.function.Function;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Names of types that several modules declare, such as {@code ParseResult} in {@code json} and
 * {@code xml}. All but one of them get another name inside the toolchain, {@code ParseResult$xml}.
 * No name in a program contains a dollar sign.
 */
public final class UniqueName {

  private static final Pattern NAME = Pattern.compile("(\\w+)\\$(\\w*)");

  private UniqueName() {}

  public static String of(final String name, final String module) {
    return name + "$" + module;
  }

  /** The text with each such name as the program has it. */
  public static String show(final String text) {
    return replace(text, match -> match.group(1));
  }

  /** The text with each such name after the name of its module, to tell the types apart. */
  public static String qualify(final String text) {
    return replace(
        text,
        match -> match.group(2).isEmpty() ? match.group(1) : match.group(2) + "." + match.group(1));
  }

  private static String replace(
      final String text, final Function<MatchResult, String> replacement) {
    if (text.indexOf('$') < 0) return text;
    return NAME.matcher(text)
        .replaceAll(match -> Matcher.quoteReplacement(replacement.apply(match)));
  }
}
