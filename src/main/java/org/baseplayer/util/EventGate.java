package org.baseplayer.util;

/**
 * Nested suppress scope for programmatic UI updates that must not fire listeners.
 * Use {@code try (var _ = gate.suppress()) { … }}.
 */
public final class EventGate implements AutoCloseable {

  private int depth;

  public boolean isSuppressed() {
    return depth > 0;
  }

  /** Enter a suppress scope; close to exit. Nestable. */
  public EventGate suppress() {
    depth++;
    return this;
  }

  @Override
  public void close() {
    if (depth > 0) {
      depth--;
    }
  }
}
