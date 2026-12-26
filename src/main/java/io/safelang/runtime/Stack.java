package io.safelang.runtime;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Runs a program on a thread whose stack has the same size on every machine. The normal size
 * differs: on Linux with x64 it ends before {@link Limits#depth}.
 */
public final class Stack {
  /**
   * Enough for the largest {@link Limits#depth}. The system only uses memory for what is needed.
   */
  private static final long SIZE = 256L * 1024 * 1024;

  private Stack() {}

  /** Returns when {@code program} ends. An error of the program is thrown here. */
  public static void run(final Runnable program) {
    final var thrown = new AtomicReference<Throwable>();
    final var thread = new Thread(null, program, "main", SIZE);
    thread.setUncaughtExceptionHandler((self, error) -> thrown.set(error));
    thread.start();
    try {
      thread.join();
    } catch (final InterruptedException exception) {
      Thread.currentThread().interrupt();
      thread.interrupt();
    }
    if (thrown.get() instanceof Error error) throw error;
    if (thrown.get() instanceof RuntimeException exception) throw exception;
  }
}
