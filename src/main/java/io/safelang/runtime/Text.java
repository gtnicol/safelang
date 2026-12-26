package io.safelang.runtime;

/**
 * Builds a string and checks its {@link Size} while building, because one call can ask for far more
 * than fits in memory.
 */
public final class Text {

  private final StringBuilder builder = new StringBuilder();

  public Text append(final String part) {
    Size.check("string", (long) builder.length() + part.length());
    builder.append(part);
    return this;
  }

  @Override
  public String toString() {
    return builder.toString();
  }
}
