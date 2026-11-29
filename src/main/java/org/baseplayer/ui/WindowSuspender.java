package org.baseplayer.ui;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import org.baseplayer.MainApp;

import javafx.stage.Stage;
import javafx.stage.Window;

/**
 * Single owner for temporarily hiding auxiliary windows around native dialogs.
 * Windows {@link #register} themselves; callers use try-with-resources
 * {@link #suspend(Window)}.
 */
public final class WindowSuspender implements AutoCloseable {

  private static final CopyOnWriteArrayList<WeakReference<Window>> REGISTRY =
      new CopyOnWriteArrayList<>();
  private static final Set<Window> SUSPENDED =
      java.util.Collections.newSetFromMap(new IdentityHashMap<>());

  private final List<Window> restored = new ArrayList<>();
  private final Window preferFocus;

  private WindowSuspender(Window preferFocus) {
    this.preferFocus = preferFocus;
  }

  public static void register(Window window) {
    if (window == null) {
      return;
    }
    prune();
    for (WeakReference<Window> ref : REGISTRY) {
      if (ref.get() == window) {
        return;
      }
    }
    REGISTRY.add(new WeakReference<>(window));
  }

  public static void unregister(Window window) {
    if (window == null) {
      return;
    }
    List<WeakReference<Window>> keep = new ArrayList<>();
    for (WeakReference<Window> ref : REGISTRY) {
      Window w = ref.get();
      if (w != null && w != window) {
        keep.add(ref);
      }
    }
    REGISTRY.clear();
    REGISTRY.addAll(keep);
    SUSPENDED.remove(window);
  }

  public static boolean isSuspended(Window window) {
    return window != null && SUSPENDED.contains(window);
  }

  /**
   * Hide all registered showing windows for the duration of the scope.
   * On close, re-show them and raise {@code preferFocus}.
   */
  public static WindowSuspender suspend(Window preferFocus) {
    WindowSuspender scope = new WindowSuspender(preferFocus);
    prune();
    for (WeakReference<Window> ref : REGISTRY) {
      Window w = ref.get();
      if (w instanceof Stage stage && stage.isShowing()) {
        stage.setAlwaysOnTop(false);
        stage.hide();
        SUSPENDED.add(stage);
        scope.restored.add(stage);
      }
    }
    return scope;
  }

  @Override
  public void close() {
    for (Window w : restored) {
      SUSPENDED.remove(w);
      // Skip windows that unregistered while suspended (e.g. loading session ended).
      if (!isRegistered(w)) {
        continue;
      }
      if (w instanceof Stage stage && !stage.isShowing()) {
        stage.show();
      }
    }
    restored.clear();
    raiseWindow(preferFocus != null ? preferFocus : MainApp.stage);
  }

  private static boolean isRegistered(Window window) {
    for (WeakReference<Window> ref : REGISTRY) {
      if (ref.get() == window) {
        return true;
      }
    }
    return false;
  }

  public static void raiseWindow(Window window) {
    if (window instanceof Stage stage && stage.isShowing()) {
      stage.toFront();
      stage.requestFocus();
    } else if (window != null && window.isShowing()) {
      window.requestFocus();
    }
  }

  private static void prune() {
    List<WeakReference<Window>> keep = new ArrayList<>();
    for (WeakReference<Window> ref : REGISTRY) {
      Window w = ref.get();
      if (w != null) {
        keep.add(ref);
      }
    }
    if (keep.size() != REGISTRY.size()) {
      REGISTRY.clear();
      REGISTRY.addAll(keep);
    }
    SUSPENDED.removeIf(w -> w == null || !REGISTRY.stream().anyMatch(r -> r.get() == w));
  }
}
