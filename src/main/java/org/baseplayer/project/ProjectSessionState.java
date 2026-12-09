package org.baseplayer.project;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

import org.baseplayer.features.BedTrack;
import org.baseplayer.features.BigWigTrack;
import org.baseplayer.features.DefaultFeatureTracks;
import org.baseplayer.features.Track;
import org.baseplayer.io.VcfManager;
import org.baseplayer.services.ServiceRegistry;

/**
 * Open-project bookkeeping plus the live {@link ProjectDocument} (session SSOT).
 * Durable settings live on {@link #getDocument()}; save serializes a deep copy of it.
 */
public final class ProjectSessionState {

  private static final ProjectSessionState INSTANCE = new ProjectSessionState();

  private Path file;
  private String name = "Untitled";
  private boolean dirty;
  private boolean suppressDirty;
  private ProjectDocument document = new ProjectDocument();
  private final List<Consumer<ProjectSessionState>> listeners = new ArrayList<>();

  private ProjectSessionState() {}

  public static ProjectSessionState get() {
    return INSTANCE;
  }

  /** Live session document — mutate in place; Save deep-copies this. */
  public ProjectDocument getDocument() {
    if (document == null) {
      document = new ProjectDocument();
    }
    if (document.name == null || document.name.isBlank()) {
      document.name = name;
    }
    return document;
  }

  /** Replace the live document (project open). Does not mark dirty. */
  public void replaceDocument(ProjectDocument doc) {
    this.document = doc != null ? doc : new ProjectDocument();
    if (this.document.name != null && !this.document.name.isBlank()) {
      this.name = this.document.name;
    }
  }

  /** Reset to an empty live document (New Project / clear). */
  public void resetDocument() {
    this.document = new ProjectDocument();
    this.document.name = "Untitled";
  }

  public Path getFile() {
    return file;
  }

  public String getName() {
    return name;
  }

  /**
   * True only when there are unsaved changes <em>and</em> the session has open data.
   * Empty sessions (no samples/tracks/VCFs) are never treated as dirty.
   */
  public boolean isDirty() {
    return dirty && hasOpenSessionData();
  }

  public String getDisplayLabel() {
    String base = (name == null || name.isBlank()) ? "Untitled" : name;
    return isDirty() ? base + " *" : base;
  }

  public void addListener(Consumer<ProjectSessionState> listener) {
    if (listener != null) {
      listeners.add(listener);
    }
  }

  /**
   * Suppress dirty notifications while a session file is being restored.
   * Callers must clear this (typically via {@link #setOpened}) when restore finishes.
   */
  public void setSuppressDirty(boolean suppress) {
    this.suppressDirty = suppress;
  }

  /** True while a project is being opened/restored — skip live-document sync from list listeners. */
  public boolean isSuppressingDirty() {
    return suppressDirty;
  }

  /**
   * Mark dirty only when samples, VCFs, or user feature tracks are open.
   * Clears the dirty flag if the session is empty.
   */
  public void markDirty() {
    if (suppressDirty) {
      return;
    }

    boolean hasData = hasOpenSessionData();
    boolean wasDisplayedDirty = dirty && hasData;

    if (!hasData) {
      if (dirty) {
        dirty = false;
        notifyListeners();
      }
      return;
    }

    dirty = true;
    if (!wasDisplayedDirty) {
      notifyListeners();
    }
  }

  public void markClean() {
    if (dirty) {
      dirty = false;
      notifyListeners();
    } else {
      notifyListeners();
    }
  }

  public void setOpened(Path projectFile, String displayName) {
    this.file = projectFile;
    if (displayName != null && !displayName.isBlank()) {
      this.name = displayName;
    } else if (projectFile != null) {
      String fileName = projectFile.getFileName().toString();
      int dot = fileName.lastIndexOf('.');
      this.name = dot > 0 ? fileName.substring(0, dot) : fileName;
    } else {
      this.name = "Untitled";
    }
    getDocument().name = this.name;
    this.dirty = false;
    this.suppressDirty = false;
    notifyListeners();
  }

  /**
   * Bind a scratch project file without clearing dirty or changing the display name
   * away from Untitled. Used when derived artifacts need a project directory before Save.
   */
  public void bindScratchFile(Path projectFile) {
    if (projectFile == null) {
      return;
    }
    this.file = projectFile;
    if (this.name == null || this.name.isBlank()) {
      this.name = "Untitled";
    }
    getDocument().name = this.name;
    notifyListeners();
  }

  public void clearSession() {
    this.file = null;
    this.name = "Untitled";
    this.dirty = false;
    this.suppressDirty = false;
    resetDocument();
    notifyListeners();
  }

  public void setName(String name) {
    String next = (name == null || name.isBlank()) ? "Untitled" : name;
    if (!Objects.equals(this.name, next)) {
      this.name = next;
      getDocument().name = next;
      notifyListeners();
    }
  }

  /** How 2-sample VCFs are treated in this project. */
  public enum SomaticSampleMode {
    UNSET,
    SOMATIC,
    NOT_SOMATIC;

    public static SomaticSampleMode fromPersisted(String raw) {
      if (raw == null || raw.isBlank()) {
        return UNSET;
      }
      try {
        return SomaticSampleMode.valueOf(raw.trim().toUpperCase());
      } catch (IllegalArgumentException e) {
        return UNSET;
      }
    }
  }

  public SomaticSampleMode getSomaticSampleMode() {
    return SomaticSampleMode.fromPersisted(getDocument().somaticSampleMode);
  }

  public void setSomaticSampleMode(SomaticSampleMode mode) {
    SomaticSampleMode next = mode != null ? mode : SomaticSampleMode.UNSET;
    String persisted = next.name();
    if (!Objects.equals(getDocument().somaticSampleMode, persisted)) {
      getDocument().somaticSampleMode = persisted;
      markDirty();
    }
  }

  /** Tumor-name pattern ({@code *} wildcards); empty when unset. */
  public String getSomaticTumorNamePattern() {
    String pattern = getDocument().somaticTumorNamePattern;
    return pattern != null ? pattern : "";
  }

  public void setSomaticTumorNamePattern(String pattern) {
    String next = pattern != null ? pattern.trim() : "";
    if (!Objects.equals(getDocument().somaticTumorNamePattern, next)) {
      getDocument().somaticTumorNamePattern = next;
      markDirty();
    }
  }

  /** Normal/parental-name pattern ({@code *} wildcards); empty when unset. */
  public String getSomaticNormalNamePattern() {
    String pattern = getDocument().somaticNormalNamePattern;
    return pattern != null ? pattern : "";
  }

  public void setSomaticNormalNamePattern(String pattern) {
    String next = pattern != null ? pattern.trim() : "";
    if (!Objects.equals(getDocument().somaticNormalNamePattern, next)) {
      getDocument().somaticNormalNamePattern = next;
      markDirty();
    }
  }

  /**
   * Whether the live session has anything worth saving (samples, VCFs, or user feature tracks).
   * Built-in default tracks (phyloP / gnomAD) do not count.
   */
  public static boolean hasOpenSessionData() {
    ServiceRegistry services = ServiceRegistry.getInstance();
    if (!services.getSampleRegistry().getSampleTracks().isEmpty()) {
      return true;
    }
    if (VcfManager.getInstance().hasLoadedVcf()) {
      return true;
    }
    for (Track track : services.getFeatureTrackViewportRegistry().getFeatureTracks()) {
      if (track instanceof BedTrack || track instanceof BigWigTrack) {
        return true;
      }
      String ucscId = track.getUcscTrackId();
      if (ucscId != null && !DefaultFeatureTracks.PHYLOP_UCSC_ID.equals(ucscId)) {
        return true;
      }
    }
    return false;
  }

  private void notifyListeners() {
    for (Consumer<ProjectSessionState> listener : new ArrayList<>(listeners)) {
      try {
        listener.accept(this);
      } catch (Exception e) {
        System.err.println("ProjectSessionState listener error: " + e.getMessage());
      }
    }
  }
}
