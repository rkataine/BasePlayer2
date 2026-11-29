package org.baseplayer.services;

/**
 * Per-{@link org.baseplayer.draw.DrawStack} navigation / rendering flags.
 *
 * <p>Each {@code DrawStack} owns one instance so that panning or animating one
 * viewport does not suppress fetches in other viewports.
 *
 * <p>Fetch code should prefer {@link #mayFetch()} / {@link #mayFetchDuringPan()}
 * over OR-ing the individual flags.
 */
public final class NavigationState {

  /** True while the user is actively panning, scrolling, or zoom-animating. Defers BAM fetches. */
  public volatile boolean navigating = false;

  /** True while a zoom animation is running. Defers BAM fetches. */
  public volatile boolean animationRunning = false;

  /** True while line-zoom mode is active (right-drag zoom). Blocks all BAM fetches. */
  public volatile boolean lineZoomerActive = false;

  /** True while dragging a read scrollbar. Skips coverage recomputation to reduce allocation. */
  public volatile boolean scrollbarDragging = false;

  /** BAM/coverage may start: no pan, zoom animation, or line-zoom. */
  public boolean mayFetch() {
    return !navigating && !animationRunning && !lineZoomerActive;
  }

  /** Like {@link #mayFetch()} but pan is allowed (caller opts out of nav blocking). */
  public boolean mayFetchDuringPan() {
    return !animationRunning && !lineZoomerActive;
  }
}
