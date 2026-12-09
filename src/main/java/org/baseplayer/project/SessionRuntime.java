package org.baseplayer.project;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.baseplayer.MainApp;
import org.baseplayer.annotation.AnnotationLoader;
import org.baseplayer.components.sidebars.GenomeSidebar;
import org.baseplayer.controllers.MainController;
import org.baseplayer.draw.DrawStack;
import org.baseplayer.draw.GenomicCanvas;
import org.baseplayer.features.AbstractTrack;
import org.baseplayer.features.BedTrack;
import org.baseplayer.features.BedVariantAnnotation;
import org.baseplayer.features.BigWigTrack;
import org.baseplayer.features.DefaultFeatureTracks;
import org.baseplayer.features.FeatureTrack;
import org.baseplayer.features.MotifTrack;
import org.baseplayer.features.MotifTrackOpen;
import org.baseplayer.features.Track;
import org.baseplayer.genome.ReferenceGenome;
import org.baseplayer.io.SampleDataManager;
import org.baseplayer.io.Settings;
import org.baseplayer.io.UserPreferences;
import org.baseplayer.io.VcfManager;
import org.baseplayer.samples.Sample;
import org.baseplayer.samples.SampleGroup;
import org.baseplayer.samples.SampleTrack;
import org.baseplayer.services.DrawStackManager;
import org.baseplayer.services.FeatureTrackViewportRegistry;
import org.baseplayer.services.InitializationService;
import org.baseplayer.services.SampleRegistry;
import org.baseplayer.services.ServiceRegistry;
import org.baseplayer.services.ThreadRunner;
import org.baseplayer.variant.VariantFilter;
import org.baseplayer.variant.VariantList;
import org.baseplayer.variant.VcfVariantType;
import org.baseplayer.variant.annotation.VariantEffect;

import javafx.application.Platform;
import javafx.scene.paint.Color;
/**
 * Rebuilds ephemeral runtime (handles, caches, FX) from a {@link ProjectDocument}.
 * The document itself is already the live SSOT after {@link ProjectSessionState#replaceDocument}.
 */
public final class SessionRuntime {

  private SessionRuntime() {}

  /**
   * Clear current session data and apply {@code document} (already installed as live doc).
   * Heavy IO runs off the FX thread.
   */
  public static void applyAsync(Path projectFile, ProjectDocument document, Runnable onDone) {
    if (document == null) {
      if (onDone != null) {
        Platform.runLater(onDone);
      }
      return;
    }

    org.baseplayer.StartHub.dismiss();

    List<String> warnings = new ArrayList<>();

    Platform.runLater(() -> {
      ProjectSessionState.get().setSuppressDirty(true);
      SampleDataManager.clearAllData();
      // clearAllData resets the live document — reinstall the project doc.
      ProjectSessionState.get().replaceDocument(document);
      clearUserFeatureTracks();

      // Draw settings (read height, coverage fraction, …) live in user prefs via
      // Settings — never overwrite them from project JSON on open.
      applyGenome(document, warnings);
      applyDarkMode(document.ui != null && document.ui.darkMode);
      applyManeOnly(document.ui == null || document.ui.maneOnly);

      ThreadRunner.get().submit("Opening project…",
          () -> {
            org.baseplayer.services.LoadingManager loading =
                org.baseplayer.services.LoadingManager.get();
            // Kick overall progress early so ETA can estimate after the first second.
            long t0 = System.nanoTime();
            loading.setProgress(0.05);
            loading.setDetailMessage("Restoring sample tracks…");
            restoreSampleTracks(document, projectFile, warnings);
            logOpenPhase("restoreSampleTracks", t0);

            t0 = System.nanoTime();
            loading.setProgress(0.28);
            loading.setDetailMessage("Opening VCF files…");
            restoreVcfs(document, projectFile, warnings);
            logOpenPhase("restoreVcfs", t0);

            Map<String, VariantList> cachedVariants = Map.of();
            try {
              t0 = System.nanoTime();
              loading.setProgress(0.42);
              loading.setDetailMessage("Reading variant cache…");
              cachedVariants = VariantCacheStore.readSessionCache(projectFile, warnings);
              logOpenPhase("readVariantCache", t0);
            } catch (Exception e) {
              warnings.add("Failed to read variant cache: " + e.getMessage());
            }

            t0 = System.nanoTime();
            loading.setProgress(0.55);
            loading.setDetailMessage("Restoring matrices…");
            restoreMatrices(document, projectFile, warnings);
            logOpenPhase("restoreMatrices", t0);

            // Feature file IO off FX; publish list on FX with filters/stacks.
            t0 = System.nanoTime();
            loading.setProgress(0.68);
            loading.setDetailMessage("Restoring feature tracks…");
            List<Track> preparedFeatures = buildFeatureTracks(document, projectFile, warnings);
            logOpenPhase("buildFeatureTracks", t0);

            t0 = System.nanoTime();
            loading.setProgress(0.74);
            loading.setDetailMessage("Applying view…");
            final List<Track> featuresToAdd = preparedFeatures;
            runOnFxAndWait(() -> {
              long fx0 = System.nanoTime();
              publishFeatureTracks(featuresToAdd);
              restoreFiltersAndViewports(document);
              restoreStacks(document);
              restoreUiDividers(document);
              String name = document.name;
              ProjectSessionState.get().setOpened(projectFile, name);
              if (projectFile != null) {
                UserPreferences.addRecentProject(projectFile.toFile());
              }
              logOpenPhase("fxPublishView", fx0);
            });
            logOpenPhase("applyViewTotal", t0);

            boolean usedCache = false;
            if (cachedVariants != null && !cachedVariants.isEmpty()) {
              t0 = System.nanoTime();
              loading.setProgress(0.82);
              loading.setDetailMessage("Installing variant cache…");
              usedCache = VcfManager.getInstance().installCachedVariantLists(cachedVariants);
              logOpenPhase("installCachedVariantLists", t0);
            }

            t0 = System.nanoTime();
            loading.setProgress(0.88);
            loading.setDetailMessage("Installing analysis cache…");
            try {
              AnalysisResultStore.installSessionCache(projectFile, warnings);
            } catch (Exception e) {
              warnings.add("Failed to install analysis cache: " + e.getMessage());
            }
            logOpenPhase("installAnalysisCache", t0);

            final boolean cacheInstalled = usedCache;
            t0 = System.nanoTime();
            loading.setProgress(0.94);
            loading.setDetailMessage("Opening Analysis…");
            runOnFxAndWait(() -> {
              long fx0 = System.nanoTime();
              // Sample tracks + matrices are live — rematch named Signal datasets now.
              org.baseplayer.analysis.ComparisonContext.get()
                  .restoreSignalDatasetsAfterTracks(document);

              boolean hasVcf = VcfManager.getInstance().hasLoadedVcf();
              boolean hasSignal =
                  org.baseplayer.analysis.manager.AnalysisManagerFacade.hasSignalDatasets()
                      || org.baseplayer.analysis.manager.AnalysisManagerFacade
                          .hasComparableSignalData();
              if (hasVcf) {
                if (!cacheInstalled) {
                  VcfManager.getInstance().loadVariantsForCurrentView();
                }
                org.baseplayer.analysis.manager.AnalysisManagerFacade.open(
                    MainApp.stage, VcfManager.getInstance(), null);
                org.baseplayer.controllers.MainController.initializeLoadRegionButton();
                org.baseplayer.controllers.MainController.addLoadRegionButtonToViewport();
              }
              if (hasSignal) {
                if (hasVcf) {
                  org.baseplayer.analysis.manager.AnalysisManagerController signalCtrl =
                      org.baseplayer.analysis.manager.AnalysisManagerFacade.getController();
                  if (signalCtrl != null) {
                    signalCtrl.refreshSignalSources();
                    signalCtrl.selectSignalMode();
                  }
                } else {
                  org.baseplayer.analysis.manager.AnalysisManagerFacade.openForSignalAnalysis();
                }
              }
              GenomicCanvas.update.set(!GenomicCanvas.update.get());
              logOpenPhase("fxOpenAnalysis", fx0);
            });
            logOpenPhase("openAnalysisTotal", t0);

            loading.clearDetail();
            loading.setProgress(1.0);
            return Boolean.TRUE;
          },
          ignored -> {
            try {
              if (!warnings.isEmpty()) {
                System.err.println("Session open warnings:");
                for (String w : warnings) {
                  System.err.println("  - " + w);
                }
              }
              if (onDone != null) {
                onDone.run();
              }
            } finally {
              ProjectSessionState.get().setSuppressDirty(false);
            }
          });
    });
  }

  private static void logOpenPhase(String phase, long startNanos) {
    long ms = (System.nanoTime() - startNanos) / 1_000_000L;
    if (ms >= 50) {
      System.out.println("[project-open] " + phase + " " + ms + "ms");
    }
  }

  static VariantFilter filterFromSpec(ProjectDocument.VariantFilterSpec spec) {
    return restoreFilter(spec);
  }

  private static void applyGenome(ProjectDocument document, List<String> warnings) {
    String genomeId = document.genome != null ? document.genome.id : null;
    if (genomeId == null || genomeId.isBlank()) {
      genomeId = Settings.get().getLastGenome();
    }
    if (genomeId == null || genomeId.isBlank()) {
      return;
    }

    InitializationService init = new InitializationService();
    List<ReferenceGenome> genomes = init.loadAvailableGenomes();
    ReferenceGenome match = null;
    for (ReferenceGenome g : genomes) {
      if (genomeId.equals(g.getName())) {
        match = g;
        break;
      }
    }
    if (match == null) {
      warnings.add("Genome not found: " + genomeId);
      return;
    }
    Settings.get().setLastGenome(match.getName());
    String annotation = document.genome != null ? document.genome.annotation : null;
    if (annotation != null && !annotation.isBlank()) {
      Settings.get().setLastAnnotation(annotation);
    }
    init.selectReferenceGenome(match);

    if (!GenomeSidebar.syncFromSettings()) {
      AnnotationLoader.loadCytobands();
      AnnotationLoader.loadGenesBackground();
    }
  }

  private static void applyDarkMode(boolean wantDark) {
    if (MainApp.darkMode != wantDark) {
      MainApp.setDarkMode();
    }
  }

  private static void applyManeOnly(boolean maneOnly) {
    for (DrawStack stack : ServiceRegistry.getInstance().getDrawStackManager().getStacks()) {
      if (stack.chromosomeCanvas != null) {
        stack.chromosomeCanvas.setShowManeOnly(maneOnly);
      }
    }
  }

  private static void clearUserFeatureTracks() {
    ServiceRegistry.getInstance().getFeatureTrackViewportRegistry().clearFeatureTracks();
  }

  private static void restoreSampleTracks(
      ProjectDocument document, Path projectFile, List<String> warnings) {
    SampleRegistry registry = ServiceRegistry.getInstance().getSampleRegistry();
    restoreSampleGroups(document, registry);
    org.baseplayer.analysis.ComparisonContext.get().ensureBound();
    org.baseplayer.analysis.ComparisonContext.get().loadFromDocument(document);
    if (document.sampleTracks == null) {
      return;
    }

    // Build tracks off the FX thread; publish the ObservableList on FX only.
    List<SampleTrack> restored = new ArrayList<>();
    List<Path> salmonPaths = new ArrayList<>();
    List<Path> otherTablePaths = new ArrayList<>();
    for (ProjectDocument.SampleTrackSpec trackSpec : document.sampleTracks) {
      if (trackSpec == null) {
        continue;
      }
      try {
        SampleTrack track = null;
        if (trackSpec.samples == null || trackSpec.samples.isEmpty()) {
          if (trackSpec.displayName != null && !trackSpec.displayName.isBlank()) {
            track = new SampleTrack(trackSpec.displayName);
          }
        } else {
          for (ProjectDocument.SampleFileSpec fileSpec : trackSpec.samples) {
            if (fileSpec == null) {
              continue;
            }
            String type = fileSpec.type == null ? "" : fileSpec.type.toUpperCase(Locale.ROOT);

            if ("VCF".equals(type)) {
              if (track == null) {
                track = new SampleTrack(
                    trackSpec.displayName != null ? trackSpec.displayName : "Sample");
              }
              Path path = PathResolver.resolve(fileSpec.path, fileSpec.pathRelative, projectFile);
              if (path != null && path.toFile().exists()) {
                Sample vcfSample = new Sample(path, Sample.DataType.VCF);
                vcfSample.visible = fileSpec.visible;
                vcfSample.overlay = fileSpec.overlay;
                track.addSample(vcfSample);
              } else if (fileSpec.path != null || fileSpec.pathRelative != null) {
                warnings.add("Missing VCF: "
                    + (fileSpec.path != null ? fileSpec.path : fileSpec.pathRelative));
              }
              continue;
            }

            if ("NAME".equals(type) || (fileSpec.path == null && fileSpec.pathRelative == null)) {
              if (track == null) {
                track = new SampleTrack(
                    trackSpec.displayName != null ? trackSpec.displayName : "Sample");
              }
              continue;
            }

            Path path = PathResolver.resolve(fileSpec.path, fileSpec.pathRelative, projectFile);
            if (path == null || !path.toFile().exists()) {
              warnings.add("Missing sample file: "
                  + (fileSpec.path != null ? fileSpec.path : fileSpec.pathRelative));
              continue;
            }
            // TABLE (Salmon / mapped tables): collect paths and load after tracks exist
            // so Salmon can share one SharedMatrixLoci across samples.
            if ("TABLE".equals(type)) {
              if (track == null) {
                track = new SampleTrack(
                    trackSpec.displayName != null ? trackSpec.displayName : "Sample");
                if (trackSpec.displayName != null && !trackSpec.displayName.isBlank()) {
                  track.setCustomName(trackSpec.displayName);
                }
              }
              if (org.baseplayer.io.table.SalmonQuantOpen.isSalmonQuantPath(path)) {
                if (!salmonPaths.contains(path)) {
                  salmonPaths.add(path);
                }
              } else if (!otherTablePaths.contains(path)) {
                otherTablePaths.add(path);
              }
              continue;
            }
            Sample sample;
            if ("BED".equals(type)) {
              BedTrack bed = new BedTrack(path);
              sample = new Sample(path, bed);
            } else if ("BIGWIG".equals(type)) {
              BigWigTrack bw = new BigWigTrack(path);
              bw.setVisible(true);
              bw.setOnDataLoaded(() -> GenomicCanvas.update.set(!GenomicCanvas.update.get()));
              sample = new Sample(path, bw);
            } else if ("BAM".equals(type) || type.isEmpty()) {
              sample = new Sample(path);
            } else {
              warnings.add("Unknown sample type: " + type);
              continue;
            }
            sample.visible = fileSpec.visible;
            sample.overlay = fileSpec.overlay;
            if (track == null) {
              track = new SampleTrack(sample);
              if (trackSpec.displayName != null && !trackSpec.displayName.isBlank()) {
                track.setCustomName(trackSpec.displayName);
              }
            } else {
              track.addSample(sample);
            }
          }
        }
        if (track == null) {
          continue;
        }
        applySignalLayout(track, trackSpec.signalLayout);
        applyTrackGroupMembership(track, trackSpec.groupIds, registry);
        applyTrackTags(track, trackSpec.tags);
        applyTrackInclusionAndMetadata(track, trackSpec);
        restored.add(track);
      } catch (Exception e) {
        warnings.add("Failed to restore sample track "
            + trackSpec.displayName + ": " + e.getMessage());
      }
    }
    if (restored.isEmpty() && salmonPaths.isEmpty() && otherTablePaths.isEmpty()) {
      return;
    }
    runOnFxAndWait(() -> {
      long fx0 = System.nanoTime();
      // One list mutation — per-add side effects are O(N²) and freeze FX on big projects.
      registry.beginBatchTrackMutation();
      try {
        registry.getSampleTracks().setAll(restored);
        registry.getSampleList().clear();
        for (SampleTrack track : restored) {
          registry.getSampleList().add(track.getDisplayName());
        }
      } finally {
        registry.endBatchTrackMutation();
      }
      if (!restored.isEmpty()) {
        registry.includeNewTracksAtEndResetHeight();
      }
      logOpenPhase("fxPublishSampleTracks(" + restored.size() + ")", fx0);
    });
    restoreTableSamples(salmonPaths, otherTablePaths, warnings, projectFile);
  }

  /**
   * Reload Salmon {@code .sf} / mapped TABLE files after sample-track skeletons exist.
   */
  private static void restoreTableSamples(
      List<Path> salmonPaths,
      List<Path> otherTablePaths,
      List<String> warnings,
      Path projectFile) {
    if ((salmonPaths == null || salmonPaths.isEmpty())
        && (otherTablePaths == null || otherTablePaths.isEmpty())) {
      return;
    }
    if (salmonPaths != null && !salmonPaths.isEmpty()) {
      SampleDataManager.restoreSalmonQuantForSession(salmonPaths, warnings, projectFile);
    }
    if (otherTablePaths != null) {
      for (Path path : otherTablePaths) {
        SampleDataManager.restoreMappedTableForSession(path, warnings);
      }
    }
  }

  /** Run {@code action} on the FX thread and wait (no-op wait when already on FX). */
  private static void runOnFxAndWait(Runnable action) {
    if (action == null) {
      return;
    }
    if (Platform.isFxApplicationThread()) {
      action.run();
      return;
    }
    CountDownLatch latch = new CountDownLatch(1);
    Platform.runLater(() -> {
      try {
        action.run();
      } finally {
        latch.countDown();
      }
    });
    try {
      if (!latch.await(60, TimeUnit.SECONDS)) {
        System.err.println("Timed out waiting for FX publish during project restore");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /**
   * Legacy subgroup id → parent root id. Cleared after each restore.
   * Also stores inferred tags for members of named Parental/Marker subgroups.
   */
  private static Map<Integer, Integer> legacySubgroupToParent = Map.of();
  private static Map<Integer, org.baseplayer.samples.SampleTag> legacySubgroupTag = Map.of();

  private static void restoreSampleGroups(ProjectDocument document, SampleRegistry registry) {
    if (registry == null) {
      return;
    }
    List<SampleGroup> flatGroups = new ArrayList<>();
    Map<Integer, Integer> childToParent = new LinkedHashMap<>();
    Map<Integer, org.baseplayer.samples.SampleTag> childTag = new LinkedHashMap<>();
    Map<Integer, ProjectDocument.SampleGroupSpec> specsById = new LinkedHashMap<>();

    if (document != null && document.sampleGroups != null) {
      for (ProjectDocument.SampleGroupSpec spec : document.sampleGroups) {
        if (spec == null || spec.id < 0) {
          continue;
        }
        specsById.put(spec.id, spec);
      }
      for (ProjectDocument.SampleGroupSpec spec : specsById.values()) {
        int parentId = spec.parentGroupId;
        if (parentId >= 0 && specsById.containsKey(parentId) && parentId != spec.id) {
          // Subgroup → merge into parent; infer tag from name.
          childToParent.put(spec.id, parentId);
          org.baseplayer.samples.SampleTag inferred = inferTagFromLegacyGroupName(spec.name);
          if (inferred != null) {
            childTag.put(spec.id, inferred);
          }
          continue;
        }
        Color color = null;
        if (spec.color != null && !spec.color.isBlank()) {
          try {
            color = Color.web(spec.color);
          } catch (Exception ignored) {
            color = null;
          }
        }
        SampleGroup group = new SampleGroup(spec.id, spec.name, color);
        // Legacy projects omit the field → included.
        group.setIncludedInProject(spec.includedInProject == null || spec.includedInProject);
        flatGroups.add(group);
      }
    }
    legacySubgroupToParent = childToParent;
    legacySubgroupTag = childTag;
    registry.replaceSampleGroups(flatGroups);
  }

  private static org.baseplayer.samples.SampleTag inferTagFromLegacyGroupName(String name) {
    if (name == null || name.isBlank()) {
      return null;
    }
    String n = name.trim().toLowerCase(Locale.ROOT);
    if (n.contains("marker")) {
      return org.baseplayer.samples.SampleTag.MARKER;
    }
    if (n.contains("parental") || n.contains("parent")) {
      return org.baseplayer.samples.SampleTag.PARENTAL;
    }
    if (n.contains("mother") || n.equals("mom") || n.equals("maternal")) {
      return org.baseplayer.samples.SampleTag.MOTHER;
    }
    if (n.contains("father") || n.equals("dad") || n.equals("paternal")) {
      return org.baseplayer.samples.SampleTag.FATHER;
    }
    if (n.contains("child") || n.contains("daughter") || n.contains("son") || n.contains("proband")) {
      return org.baseplayer.samples.SampleTag.CHILD;
    }
    return null;
  }

  private static void applyTrackInclusionAndMetadata(
      SampleTrack track, ProjectDocument.SampleTrackSpec trackSpec) {
    if (track == null || trackSpec == null) {
      return;
    }
    track.setIncludedInProject(
        trackSpec.includedInProject == null || Boolean.TRUE.equals(trackSpec.includedInProject));
    track.setMetadata(trackSpec.metadata);
  }

  private static void applyTrackGroupMembership(
      SampleTrack track, List<Integer> groupIds, SampleRegistry registry) {
    if (track == null) {
      return;
    }
    track.clearGroup();
    if (groupIds == null || groupIds.isEmpty() || registry == null) {
      return;
    }
    for (Integer groupId : groupIds) {
      if (groupId == null || groupId < 0) {
        continue;
      }
      int resolved = groupId;
      Integer parent = legacySubgroupToParent.get(groupId);
      if (parent != null) {
        resolved = parent;
        org.baseplayer.samples.SampleTag tag = legacySubgroupTag.get(groupId);
        if (tag != null) {
          track.addTag(tag);
        }
      }
      if (registry.getSampleGroup(resolved) != null) {
        track.addGroupId(resolved);
      }
    }
  }

  private static void applySignalLayout(SampleTrack track, String layoutName) {
    if (track == null) {
      return;
    }
    if (layoutName == null || layoutName.isBlank()) {
      track.setSignalLayout(SampleTrack.SignalLayout.OVERLAY);
      return;
    }
    try {
      track.setSignalLayout(SampleTrack.SignalLayout.valueOf(layoutName.trim().toUpperCase(Locale.ROOT)));
    } catch (IllegalArgumentException e) {
      track.setSignalLayout(SampleTrack.SignalLayout.OVERLAY);
    }
  }

  private static void applyTrackTags(SampleTrack track, List<String> tagNames) {
    if (track == null || tagNames == null || tagNames.isEmpty()) {
      return;
    }
    for (String raw : tagNames) {
      org.baseplayer.samples.SampleTag tag = org.baseplayer.samples.SampleTag.fromName(raw);
      if (tag != null) {
        track.addTag(tag);
      }
    }
  }

  private static void restoreVcfs(ProjectDocument document, Path projectFile, List<String> warnings) {
    // path → visible if any listing sample is visible
    LinkedHashMap<String, Boolean> pathVisibility = new LinkedHashMap<>();
    if (document.sampleTracks != null) {
      for (ProjectDocument.SampleTrackSpec trackSpec : document.sampleTracks) {
        if (trackSpec == null || trackSpec.samples == null) {
          continue;
        }
        for (ProjectDocument.SampleFileSpec fileSpec : trackSpec.samples) {
          if (fileSpec == null || fileSpec.type == null) {
            continue;
          }
          if (!"VCF".equalsIgnoreCase(fileSpec.type)) {
            continue;
          }
          Path path = PathResolver.resolve(fileSpec.path, fileSpec.pathRelative, projectFile);
          if (path == null || !path.toFile().exists()) {
            warnings.add("Missing VCF: "
                + (fileSpec.path != null ? fileSpec.path : fileSpec.pathRelative));
            continue;
          }
          String key = path.toAbsolutePath().normalize().toString();
          boolean visible = fileSpec.visible;
          pathVisibility.merge(key, visible, (a, b) -> a || b);
        }
      }
    }

    if (pathVisibility.isEmpty()) {
      return;
    }

    Map<String, ProjectDocument.VcfMetaSpec> metaByPath = new HashMap<>();
    if (document.vcfMetas != null) {
      for (ProjectDocument.VcfMetaSpec meta : document.vcfMetas) {
        if (meta == null) {
          continue;
        }
        Path path = PathResolver.resolve(meta.path, meta.pathRelative, projectFile);
        if (path == null) {
          continue;
        }
        metaByPath.put(path.toAbsolutePath().normalize().toString(), meta);
      }
    }

    List<File> needOpen = new ArrayList<>();
    for (Map.Entry<String, Boolean> entry : pathVisibility.entrySet()) {
      String key = entry.getKey();
      boolean visible = Boolean.TRUE.equals(entry.getValue());
      ProjectDocument.VcfMetaSpec meta = metaByPath.get(key);
      if (meta != null) {
        VcfManager.VcfData registered =
            VcfMetaPersistence.registerFromMeta(meta, projectFile, warnings);
        if (registered != null) {
          // Mate index missing for single-sided visible SVs — rebuild once.
          if (visible
              && registered.getMateBreakpointIndex() == null
              && registered.getBreakendStyle()
                  == org.baseplayer.io.readers.VcfReader.InterChromBreakendStyle.SINGLE_SIDED) {
            VcfManager.getInstance().prepareMateSupportInline(registered);
          }
          continue;
        }
      }
      // No usable meta: open only when at least one sample listing is visible.
      if (visible) {
        needOpen.add(Path.of(key).toFile());
      }
    }

    if (!needOpen.isEmpty()) {
      SampleDataManager.loadVcfFilesForSessionRestore(needOpen, warnings);
    }
  }

  private static void restoreMatrices(
      ProjectDocument document, Path projectFile, List<String> warnings) {
    if (document.matrices == null || document.matrices.isEmpty()) {
      return;
    }
    for (ProjectDocument.MatrixSpec matrixSpec : document.matrices) {
      if (matrixSpec == null) {
        continue;
      }
      Path path = PathResolver.resolve(matrixSpec.path, matrixSpec.pathRelative, projectFile);
      if (path == null || !path.toFile().exists()) {
        warnings.add("Missing matrix: "
            + (matrixSpec.path != null ? matrixSpec.path : matrixSpec.pathRelative));
        continue;
      }
      org.baseplayer.io.table.MatrixTableOpen.MatrixOpenSpec openSpec =
          matrixOpenSpecFromDocument(matrixSpec);
      SampleDataManager.restoreMatrixForSession(path, openSpec, warnings, projectFile);
    }
  }

  private static org.baseplayer.io.table.MatrixTableOpen.MatrixOpenSpec matrixOpenSpecFromDocument(
      ProjectDocument.MatrixSpec matrixSpec) {
    org.baseplayer.io.table.MatrixKeyMode mode = org.baseplayer.io.table.MatrixKeyMode.GENE_ID;
    if (matrixSpec.mode != null && !matrixSpec.mode.isBlank()) {
      try {
        mode = org.baseplayer.io.table.MatrixKeyMode.valueOf(matrixSpec.mode.trim());
      } catch (IllegalArgumentException ignored) {
        // keep default
      }
    }
    org.baseplayer.components.MatrixSampleMappingDialog.Policy policy = null;
    if (matrixSpec.sampleMappingPolicy != null && !matrixSpec.sampleMappingPolicy.isBlank()) {
      try {
        policy = org.baseplayer.components.MatrixSampleMappingDialog.Policy.valueOf(
            matrixSpec.sampleMappingPolicy.trim());
      } catch (IllegalArgumentException ignored) {
        // null → MERGE via mappingPolicyOrMerge
      }
    }
    return new org.baseplayer.io.table.MatrixTableOpen.MatrixOpenSpec(
        mode,
        matrixSpec.headerRow,
        matrixSpec.startZeroBased,
        matrixSpec.keyColumnStart,
        matrixSpec.firstSampleColumn,
        policy);
  }

  /**
   * Construct feature tracks off the FX thread (BED/BigWig IO). Caller publishes
   * via {@link #publishFeatureTracks} on FX.
   */
  private static List<Track> buildFeatureTracks(
      ProjectDocument document, Path projectFile, List<String> warnings) {
    List<Track> built = new ArrayList<>();
    if (document == null || document.featureTracks == null) {
      return built;
    }
    FeatureTrackViewportRegistry features =
        ServiceRegistry.getInstance().getFeatureTrackViewportRegistry();

    for (ProjectDocument.FeatureTrackSpec spec : document.featureTracks) {
      if (spec == null || spec.kind == null) {
        continue;
      }
      String kind = spec.kind.toLowerCase(Locale.ROOT);
      try {
        switch (kind) {
          case "bed" -> {
            Path path = PathResolver.resolve(spec.path, spec.pathRelative, projectFile);
            if (path == null || !path.toFile().exists()) {
              warnings.add("Missing BED track: " + spec.path);
              break;
            }
            BedTrack bed = new BedTrack(path);
            applyFeatureAppearance(bed, spec);
            bed.startFeatureNameDiscovery();
            built.add(bed);
          }
          case "bigwig" -> {
            Path path = PathResolver.resolve(spec.path, spec.pathRelative, projectFile);
            if (path == null || !path.toFile().exists()) {
              warnings.add("Missing BigWig track: " + spec.path);
              break;
            }
            BigWigTrack bw = new BigWigTrack(path);
            applyFeatureAppearance(bw, spec);
            built.add(bw);
          }
          case "jaspar" -> {
            Path path = PathResolver.resolve(spec.path, spec.pathRelative, projectFile);
            if (path == null || !path.toFile().exists()) {
              warnings.add("Missing JASPAR track: " + spec.path);
              break;
            }
            Set<String> motifIds = spec.motifIds == null
                ? Set.of()
                : new LinkedHashSet<>(spec.motifIds);
            MotifTrack motif = MotifTrackOpen.openWithSelection(path, motifIds);
            if (spec.motifPvalue != null) {
              motif.setPvalue(spec.motifPvalue);
            }
            applyFeatureAppearance(motif, spec);
            built.add(motif);
          }
          case "ucsc" -> {
            Track existing = findFeatureByUcscId(features, spec.ucscTrackId);
            if (existing != null) {
              applyFeatureAppearance(existing, spec);
            } else if (spec.ucscTrackId != null && !spec.ucscTrackId.isBlank()) {
              String display = spec.displayName != null ? spec.displayName : spec.ucscTrackId;
              FeatureTrack track = FeatureTrack.forUcscTrack(spec.ucscTrackId, display);
              applyFeatureAppearance(track, spec);
              built.add(track);
            }
          }
          case "gnomad" -> {
            Track existing = findGnomadTrack(features);
            if (existing != null) {
              applyFeatureAppearance(existing, spec);
            } else {
              FeatureTrack gnomad = DefaultFeatureTracks.createGnomad();
              applyFeatureAppearance(gnomad, spec);
              built.add(gnomad);
            }
          }
          default -> { /* ignore */ }
        }
      } catch (Exception e) {
        warnings.add("Failed to restore feature track (" + kind + "): " + e.getMessage());
      }
    }
    return built;
  }

  private static void publishFeatureTracks(List<Track> tracks) {
    if (tracks == null || tracks.isEmpty()) {
      return;
    }
    FeatureTrackViewportRegistry features =
        ServiceRegistry.getInstance().getFeatureTrackViewportRegistry();
    for (Track track : tracks) {
      if (track != null) {
        features.addFeatureTrack(track);
      }
    }
  }

  private static Track findFeatureByUcscId(FeatureTrackViewportRegistry features, String ucscId) {
    if (ucscId == null) {
      return null;
    }
    for (Track track : features.getFeatureTracks()) {
      if (ucscId.equals(track.getUcscTrackId())) {
        return track;
      }
    }
    return null;
  }

  private static Track findGnomadTrack(FeatureTrackViewportRegistry features) {
    for (Track track : features.getFeatureTracks()) {
      if (DefaultFeatureTracks.isGnomad(track)) {
        return track;
      }
    }
    return null;
  }

  private static void applyFeatureAppearance(Track track, ProjectDocument.FeatureTrackSpec spec) {
    track.setVisible(spec.visible);
    if (spec.color != null && track instanceof AbstractTrack abstractTrack) {
      try {
        abstractTrack.setColor(Color.web(spec.color));
      } catch (Exception ignored) { /* keep */ }
    }
    if (spec.min != null) {
      track.setMinValue(spec.min);
    }
    if (spec.max != null) {
      track.setMaxValue(spec.max);
    }
    if (track instanceof BedTrack bed) {
      BedVariantAnnotation.Mode mode =
          BedVariantAnnotation.Mode.fromPersisted(spec.variantAnnotationMode);
      if (mode != BedVariantAnnotation.Mode.OFF) {
        // Avoid rebuilding VCF chains during session restore; filters apply later.
        bed.setVariantAnnotationMode(mode);
      }
    }
  }

  private static void restoreFiltersAndViewports(ProjectDocument document) {
    SampleRegistry samples = ServiceRegistry.getInstance().getSampleRegistry();
    FeatureTrackViewportRegistry features =
        ServiceRegistry.getInstance().getFeatureTrackViewportRegistry();

    // Keep ClassFilterSpec control-AF fields aligned with ControlFilesSpec before
    // building the runtime filter (UI scrape / live writes use ControlFilesSpec).
    SessionDocumentSync.syncControlAfIntoVariantFilter(document);
    VariantFilter filter = restoreFilter(document.variantFilter);
    restoreSessionAvailableFilters(document.variantFilter);
    VcfManager.getInstance().applyFilter(filter);

    if (document.sampleFilter != null) {
      samples.applyTextSubsetQuery(
          document.sampleFilter.query != null ? document.sampleFilter.query : "");
    }

    if (document.sampleViewport != null) {
      applyViewport(samples, document.sampleViewport);
      restoreMasterBand(samples, document.sampleViewport, true);
    }
    if (document.featureViewport != null) {
      applyViewport(features, document.featureViewport);
      restoreMasterBand(features, document.featureViewport, false);
    }
  }

  private static void restoreMasterBand(
      org.baseplayer.services.TrackViewportRegistry registry,
      ProjectDocument.ViewportSpec spec,
      boolean defaultAggregatesEnabled) {
    if (spec == null || registry == null) {
      return;
    }
    boolean aggregatesOn = spec.masterAggregatesEnabled != null
        ? spec.masterAggregatesEnabled
        : defaultAggregatesEnabled;
    // Set property first so height restore is not snapped away by sync logic.
    registry.masterAggregatesEnabledProperty().set(aggregatesOn);
    if (aggregatesOn && spec.masterBandHeight > 0) {
      registry.setMasterBandHeightPixels(spec.masterBandHeight);
    } else if (!aggregatesOn) {
      registry.setMasterBandHeightPixels(
          org.baseplayer.services.TrackViewportRegistry.DEFAULT_MASTER_BAND_HEIGHT_PIXELS);
    }
  }

  private static void applyViewport(
      org.baseplayer.services.TrackViewportRegistry registry,
      ProjectDocument.ViewportSpec spec) {
    if (spec == null) {
      return;
    }
    double viewportHeight = registry.getTrackViewportHeightPixels();
    if (viewportHeight <= 0) {
      viewportHeight = Math.max(1, (spec.last - spec.first + 1) * Math.max(1, spec.rowHeight));
    }
    if (spec.first >= 0 && spec.last >= spec.first) {
      registry.setVisibleTrackRange(
          spec.first,
          spec.last,
          spec.rowHeight > 0 ? spec.rowHeight : Double.NaN,
          spec.scroll,
          viewportHeight);
    }
  }

  private static void restoreUiDividers(ProjectDocument document) {
    if (document.ui == null) {
      return;
    }
    MainController main = MainController.get();
    if (main == null) {
      return;
    }
    main.applyDividerPositions(document.ui);
  }

  private static void restoreStacks(ProjectDocument document) {
    DrawStackManager stackManager = ServiceRegistry.getInstance().getDrawStackManager();
    List<DrawStack> stacks = stackManager.getStacks();
    if (document.stacks == null || document.stacks.isEmpty() || stacks.isEmpty()) {
      return;
    }

    int n = Math.min(stacks.size(), document.stacks.size());
    for (int i = 0; i < n; i++) {
      ProjectDocument.StackSpec spec = document.stacks.get(i);
      if (spec == null || spec.chromosome == null) {
        continue;
      }
      stacks.get(i).navigateTo(spec.chromosome, spec.viewStart, spec.viewEnd);
    }
  }

  private static VariantFilter restoreFilter(ProjectDocument.VariantFilterSpec spec) {
    VariantFilter filter = new VariantFilter();
    if (spec == null) {
      return filter;
    }

    boolean hasNested =
        (spec.point != null && spec.point.allowedTypes != null && !spec.point.allowedTypes.isEmpty())
            || (spec.sv != null && spec.sv.allowedTypes != null && !spec.sv.allowedTypes.isEmpty());

    VariantFilter point;
    VariantFilter sv;
    if (hasNested) {
      point = restoreClassFilter(spec.point);
      sv = restoreClassFilter(spec.sv);
    } else {
      point = new VariantFilter();
      point.setMinQuality(spec.minQuality);
      point.setMinDepth(spec.minDepth);
      point.setMinAlleleFraction(spec.minAlleleFraction);
      point.setMaxAlleleFraction(spec.maxAlleleFraction);
      point.setCancerGenesOnly(spec.cancerGenesOnly);
      point.setMinSharedSamples(spec.minSharedSamples > 0 ? spec.minSharedSamples : 1);
      point.setMaxSharedSamples(spec.maxSharedSamples > 0 ? spec.maxSharedSamples : Integer.MAX_VALUE);
      point.setGeneLevel(spec.geneLevel);
      point.setComparisonWindowBp(Math.max(0, spec.comparisonWindowBp));
      EnumSet<VcfVariantType> types = EnumSet.noneOf(VcfVariantType.class);
      if (spec.allowedTypes != null) {
        for (String name : spec.allowedTypes) {
          try {
            types.add(VcfVariantType.valueOf(name));
          } catch (Exception ignored) { /* skip */ }
        }
      }
      EnumSet<VcfVariantType> pointTypes = EnumSet.copyOf(
          org.baseplayer.variant.VariantTypeVisuals.VariantClass.POINT.allTypes());
      pointTypes.retainAll(types);
      if (pointTypes.isEmpty()) {
        for (VcfVariantType t : types) {
          if (org.baseplayer.variant.VariantTypeVisuals.isPoint(t)) {
            pointTypes.add(t);
          }
        }
      }
      if (pointTypes.isEmpty()) {
        pointTypes = org.baseplayer.variant.VariantTypeVisuals.VariantClass.POINT.allTypes();
      }
      point.setAllowedTypes(pointTypes);
      if (spec.allowedEffects != null && !spec.allowedEffects.isEmpty()) {
        EnumSet<VariantEffect> effects = EnumSet.noneOf(VariantEffect.class);
        for (String name : spec.allowedEffects) {
          try {
            effects.add(VariantEffect.valueOf(name));
          } catch (Exception ignored) { /* skip */ }
        }
        point.setAllowedEffects(effects);
      }
      if (spec.infoFieldFilters != null) {
        point.setInfoFieldFilters(new HashMap<>(spec.infoFieldFilters));
      }
      if (spec.formatFieldFilters != null) {
        point.setFormatFieldFilters(new HashMap<>(spec.formatFieldFilters));
      }
      if (spec.allowedFilterValues != null) {
        point.setAllowedFilterValues(new HashSet<>(spec.allowedFilterValues));
      }
      if (spec.excludedFilterValues != null) {
        point.setExcludedFilterValues(new HashSet<>(spec.excludedFilterValues));
      }

      sv = new VariantFilter();
      EnumSet<VcfVariantType> svTypes = EnumSet.noneOf(VcfVariantType.class);
      for (VcfVariantType t : types) {
        if (org.baseplayer.variant.VariantTypeVisuals.isStructural(t)) {
          svTypes.add(t);
        }
      }
      sv.setAllowedTypes(svTypes);
      sv.setAllowedEffects(EnumSet.allOf(VariantEffect.class));
      sv.setMinQuality(spec.minQuality);
      sv.setMinSharedSamples(spec.minSharedSamples > 0 ? spec.minSharedSamples : 1);
      sv.setMaxSharedSamples(spec.maxSharedSamples > 0 ? spec.maxSharedSamples : Integer.MAX_VALUE);
      sv.setGeneLevel(spec.geneLevel);
      sv.setComparisonWindowBp(Math.max(0, spec.comparisonWindowBp));
    }

    filter.setClassSlices(point, sv);
    resolveGroupTrackIndices(filter);
    return filter;
  }

  private static void restoreComparisonRoles(
      VariantFilter filter, ProjectDocument.ClassFilterSpec spec) {
    if (filter == null || spec == null) {
      return;
    }
    if (spec.presentMatchMode != null && !spec.presentMatchMode.isBlank()) {
      try {
        filter.setPresentMatchMode(
            VariantFilter.PresentMatchMode.valueOf(spec.presentMatchMode.trim().toUpperCase(Locale.ROOT)));
      } catch (IllegalArgumentException ignored) {
        filter.setPresentMatchMode(VariantFilter.PresentMatchMode.ALL);
      }
    }
    Map<org.baseplayer.samples.SampleTag, VariantFilter.GroupRole> tagRoles =
        new java.util.EnumMap<>(org.baseplayer.samples.SampleTag.class);
    Map<Integer, VariantFilter.GroupRole> legacyRoles = new HashMap<>();
    if (spec.groupRoles != null) {
      for (ProjectDocument.GroupRoleSpec roleSpec : spec.groupRoles) {
        if (roleSpec == null || roleSpec.role == null || roleSpec.role.isBlank()) {
          continue;
        }
        try {
          VariantFilter.GroupRole role =
              VariantFilter.GroupRole.valueOf(roleSpec.role.trim().toUpperCase(Locale.ROOT));
          if (role == VariantFilter.GroupRole.IGNORE) {
            continue;
          }
          if (roleSpec.tag != null && !roleSpec.tag.isBlank()) {
            org.baseplayer.samples.SampleTag tag =
                org.baseplayer.samples.SampleTag.fromName(roleSpec.tag);
            if (tag != null) {
              tagRoles.put(tag, role);
            }
          } else if (roleSpec.groupId != Integer.MIN_VALUE) {
            legacyRoles.put(roleSpec.groupId, role);
          }
        } catch (IllegalArgumentException ignored) {
          // skip
        }
      }
    }
    if (!tagRoles.isEmpty()) {
      filter.setTagRoles(tagRoles);
    } else {
      filter.setGroupRoles(legacyRoles);
    }
  }

  private static void resolveGroupTrackIndices(VariantFilter filter) {
    if (filter == null) {
      return;
    }
    if (filter.getPointSlice() != null) {
      resolveGroupTrackIndicesLocal(filter.getPointSlice());
    }
    if (filter.getSvSlice() != null) {
      resolveGroupTrackIndicesLocal(filter.getSvSlice());
    }
    resolveGroupTrackIndicesLocal(filter);
  }

  private static void resolveGroupTrackIndicesLocal(VariantFilter filter) {
    if (filter == null) {
      return;
    }
    if (filter.getTagRoles() != null && !filter.getTagRoles().isEmpty()) {
      filter.rebuildTagCohortsFromRegistry();
      return;
    }
    if (filter.getGroupRoles() == null || filter.getGroupRoles().isEmpty()) {
      return;
    }
    Map<Integer, Set<Integer>> byGroup = new HashMap<>();
    for (Integer id : filter.getGroupRoles().keySet()) {
      byGroup.put(id, new HashSet<>());
    }
    SampleRegistry registry = ServiceRegistry.getInstance().getSampleRegistry();
    List<SampleTrack> tracks = registry.getSampleTracks();
    for (int i = 0; i < tracks.size(); i++) {
      SampleTrack track = tracks.get(i);
      if (track == null) {
        continue;
      }
      if (!track.hasGroup()) {
        Set<Integer> ungrouped = byGroup.get(VariantFilter.UNGROUPED_COHORT_ID);
        if (ungrouped != null) {
          ungrouped.add(i);
        }
        continue;
      }
      for (int cohortId : track.getGroupIds()) {
        Set<Integer> indices = byGroup.get(cohortId);
        if (indices != null) {
          indices.add(i);
        }
      }
    }
    filter.setGroupTrackIndices(byGroup);
    Map<Integer, Integer> scopes = new HashMap<>();
    for (Integer groupId : byGroup.keySet()) {
      if (groupId != null) {
        scopes.put(groupId, groupId);
      }
    }
    filter.setGroupLineageScope(scopes);
  }

  private static VariantFilter restoreClassFilter(ProjectDocument.ClassFilterSpec spec) {
    VariantFilter filter = new VariantFilter();
    if (spec == null) {
      filter.setAllowedTypes(EnumSet.noneOf(VcfVariantType.class));
      return filter;
    }
    filter.setMinQuality(spec.minQuality);
    filter.setMinDepth(spec.minDepth);
    filter.setMinAlleleFraction(spec.minAlleleFraction);
    filter.setMaxAlleleFraction(spec.maxAlleleFraction);
    filter.setCancerGenesOnly(spec.cancerGenesOnly);
    filter.setMinSvLengthBp(spec.minSvLengthBp);
    filter.setMaxSvLengthBp(spec.maxSvLengthBp > 0 ? spec.maxSvLengthBp : Long.MAX_VALUE);
    filter.setMinSharedSamples(spec.minSharedSamples > 0 ? spec.minSharedSamples : 1);
    filter.setMaxSharedSamples(spec.maxSharedSamples > 0 ? spec.maxSharedSamples : Integer.MAX_VALUE);
    filter.setGeneLevel(spec.geneLevel);
    filter.setComparisonWindowBp(Math.max(0, spec.comparisonWindowBp));
    restoreComparisonRoles(filter, spec);
    EnumSet<VcfVariantType> types = EnumSet.noneOf(VcfVariantType.class);
    if (spec.allowedTypes != null) {
      for (String name : spec.allowedTypes) {
        try {
          types.add(VcfVariantType.valueOf(name));
        } catch (Exception ignored) { /* skip */ }
      }
    }
    filter.setAllowedTypes(types);
    if (spec.allowedEffects != null && !spec.allowedEffects.isEmpty()) {
      EnumSet<VariantEffect> effects = EnumSet.noneOf(VariantEffect.class);
      for (String name : spec.allowedEffects) {
        try {
          effects.add(VariantEffect.valueOf(name));
        } catch (Exception ignored) { /* skip */ }
      }
      filter.setAllowedEffects(effects);
    }
    if (spec.infoFieldFilters != null) {
      filter.setInfoFieldFilters(new HashMap<>(spec.infoFieldFilters));
    }
    if (spec.formatFieldFilters != null) {
      filter.setFormatFieldFilters(new HashMap<>(spec.formatFieldFilters));
    }
    if (spec.allowedFilterValues != null) {
      filter.setAllowedFilterValues(new HashSet<>(spec.allowedFilterValues));
    }
    if (spec.excludedFilterValues != null) {
      filter.setExcludedFilterValues(new HashSet<>(spec.excludedFilterValues));
    }
    filter.setFilterByControlAf(spec.filterByControlAf);
    filter.setMaxControlAf(spec.maxControlAf > 0 ? spec.maxControlAf : 0.01);
    boolean clinVarFilter = spec.filterByClinVarSignificance
        || LegacyClinVarCompat.legacyRequire(spec)
        || LegacyClinVarCompat.legacyPathogenic(spec);
    filter.setFilterByClinVarSignificance(clinVarFilter);
    java.util.EnumSet<org.baseplayer.variant.annotation.ClinVarAnnotator.SignificanceClass> classes =
        org.baseplayer.variant.ui.components.ControlFilesPanel.parseClinVarClasses(
            spec.clinVarSignificanceClasses);
    if (classes.isEmpty() && LegacyClinVarCompat.legacyPathogenic(spec)) {
      classes = java.util.EnumSet.of(
          org.baseplayer.variant.annotation.ClinVarAnnotator.SignificanceClass.PATHOGENIC);
    } else if (classes.isEmpty() && clinVarFilter) {
      classes = java.util.EnumSet.allOf(
          org.baseplayer.variant.annotation.ClinVarAnnotator.SignificanceClass.class);
    }
    filter.setAllowedClinVarClasses(classes);
    return filter;
  }

  private static void restoreSessionAvailableFilters(ProjectDocument.VariantFilterSpec spec) {
    EnumSet<VcfVariantType> types = EnumSet.noneOf(VcfVariantType.class);
    EnumSet<VariantEffect> effects = EnumSet.noneOf(VariantEffect.class);
    if (spec != null) {
      if (spec.availableTypes != null) {
        for (String name : spec.availableTypes) {
          try {
            types.add(VcfVariantType.valueOf(name));
          } catch (Exception ignored) { /* skip */ }
        }
      }
      if (spec.availableEffects != null) {
        for (String name : spec.availableEffects) {
          try {
            effects.add(VariantEffect.valueOf(name));
          } catch (Exception ignored) { /* skip */ }
        }
      }
    }
    if (types.isEmpty() && effects.isEmpty()) {
      VcfManager.getInstance().clearSessionAvailableFilters();
    } else {
      VcfManager.getInstance().setSessionAvailableFilters(types, effects);
    }
  }
}
