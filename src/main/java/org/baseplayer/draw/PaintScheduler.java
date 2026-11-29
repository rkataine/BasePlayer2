package org.baseplayer.draw;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import javafx.application.Platform;

/**
 * Single FX-thread owner for canvas paints. Callers only {@link #request}; nested
 * GraphicsContext writes are impossible because paints never run inside each other.
 *
 * <p>Requests during a drain land in the next pulse set.
 */
public final class PaintScheduler {

  private static final Set<Runnable> pending = new LinkedHashSet<>();
  private static final Set<Runnable> drainingInto = new LinkedHashSet<>();
  private static boolean latchArmed;
  private static boolean draining;

  private PaintScheduler() {}

  /**
   * Schedule {@code paint} for the end of this FX pulse (or the next if already
   * draining). Identity coalescing: the same {@code Runnable} instance is kept once.
   */
  public static void request(Runnable paint) {
    if (paint == null) {
      return;
    }
    if (!Platform.isFxApplicationThread()) {
      Platform.runLater(() -> request(paint));
      return;
    }
    Set<Runnable> target = draining ? drainingInto : pending;
    target.add(paint);
    armLatch();
  }

  private static void armLatch() {
    if (latchArmed) {
      return;
    }
    latchArmed = true;
    Platform.runLater(PaintScheduler::drain);
  }

  private static void drain() {
    latchArmed = false;
    if (pending.isEmpty()) {
      return;
    }
    List<Runnable> batch = new ArrayList<>(pending);
    pending.clear();
    draining = true;
    try {
      for (Runnable paint : batch) {
        paint.run();
      }
    } finally {
      draining = false;
      if (!drainingInto.isEmpty()) {
        pending.addAll(drainingInto);
        drainingInto.clear();
        armLatch();
      }
    }
  }
}
