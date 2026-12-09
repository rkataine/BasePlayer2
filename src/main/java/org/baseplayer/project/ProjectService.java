package org.baseplayer.project;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.baseplayer.io.UserPreferences;
import org.baseplayer.services.LoadingManager;
import org.baseplayer.services.ThreadRunner;

import javafx.application.Platform;

/**
 * Save/load orchestration for the live {@link ProjectDocument} SSOT.
 * Durable state is mutated on the live document; save deep-copies it.
 * Load replaces the document and rebuilds runtime via {@link SessionRuntime}.
 */
public final class ProjectService {

  private ProjectService() {}

  /**
   * Sync volatile runtime into the live document, then return a deep copy for IO.
   * Prefer mutating the live document directly; this sync is the save-time safety net.
   * Call on the FX thread.
   */
  public static ProjectDocument snapshotForSave(Path projectFile) {
    SessionDocumentSync.syncAll(projectFile);
    ProjectDocument snap = ProjectSerializer.deepCopy(ProjectSessionState.get().getDocument());
    finalizeDocumentName(snap, projectFile);
    return snap;
  }

  /** @deprecated use {@link #snapshotForSave(Path)} — kept for any external callers. */
  @Deprecated
  public static ProjectDocument capture(Path projectFile) {
    return snapshotForSave(projectFile);
  }

  public static void save(Path projectFile) throws IOException {
    if (projectFile == null) {
      throw new IllegalArgumentException("projectFile is required");
    }
    ProjectDocument doc = snapshotForSave(projectFile);
    writeDocumentAndCache(doc, projectFile);
    ProjectSessionState.get().replaceDocument(ProjectSerializer.deepCopy(doc));
    ProjectSessionState.get().setOpened(projectFile, doc.name);
    UserPreferences.addRecentProject(projectFile.toFile());
  }

  /**
   * Register the loading popup immediately, then snapshot on FX and write JSON +
   * caches in the background. (Previously snapshot ran before submit, so large
   * projects sat with no UI feedback for seconds.)
   */
  public static void saveAsync(Path projectFile, Runnable onSuccess, java.util.function.Consumer<Exception> onError) {
    if (projectFile == null) {
      if (onError != null) {
        onError.accept(new IllegalArgumentException("projectFile is required"));
      }
      return;
    }

    final Exception[] error = new Exception[1];
    ThreadRunner.get().submit("Saving project…",
        () -> {
          LoadingManager loading = LoadingManager.get();
          loading.setProgress(0.05);
          loading.setDetailMessage("Preparing project…");
          ProjectDocument snapshot;
          try {
            snapshot = snapshotForSaveOnFx(projectFile);
          } catch (Exception e) {
            error[0] = e;
            return null;
          }
          if (snapshot == null) {
            error[0] = new IOException("Session snapshot failed");
            return null;
          }

          loading.setProgress(0.35);
          loading.setDetailMessage("Writing project…");
          try {
            writeDocumentAndCache(snapshot, projectFile);
            loading.clearDetail();
            loading.setProgress(1.0);
            return snapshot;
          } catch (Exception e) {
            error[0] = e;
            return null;
          }
        },
        snapshot -> {
          if (snapshot == null || error[0] != null) {
            Exception err = error[0] != null
                ? error[0]
                : new IOException("Session save failed");
            if (onError != null) {
              onError.accept(err);
            }
            return;
          }
          ProjectSessionState.get().replaceDocument(ProjectSerializer.deepCopy(snapshot));
          ProjectSessionState.get().setOpened(projectFile, snapshot.name);
          UserPreferences.addRecentProject(projectFile.toFile());
          if (onSuccess != null) {
            onSuccess.run();
          }
        });
  }

  /** Run {@link #snapshotForSave} on the FX thread (required for divider / UI sync). */
  private static ProjectDocument snapshotForSaveOnFx(Path projectFile) throws Exception {
    if (Platform.isFxApplicationThread()) {
      return snapshotForSave(projectFile);
    }
    AtomicReference<ProjectDocument> ref = new AtomicReference<>();
    AtomicReference<Exception> err = new AtomicReference<>();
    CountDownLatch latch = new CountDownLatch(1);
    Platform.runLater(() -> {
      try {
        ref.set(snapshotForSave(projectFile));
      } catch (Exception e) {
        err.set(e);
      } finally {
        latch.countDown();
      }
    });
    if (!latch.await(120, TimeUnit.SECONDS)) {
      throw new IOException("Timed out preparing project snapshot");
    }
    if (err.get() != null) {
      throw err.get();
    }
    return ref.get();
  }

  /**
   * Install {@code document} as the live SSOT and rebuild runtime from it.
   */
  public static void loadAsync(Path projectFile, ProjectDocument document, Runnable onDone) {
    if (document != null) {
      ProjectSessionState.get().replaceDocument(document);
    }
    SessionRuntime.applyAsync(projectFile, document, onDone);
  }

  private static void finalizeDocumentName(ProjectDocument doc, Path projectFile) {
    if (doc == null || projectFile == null) {
      return;
    }
    if (doc.name == null || doc.name.isBlank()) {
      String fn = projectFile.getFileName().toString();
      int dot = fn.lastIndexOf('.');
      doc.name = dot > 0 ? fn.substring(0, dot) : fn;
    }
  }

  private static void writeDocumentAndCache(ProjectDocument doc, Path projectFile) throws IOException {
    ProjectSerializer.write(doc, projectFile);
    try {
      VariantCacheStore.writeSessionCache(projectFile);
    } catch (Exception e) {
      System.err.println("Failed to write variant session cache: " + e.getMessage());
      e.printStackTrace();
      if (e instanceof IOException io) {
        throw io;
      }
      throw new IOException("Failed to write variant session cache", e);
    }
    try {
      MatrixCacheStore.writeSessionCache(projectFile);
    } catch (Exception e) {
      System.err.println("Failed to write matrix session cache: " + e.getMessage());
      e.printStackTrace();
      if (e instanceof IOException io) {
        throw io;
      }
      throw new IOException("Failed to write matrix session cache", e);
    }
    try {
      AnalysisResultStore.writeSessionCache(projectFile);
    } catch (Exception e) {
      System.err.println("Failed to write analysis session cache: " + e.getMessage());
      e.printStackTrace();
      if (e instanceof IOException io) {
        throw io;
      }
      throw new IOException("Failed to write analysis session cache", e);
    }
  }
}
