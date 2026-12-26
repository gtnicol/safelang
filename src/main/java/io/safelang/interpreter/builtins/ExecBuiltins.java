package io.safelang.interpreter.builtins;

import io.safelang.runtime.BuiltinExecutors;
import io.safelang.runtime.Limits;
import io.safelang.runtime.SAFEValue;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Shell/process execution builtins (the {@code system} module). Naming avoids colliding with the
 * existing {@link SystemBuiltins}, which holds the {@code std}/{@code env} primitives. Commands run
 * as an argument list with no shell interpretation, so there is no injection surface.
 *
 * <p>Hardened against runaway children: each run is bounded by {@link Limits#execTimeout} of wall
 * clock and {@link Limits#execOutput} bytes of captured output per stream — a child that hangs or
 * floods is killed with its own children and the call returns {@code Err}. The call ends with the
 * command, even if a background child still holds its output. The input of a child is empty.
 */
public final class ExecBuiltins {

  /** How long a stream may stay silent after the end of the command before it is given up. */
  private static final long GRACE_MILLIS = 1000;

  private ExecBuiltins() {}

  public static void register(
      final BuiltinExecutors executors, final io.safelang.runtime.HostPolicy policy) {
    executors.register("system_exec", args -> exec(args, policy));
  }

  private static SAFEValue exec(
      final List<SAFEValue> args, final io.safelang.runtime.HostPolicy policy) {
    final var argv = new ArrayList<String>();
    for (final var element : args.getFirst().asList()) {
      argv.add(element.asString());
    }
    if (argv.isEmpty()) {
      return err("Empty command");
    }
    if (!policy.execAllowed(argv.getFirst())) {
      return err("command not allowed: " + argv.getFirst());
    }
    final var limits = Limits.current();
    final var timeout = limits.execTimeout().toSeconds();
    Process process = null;
    try {
      final var builder = new ProcessBuilder(argv);
      if (policy.scrubEnv()) {
        builder.environment().clear();
      }
      final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeout);
      process = builder.start();
      process.getOutputStream().close();
      // Drain stdout and stderr concurrently so a large stream on one cannot deadlock the other.
      final var out = new BoundedSink(limits.execOutput());
      final var err = new BoundedSink(limits.execOutput());
      final var pumpOut = pump(process.getInputStream(), out, process);
      final var pumpErr = pump(process.getErrorStream(), err, process);
      if (!process.waitFor(timeout, TimeUnit.SECONDS)) {
        stop(process);
        return err("command timed out after " + timeout + "s");
      }
      finish(pumpOut, out, deadline);
      finish(pumpErr, err, deadline);
      if (out.overflowed() || err.overflowed()) {
        return err("command output exceeds " + limits.execOutput() + " bytes");
      }
      if (out.failed() || err.failed()) {
        return err("error reading command output");
      }
      return ok(process.exitValue(), out.text(), err.text());
    } catch (final IOException exception) {
      return err("Cannot run command: " + exception.getMessage());
    } catch (final InterruptedException exception) {
      if (process != null) {
        stop(process);
      }
      Thread.currentThread().interrupt();
      return err("Interrupted while running command");
    }
  }

  /** Kill the process and its children. They can only be found while the process exists. */
  private static void stop(final Process process) {
    final var children = process.descendants().toList();
    process.destroyForcibly();
    children.forEach(ProcessHandle::destroyForcibly);
  }

  /**
   * Wait until the output of a command that has ended is read. A background child can hold the
   * stream open for as long as it runs, so give up when nothing more arrives.
   */
  private static void finish(final Thread pump, final BoundedSink sink, final long deadline)
      throws InterruptedException {
    var size = -1;
    while (pump.isAlive() && size != sink.size()) {
      final var remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
      if (remaining <= 0) return;
      size = sink.size();
      pump.join(Math.min(GRACE_MILLIS, remaining));
    }
  }

  /**
   * Copy {@code source} into {@code sink} on a daemon thread. On overflow it kills {@code process}
   * <em>immediately</em> — otherwise the child blocks on a full pipe and {@code waitFor} would
   * wedge the calling thread for the entire timeout before the cap takes effect.
   */
  private static Thread pump(
      final InputStream source, final BoundedSink sink, final Process process) {
    final var thread =
        new Thread(
            () -> {
              final var buffer = new byte[8192];
              try (source) {
                int read;
                while ((read = source.read(buffer)) != -1) {
                  if (!sink.write(buffer, read)) {
                    stop(process); // capped — stop the flooding child now
                    break;
                  }
                }
              } catch (final IOException exception) {
                sink.markFailed();
              }
            });
    thread.setDaemon(true);
    thread.start();
    return thread;
  }

  /** Accumulates output up to a byte cap, then refuses further writes and records the overflow. */
  private static final class BoundedSink {
    private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    private final int cap;
    private volatile boolean overflowed;
    private volatile boolean failed;

    BoundedSink(final int cap) {
      this.cap = cap;
    }

    synchronized boolean write(final byte[] data, final int length) {
      if (buffer.size() + length > cap) {
        overflowed = true;
        return false;
      }
      buffer.write(data, 0, length);
      return true;
    }

    synchronized int size() {
      return buffer.size();
    }

    void markFailed() {
      failed = true;
    }

    boolean overflowed() {
      return overflowed;
    }

    boolean failed() {
      return failed;
    }

    synchronized String text() {
      return buffer.toString(StandardCharsets.UTF_8);
    }
  }

  private static SAFEValue ok(final int exit, final String stdout, final String stderr) {
    final Map<String, SAFEValue> fields = new LinkedHashMap<>();
    fields.put("exit", SAFEValue.ofInt(exit));
    fields.put("stdout", SAFEValue.ofString(stdout));
    fields.put("stderr", SAFEValue.ofString(stderr));
    return SAFEValue.ofEnum("RunResult", "Ok", List.of(SAFEValue.ofObject("Output", fields)));
  }

  private static SAFEValue err(final String message) {
    return SAFEValue.ofEnum("RunResult", "Err", List.of(SAFEValue.ofString(message)));
  }
}
