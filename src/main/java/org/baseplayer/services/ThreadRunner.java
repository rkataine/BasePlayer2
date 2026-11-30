package org.baseplayer.services;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

import javafx.application.Platform;

/**
 * Central executor for all background loading operations.
 *
 * <p>Two entry points:
 * <ul>
 *   <li>{@link #submit} — submits a {@link Supplier} to the shared thread pool,
 *       fires {@code onSuccess} on the FX thread when done, and registers the
 *       task so the loading popup can track it.</li>
 *   <li>{@link #track} — registers a task that is already running in an external
 *       executor (e.g. BAM read fetches in {@code AlignmentFile.fetchPool}).
 *       The task is tracked for display and cancellation, but no new thread is
 *       started.</li>
 * </ul>
 *
 * <p>All tasks are tracked in the active task list. When the list changes, the
 * {@code onTasksChanged} callback is fired on the FX thread so
 * {@link LoadingManager} can update the popup.
 */
public final class ThreadRunner {

  private static final ThreadRunner INSTANCE = new ThreadRunner();

  public static ThreadRunner get() {
    return INSTANCE;
  }

  // Shared pool for file-open operations (not for read fetches — those stay in
  // AlignmentFile.fetchPool which is per-file and long-lived).
  private final ExecutorService pool = Executors.newFixedThreadPool(4, r -> {
    Thread t = new Thread(r, "loader-pool");
    t.setDaemon(true);
    return t;
  });

  private final List<RunnerTask> activeTasks =
      Collections.synchronizedList(new ArrayList<>());

  /** Every submitted Future (including quiet) — cancelled by {@link #cancelAll()}. */
  private final List<Future<?>> allFutures =
      Collections.synchronizedList(new ArrayList<>());

  private static final ThreadLocal<RunnerTask> CURRENT_TASK = new ThreadLocal<>();

  private volatile Runnable onTasksChanged;

  private ThreadRunner() {}

  /** Task running on this pool thread, if any. */
  public static RunnerTask currentTask() {
    return CURRENT_TASK.get();
  }

  // ── Public API ─────────────────────────────────────────────────────────────

  /**
   * Callback fired (on the FX thread) whenever the active task list changes.
   * Called when a task is added, completed, or cancelled.
   */
  public void setOnTasksChanged(Runnable callback) {
    this.onTasksChanged = callback;
  }

  /**
   * Submit a blocking {@link Supplier} to the thread pool.
   *
   * <p>The task is registered immediately. On finish (unless cancelled), the task
   * is completed first so the loading popup clears, then {@code onSuccess} runs
   * on the FX thread. If the supplier throws, the task is still completed.
   *
   * <p>The {@code onSuccess} consumer receives {@code null} if the supplier
   * returned {@code null} or threw an exception — callers should check for null.
   *
   * @param description human-readable label shown in the popup
   * @param supplier    blocking work to run on the pool thread
   * @param onSuccess   called on the FX thread with the supplier result
   * @return the {@link RunnerTask} for the registered task
   */
  public <T> RunnerTask submit(String description,
                               Supplier<T> supplier,
                               Consumer<T> onSuccess) {
    return submit(description, supplier, onSuccess, true);
  }

  /**
   * Like {@link #submit} but does not register with the loading popup.
   * Use for silent background prep (e.g. TRA mate index) that must not flash the UI.
   */
  public <T> RunnerTask submitQuiet(String description,
                                    Supplier<T> supplier,
                                    Consumer<T> onSuccess) {
    return submit(description, supplier, onSuccess, false);
  }

  private <T> RunnerTask submit(String description,
                                Supplier<T> supplier,
                                Consumer<T> onSuccess,
                                boolean showInLoadingUi) {
    RunnerTask task = new RunnerTask(description);

    // Register before submitting so UI can show the task immediately and
    // early progress updates are not missed by the popup.
    if (showInLoadingUi) {
      register(task);
    } else {
      task.setOnComplete(() -> {});
    }

    final Future<?>[] futureHolder = new Future<?>[1];
    futureHolder[0] = pool.submit(() -> {
      CURRENT_TASK.set(task);
      T result = null;
      try {
        result = supplier.get();
      } catch (Exception e) {
        if (!(e instanceof java.util.concurrent.CancellationException)
            && !task.isCancelled()
            && !(e.getCause() instanceof java.util.concurrent.CancellationException)) {
          System.err.println("ThreadRunner [" + description + "]: " + e.getMessage());
        }
      } finally {
        CURRENT_TASK.remove();
        Future<?> mine = futureHolder[0];
        if (mine != null) {
          allFutures.remove(mine);
        }
      }
      final T finalResult = result;
      if (!task.isCancelled()) {
        try {
          // Complete before onSuccess so LoadingPopup / busy chrome always clear
          // even when onSuccess blocks (Alert.showAndWait, AppDialog, …).
          Platform.runLater(() -> {
            task.complete();
            if (task.isCancelled()) {
              return;
            }
            try {
              onSuccess.accept(finalResult);
            } catch (Exception e) {
              System.err.println("ThreadRunner [" + description + "] onSuccess callback failed: " + e.getMessage());
              e.printStackTrace();
            }
          });
        } catch (Exception e) {
          System.err.println("ThreadRunner [" + description + "] failed to schedule onSuccess: " + e.getMessage());
          e.printStackTrace();
          task.complete();
        }
      } else {
        task.complete();
      }
    });

    task.setFuture(futureHolder[0]);
    allFutures.add(futureHolder[0]);
    return task;
  }

  /**
   * Track an externally-running task (e.g. a BAM read fetch running in
   * {@code AlignmentFile.fetchPool}). No thread is started; {@code cancelAction}
   * is invoked when the user cancels.
   *
   * <p>The caller is responsible for calling {@link RunnerTask#complete()} when
   * the external work finishes.
   *
   * @param description  human-readable label shown in the popup
   * @param cancelAction called (on whatever thread) when the task is cancelled
   * @return the {@link RunnerTask}; call {@link RunnerTask#complete()} when done
   */
  public RunnerTask track(String description, Runnable cancelAction) {
    RunnerTask task = new RunnerTask(description);
    task.setExternalCancel(cancelAction);
    register(task);
    return task;
  }

  /**
   * Cancel every tracked task and interrupt every submitted pool Future
   * (including quiet). Also aborts in-flight BAM/coverage fetches.
   */
  public void cancelAll() {
    List<RunnerTask> snapshot;
    synchronized (activeTasks) {
      snapshot = new ArrayList<>(activeTasks);
    }
    for (RunnerTask t : snapshot) {
      t.cancel();
    }
    List<Future<?>> futures;
    synchronized (allFutures) {
      futures = new ArrayList<>(allFutures);
      allFutures.clear();
    }
    for (Future<?> f : futures) {
      if (f != null) {
        f.cancel(true);
      }
    }
    try {
      org.baseplayer.samples.alignment.FetchManager.get().cancelAll();
    } catch (Throwable ignored) {
      // FetchManager may be unavailable in early tests.
    }
  }

  /** Snapshot of currently active tasks (unmodifiable, safe to read from any thread). */
  public List<RunnerTask> getActiveTasks() {
    synchronized (activeTasks) {
      return Collections.unmodifiableList(new ArrayList<>(activeTasks));
    }
  }

  /**
   * Notify that a task's description has been updated (progress changed).
   * Can be called from any thread; triggers LoadingManager update.
   */
  public void notifyDescriptionChanged() {
    notifyChanged();
  }

  // ── Private ────────────────────────────────────────────────────────────────

  private void register(RunnerTask task) {
    activeTasks.add(task);
    notifyChanged();
    task.setOnComplete(() -> {
      activeTasks.remove(task);
      notifyChanged();
    });
  }

  private void notifyChanged() {
    Runnable cb = onTasksChanged;
    if (cb == null) return;
    if (Platform.isFxApplicationThread()) {
      cb.run();
    } else {
      Platform.runLater(cb);
    }
  }

  // ── Inner class ────────────────────────────────────────────────────────────

  /** Represents one tracked loading operation. */
  public static final class RunnerTask {

    private final String id = UUID.randomUUID().toString();
    private final String description;
    /** Overall progress line (e.g. chromosome index) — appended to {@link #description}. */
    private volatile String progressSuffix = "";
    /** Per-step detail under the overall bar (e.g. ClinVar windows). */
    private volatile String detailMessage = "";
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private final AtomicBoolean completed = new AtomicBoolean(false);
    private volatile Future<?> future;
    private volatile Runnable extraCancel;
    private volatile Runnable onComplete;

    RunnerTask(String description) {
      this.description = description;
    }

    public String getId()          { return id; }
    public String getDescription() { 
      String suffix = progressSuffix;
      return suffix.isEmpty() ? description : description + "\n" + suffix;
    }
    public String getDetailMessage() {
      return detailMessage;
    }
    public boolean isCancelled()   { return cancelled.get(); }
    public boolean isCompleted()   { return completed.get(); }
    
    /**
     * Update overall progress display suffix (shown under the task title).
     * Thread-safe; can be called from any thread.
     */
    public void setProgressSuffix(String suffix) {
      this.progressSuffix = suffix != null ? suffix : "";
    }

    /**
     * Update fine-grained detail (ClinVar / control AF / sample streaming within a chrom).
     * Thread-safe; pair with {@link org.baseplayer.services.LoadingManager#setDetailProgress}.
     */
    public void setDetailMessage(String detail) {
      this.detailMessage = detail != null ? detail : "";
    }

    /**
     * Cancel this task. Interrupts the pool thread (if any), runs the extra
     * cancel action, and removes the task from the loading UI. Cooperative
     * workers must still check {@link #isCancelled()} / interrupt status.
     */
    public void cancel() {
      if (cancelled.compareAndSet(false, true)) {
        Future<?> f = future;
        if (f != null) {
          f.cancel(true);
        }
        Runnable ec = extraCancel;
        if (ec != null) {
          try {
            ec.run();
          } catch (Throwable ignored) {
            // Keep cancelling other tasks.
          }
        }
        complete();
      }
    }

    /** Public hook for Analysis / loaders that need an additional cancel action. */
    public void onCancel(Runnable cancelAction) {
      setExternalCancel(cancelAction);
    }

    /**
     * Mark this task as finished and remove it from the active list.
     * Idempotent — safe to call multiple times. Thread-safe.
     */
    public void complete() {
      if (completed.compareAndSet(false, true)) {
        Runnable cb = onComplete;
        if (cb != null) cb.run();
      }
    }

    void setFuture(Future<?> future) {
      this.future = future;
    }

    void setExternalCancel(Runnable cancelAction) {
      if (cancelAction == null) {
        return;
      }
      Runnable previous = this.extraCancel;
      if (previous == null) {
        this.extraCancel = cancelAction;
        return;
      }
      this.extraCancel = () -> {
        try {
          previous.run();
        } catch (Throwable ignored) {
          // Keep chained cancel actions running.
        }
        try {
          cancelAction.run();
        } catch (Throwable ignored) {
          // Keep chained cancel actions running.
        }
      };
    }

    void setOnComplete(Runnable onComplete) {
      this.onComplete = onComplete;
    }
  }
}
