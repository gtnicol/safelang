package io.safelang.runtime;

import io.safelang.SAFEException;
import java.time.Duration;
import java.util.function.Supplier;

/**
 * How much a program can use. A {@link HostPolicy} carries the limits to a program, so two programs
 * in one process can have different ones. Without any, the environment variable {@code SAFE_LIMITS}
 * changes the defaults, for example {@code size=200000000,execTimeout=60}. The names in it are the
 * names of the components, and a timeout is a number of seconds. A SAFE program can change nothing.
 *
 * <p>{@code safe_limits} in {@code safe_policy.h}, for C and Wasm, has the same names, defaults and
 * ranges.
 *
 * @param size bytes of a string (in UTF-8) or a bytes value
 * @param list elements of a list or a range
 * @param depth calls inside each other. The stack of the thread can end earlier.
 * @param steps steps of one call that uses a regular expression
 * @param file bytes of a file that is read at once, or written before the file is closed
 * @param execTimeout time for a command
 * @param execOutput bytes of each output stream of a command
 * @param httpTimeout time for a request of the HTTP client
 * @param httpResponse bytes of a response to the HTTP client
 * @param serverTimeout time that the HTTP server waits for a client to send more
 * @param serverBody bytes of the body of a request to the HTTP server
 * @param serverHeaders header lines of a request
 * @param serverHeaderSize bytes of all header lines of a request
 * @param serverLine bytes of one line of a request
 */
public record Limits(
    int size,
    int list,
    int depth,
    int steps,
    int file,
    Duration execTimeout,
    int execOutput,
    Duration httpTimeout,
    int httpResponse,
    Duration serverTimeout,
    int serverBody,
    int serverHeaders,
    int serverHeaderSize,
    int serverLine) {

  /** The environment variable. */
  public static final String VARIABLE = "SAFE_LIMITS";

  /** Values up to these are never refused, so they need no search for the current limits. */
  static final int SMALL_SIZE = 1024;

  static final int SMALL_LIST = 1000;

  private static final int MOST = 1_000_000_000;
  private static final int MIB = 1024 * 1024;
  private static final int DAY = 86_400;

  private static final Limits DEFAULTS =
      new Limits(
          64 * MIB,
          10_000_000,
          1000,
          10_000_000,
          64 * MIB,
          Duration.ofSeconds(30),
          16 * MIB,
          Duration.ofSeconds(30),
          32 * MIB,
          Duration.ofSeconds(3),
          8 * MIB,
          100,
          64 * 1024,
          16 * 1024);

  /** The limits of the program that runs on a thread. */
  private static final ThreadLocal<Limits> CURRENT = new ThreadLocal<>();

  /** Read when it is needed first. A wrong variable is reported each time. */
  private static final class Environment {
    private static volatile Limits limits;
  }

  public Limits {
    check("size", size, SMALL_SIZE, MOST);
    check("list", list, SMALL_LIST, 100_000_000);
    check("depth", depth, 1, 5000);
    check("steps", steps, 1, MOST);
    check("file", file, 1, MOST);
    check("execTimeout", execTimeout);
    check("execOutput", execOutput, 1, MOST);
    check("httpTimeout", httpTimeout);
    check("httpResponse", httpResponse, 1, MOST);
    check("serverTimeout", serverTimeout);
    check("serverBody", serverBody, 1, MOST);
    check("serverHeaders", serverHeaders, 1, MOST);
    check("serverHeaderSize", serverHeaderSize, 1, MOST);
    check("serverLine", serverLine, 1, MOST);
  }

  private static void check(
      final String name, final long value, final long least, final long most) {
    if (value < least || value > most) {
      throw new IllegalArgumentException(name + " must be a number from " + least + " to " + most);
    }
  }

  private static void check(final String name, final Duration value) {
    check(name, value.getNano() == 0 ? value.getSeconds() : 0, 1, DAY);
  }

  /** The limits when nothing else is set. */
  public static Limits defaults() {
    return DEFAULTS;
  }

  /** The defaults with the changes that the environment makes. */
  public static Limits environment() {
    var limits = Environment.limits;
    if (limits == null) {
      final var text = System.getenv(VARIABLE);
      try {
        limits = text == null ? DEFAULTS : parse(text);
      } catch (final IllegalArgumentException invalid) {
        throw new SAFEException(VARIABLE + ": " + invalid.getMessage(), invalid);
      }
      Environment.limits = limits;
    }
    return limits;
  }

  /** The limits of the program that runs on this thread, or else those of the environment. */
  public static Limits current() {
    final var limits = CURRENT.get();
    return limits != null ? limits : environment();
  }

  /** Changes to the defaults, written like {@code size=200000000,execTimeout=60}. */
  public static Limits parse(final String text) {
    var limits = DEFAULTS;
    if (text.isEmpty()) return limits;
    for (final var entry : text.split(",", -1)) {
      final var position = entry.indexOf('=');
      final var name = position < 0 ? entry : entry.substring(0, position);
      final var digits = position < 0 ? "" : entry.substring(position + 1);
      final var value = digits.matches("[0-9]{1,10}") ? Long.parseLong(digits) : 0;
      limits = limits.toBuilder().set(name, (int) Math.min(value, Integer.MAX_VALUE)).build();
    }
    return limits;
  }

  /** Runs {@code action} on this thread with these limits. */
  public <T> T run(final Supplier<T> action) {
    final var outer = CURRENT.get();
    CURRENT.set(this);
    try {
      return action.get();
    } finally {
      if (outer == null) CURRENT.remove();
      else CURRENT.set(outer);
    }
  }

  public Builder toBuilder() {
    return new Builder(this);
  }

  /** Mutable builder, to change some of the limits. */
  public static final class Builder {
    private int size;
    private int list;
    private int depth;
    private int steps;
    private int file;
    private Duration execTimeout;
    private int execOutput;
    private Duration httpTimeout;
    private int httpResponse;
    private Duration serverTimeout;
    private int serverBody;
    private int serverHeaders;
    private int serverHeaderSize;
    private int serverLine;

    private Builder(final Limits base) {
      this.size = base.size;
      this.list = base.list;
      this.depth = base.depth;
      this.steps = base.steps;
      this.file = base.file;
      this.execTimeout = base.execTimeout;
      this.execOutput = base.execOutput;
      this.httpTimeout = base.httpTimeout;
      this.httpResponse = base.httpResponse;
      this.serverTimeout = base.serverTimeout;
      this.serverBody = base.serverBody;
      this.serverHeaders = base.serverHeaders;
      this.serverHeaderSize = base.serverHeaderSize;
      this.serverLine = base.serverLine;
    }

    private Builder set(final String name, final int value) {
      return switch (name) {
        case "size" -> size(value);
        case "list" -> list(value);
        case "depth" -> depth(value);
        case "steps" -> steps(value);
        case "file" -> file(value);
        case "execTimeout" -> execTimeout(Duration.ofSeconds(value));
        case "execOutput" -> execOutput(value);
        case "httpTimeout" -> httpTimeout(Duration.ofSeconds(value));
        case "httpResponse" -> httpResponse(value);
        case "serverTimeout" -> serverTimeout(Duration.ofSeconds(value));
        case "serverBody" -> serverBody(value);
        case "serverHeaders" -> serverHeaders(value);
        case "serverHeaderSize" -> serverHeaderSize(value);
        case "serverLine" -> serverLine(value);
        default -> throw new IllegalArgumentException("'" + name + "' is not a limit");
      };
    }

    public Builder size(final int value) {
      this.size = value;
      return this;
    }

    public Builder list(final int value) {
      this.list = value;
      return this;
    }

    public Builder depth(final int value) {
      this.depth = value;
      return this;
    }

    public Builder steps(final int value) {
      this.steps = value;
      return this;
    }

    public Builder file(final int value) {
      this.file = value;
      return this;
    }

    public Builder execTimeout(final Duration value) {
      this.execTimeout = value;
      return this;
    }

    public Builder execOutput(final int value) {
      this.execOutput = value;
      return this;
    }

    public Builder httpTimeout(final Duration value) {
      this.httpTimeout = value;
      return this;
    }

    public Builder httpResponse(final int value) {
      this.httpResponse = value;
      return this;
    }

    public Builder serverTimeout(final Duration value) {
      this.serverTimeout = value;
      return this;
    }

    public Builder serverBody(final int value) {
      this.serverBody = value;
      return this;
    }

    public Builder serverHeaders(final int value) {
      this.serverHeaders = value;
      return this;
    }

    public Builder serverHeaderSize(final int value) {
      this.serverHeaderSize = value;
      return this;
    }

    public Builder serverLine(final int value) {
      this.serverLine = value;
      return this;
    }

    public Limits build() {
      return new Limits(
          size,
          list,
          depth,
          steps,
          file,
          execTimeout,
          execOutput,
          httpTimeout,
          httpResponse,
          serverTimeout,
          serverBody,
          serverHeaders,
          serverHeaderSize,
          serverLine);
    }
  }
}
