package org.baseplayer.util;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;

/**
 * One async job at a time with at most one pending follow-up (latest request wins).
 * Call {@link #finished(int, IntConsumer)} from the completion path with the
 * generation passed to the start consumer.
 */
public final class CoalescingJob {

  private final AtomicBoolean running = new AtomicBoolean();
  private final AtomicBoolean pending = new AtomicBoolean();
  private final AtomicInteger generation = new AtomicInteger();

  /** Arm a follow-up without starting (e.g. while a prerequisite is still loading). */
  public void armPending() {
    pending.set(true);
  }

  /**
   * Request work. If idle, {@code start} is invoked with a generation immediately.
   * If busy, a follow-up is armed and {@code start} runs again after {@link #finished}.
   */
  public void request(IntConsumer start) {
    pending.set(true);
    tryStart(start);
  }

  private void tryStart(IntConsumer start) {
    if (!pending.getAndSet(false)) {
      return;
    }
    if (!running.compareAndSet(false, true)) {
      pending.set(true);
      return;
    }
    int gen = generation.incrementAndGet();
    start.accept(gen);
  }

  /** Current generation (for discard checks). */
  public int generation() {
    return generation.get();
  }

  public boolean isRunning() {
    return running.get();
  }

  /**
   * Mark the job finished. If a request arrived while running, {@code start} is
   * invoked again with a new generation.
   */
  public void finished(int gen, IntConsumer start) {
    if (gen != generation.get()) {
      return;
    }
    running.set(false);
    if (pending.get()) {
      tryStart(start);
    }
  }

  /** Drop running/pending flags (e.g. after Cancel when ThreadRunner is idle). */
  public void clearStuck() {
    running.set(false);
    pending.set(false);
  }

  /** Clear flags and bump generation so in-flight completions are ignored. */
  public int invalidate() {
    clearStuck();
    return generation.incrementAndGet();
  }
}
