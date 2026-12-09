package org.baseplayer.variant;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.baseplayer.MainApp;
import org.baseplayer.components.SomaticSampleDialogs;
import org.baseplayer.project.ProjectSessionState;
import org.baseplayer.project.ProjectSessionState.SomaticSampleMode;

import javafx.application.Platform;

/**
 * Resolves which sample column(s) to map from a 2-column VCF before tracks are created.
 * Uses project somatic mode, name / first-variant GT heuristics on {@link VariantLoader},
 * and optional FX dialogs for ambiguous cases.
 */
public final class SomaticSampleResolver {

  private SomaticSampleResolver() {}

  /** Shared state for one multi-file open so prompts happen once. */
  public static final class BatchContext {
    /** Remembered tumor-pick rule for remaining ambiguous files in this open. */
    public BatchTumorRule batchTumorRule = BatchTumorRule.NONE;
  }

  public enum BatchTumorRule {
    NONE,
    /** Prefer the column whose name has an NK/TK-style {@code tk} token. */
    PREFER_TK,
    /** Prefer the non–hom-ref column from the first variant's GT. */
    PREFER_FIRST_VARIANT_ALT,
    PREFER_FIRST_COLUMN,
    PREFER_SECOND_COLUMN
  }

  /**
   * @param allowDialogs false for session restore (heuristics + saved preference only)
   * @param batch optional; when non-null, somatic-mode and tumor-pick answers apply across files
   */
  public static void resolve(VariantLoader loader, boolean allowDialogs, BatchContext batch) {
    if (loader == null) {
      return;
    }
    List<String> samples = loader.getVcfSampleNames();
    if (samples == null || samples.size() != 2) {
      return;
    }

    ProjectSessionState session = ProjectSessionState.get();
    SomaticSampleMode mode = session.getSomaticSampleMode();

    if (mode == SomaticSampleMode.UNSET) {
      if (!allowDialogs) {
        // Restore: keep constructor heuristics; do not invent a preference.
        return;
      }
      boolean somatic = askSomaticMode(samples.get(0), samples.get(1), loader);
      mode = somatic ? SomaticSampleMode.SOMATIC : SomaticSampleMode.NOT_SOMATIC;
      session.setSomaticSampleMode(mode);
    }

    if (mode == SomaticSampleMode.NOT_SOMATIC) {
      loader.clearDetectedNormalSample();
      return;
    }

    // Re-run after mode/pattern may have changed in the dialog (constructor ran earlier).
    loader.clearDetectedNormalSample();
    loader.redetectSomaticNormal();
    if (loader.getDetectedNormalSample() != null) {
      return;
    }

    if (batch != null && batch.batchTumorRule != BatchTumorRule.NONE) {
      applyBatchRule(loader, batch.batchTumorRule);
      return;
    }

    if (!allowDialogs) {
      return;
    }

    String defaultTumor = defaultTumorGuess(loader);
    SomaticSampleDialogs.TumorPickResult pick = askTumorSample(
        samples.get(0), samples.get(1), defaultTumor);
    if (pick == null || pick.tumorSample() == null) {
      // Cancelled: still skip a normal when the first-variant GT guess is clear.
      if (defaultTumor != null) {
        loader.applyTumorSample(defaultTumor);
      }
      return;
    }
    loader.applyTumorSample(pick.tumorSample());
    if (batch != null && pick.applyToRestOfBatch()) {
      batch.batchTumorRule = inferBatchRule(samples, pick.tumorSample(), defaultTumor);
    }
  }

  private static boolean askSomaticMode(String sample1, String sample2, VariantLoader loader) {
    String fileHint = loader.getVcfPath() != null
        ? loader.getVcfPath().getFileName().toString()
        : "this VCF";
    Boolean result = runOnFxAndWait(() ->
        SomaticSampleDialogs.askSomaticMode(MainApp.stage, fileHint, sample1, sample2));
    return Boolean.TRUE.equals(result);
  }

  private static SomaticSampleDialogs.TumorPickResult askTumorSample(
      String sample1,
      String sample2,
      String defaultTumor) {
    return runOnFxAndWait(() ->
        SomaticSampleDialogs.askTumorSample(MainApp.stage, sample1, sample2, defaultTumor));
  }

  private static String defaultTumorGuess(VariantLoader loader) {
    List<String> samples = loader.getVcfSampleNames();
    if (samples == null || samples.size() != 2) {
      return null;
    }
    ProjectSessionState session = ProjectSessionState.get();
    String fromNames = VariantLoader.guessTumorFromNames(
        samples.get(0),
        samples.get(1),
        session.getSomaticTumorNamePattern(),
        session.getSomaticNormalNamePattern());
    if (fromNames != null) {
      return fromNames;
    }
    String fromGt = loader.guessTumorFromFirstVariantGt();
    if (fromGt != null) {
      return fromGt;
    }
    return samples.get(0);
  }

  private static BatchTumorRule inferBatchRule(
      List<String> samples, String tumor, String gtGuessTumor) {
    if (samples == null || samples.size() != 2 || tumor == null) {
      return BatchTumorRule.NONE;
    }
    String other = samples.get(0).equals(tumor) ? samples.get(1) : samples.get(0);
    String tumorLower = tumor.toLowerCase();
    String otherLower = other.toLowerCase();
    if (VariantLoader.hasToken(tumorLower, "tk")
        && VariantLoader.hasToken(otherLower, "nk")
        && !VariantLoader.hasToken(tumorLower, "nk")) {
      return BatchTumorRule.PREFER_TK;
    }
    if (tumor.equals(gtGuessTumor)) {
      return BatchTumorRule.PREFER_FIRST_VARIANT_ALT;
    }
    return samples.get(0).equals(tumor)
        ? BatchTumorRule.PREFER_FIRST_COLUMN
        : BatchTumorRule.PREFER_SECOND_COLUMN;
  }

  private static void applyBatchRule(VariantLoader loader, BatchTumorRule rule) {
    List<String> samples = loader.getVcfSampleNames();
    if (samples.size() != 2 || rule == null || rule == BatchTumorRule.NONE) {
      return;
    }
    String tumor = switch (rule) {
      case PREFER_FIRST_COLUMN -> samples.get(0);
      case PREFER_SECOND_COLUMN -> samples.get(1);
      case PREFER_TK -> {
        String a = samples.get(0);
        String b = samples.get(1);
        boolean aTk = VariantLoader.hasToken(a.toLowerCase(), "tk");
        boolean bTk = VariantLoader.hasToken(b.toLowerCase(), "tk");
        if (aTk && !bTk) {
          yield a;
        }
        if (bTk && !aTk) {
          yield b;
        }
        yield defaultTumorGuess(loader);
      }
      case PREFER_FIRST_VARIANT_ALT -> defaultTumorGuess(loader);
      case NONE -> null;
    };
    if (tumor != null) {
      loader.applyTumorSample(tumor);
    }
  }

  private static <T> T runOnFxAndWait(Supplier<T> action) {
    if (Platform.isFxApplicationThread()) {
      return runWithLoadingPopupSuppressed(action);
    }
    CountDownLatch latch = new CountDownLatch(1);
    AtomicReference<T> ref = new AtomicReference<>();
    Platform.runLater(() -> {
      try {
        ref.set(runWithLoadingPopupSuppressed(action));
      } finally {
        latch.countDown();
      }
    });
    try {
      latch.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    return ref.get();
  }

  /**
   * Loading UI can stack above modal stages; suspend registered windows for the
   * duration of the somatic dialog so the user can interact.
   */
  private static <T> T runWithLoadingPopupSuppressed(Supplier<T> action) {
    try (org.baseplayer.ui.WindowSuspender _ =
        org.baseplayer.ui.WindowSuspender.suspend(org.baseplayer.MainApp.stage)) {
      return action.get();
    }
  }
}
