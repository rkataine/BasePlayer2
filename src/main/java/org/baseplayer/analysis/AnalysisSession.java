package org.baseplayer.analysis;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import org.baseplayer.analysis.allelecn.AlleleCnEvent;
import org.baseplayer.samples.SampleTrack;
import org.baseplayer.services.SampleRegistry;
import org.baseplayer.utils.ChromosomeNames;

import javafx.beans.property.BooleanProperty;
import javafx.beans.property.IntegerProperty;
import javafx.beans.property.SimpleBooleanProperty;
import javafx.beans.property.SimpleIntegerProperty;
import org.baseplayer.analysis.grid.CompactTableGrid;
import org.baseplayer.analysis.grid.FeatureValueBundle;
import org.baseplayer.analysis.grid.FeatureValueMatrix;
import org.baseplayer.analysis.grid.ValueGrid;
import org.baseplayer.analysis.groupstat.GroupStatEngine;
import org.baseplayer.analysis.groupstat.GroupStatResult;
import org.baseplayer.analysis.groupstat.GroupStatTest;
import org.baseplayer.analysis.pattern.SamplePatternEngine;
import org.baseplayer.analysis.signal.AlleleCnEventMatrix;
import org.baseplayer.analysis.signal.SignalAnnotator;
import org.baseplayer.analysis.signal.SignalChannel;
import org.baseplayer.analysis.signal.SignalChannels;
import org.baseplayer.analysis.signal.SignalComparisonFilter;
import org.baseplayer.analysis.signal.SignalComparisonSettings;
import org.baseplayer.analysis.signal.SignalEventDirection;
import org.baseplayer.analysis.signal.SignalScaleInfer;
import org.baseplayer.analysis.signal.SignalSourceSpec;
import org.baseplayer.analysis.signal.SignalValueThresholds;
import org.baseplayer.analysis.signal.SignalValueType;

/**
 * Holds last analysis results per mode for tables and aggregate canvas sync.
 * Signal state is sliced per {@link org.baseplayer.analysis.signal.SignalDataset};
 * accessors operate on the active dataset buffer.
 */
public final class AnalysisSession {

  private static final AnalysisSession INSTANCE = new AnalysisSession();

  private final Map<AnalysisMode, GroupStatResult> results = new EnumMap<>(AnalysisMode.class);
  private final Map<AnalysisMode, GroupStatResult> filteredResults = new EnumMap<>(AnalysisMode.class);
  private final Map<AnalysisMode, FeatureValueMatrix> matrices = new EnumMap<>(AnalysisMode.class);
  private final IntegerProperty generation = new SimpleIntegerProperty(0);
  private final BooleanProperty showOnAggregate = new SimpleBooleanProperty(true);
  /** Show allele-CN representative genotype (AA/BB/?) in annotation table and Excel. */
  private final BooleanProperty showAlleleCnGenotype = new SimpleBooleanProperty(false);
  /** Group ids hidden from aggregate stack rows (clickable row labels). */
  private final Set<Integer> hiddenAggregateGroupIds = new HashSet<>();
  private AnalysisMode activeCanvasMode = AnalysisMode.SIGNAL;

  /** Per-dataset Signal state; active buffer fields below mirror the selected slice. */
  private final Map<String, SignalSlice> signalSlices = new LinkedHashMap<>();
  private String activeSignalDatasetId;

  private DifferenceThresholds thresholds = new DifferenceThresholds();
  private SignalValueThresholds valueThresholds = new SignalValueThresholds();
  private GroupStatResult annotationResult;
  private GroupStatResult filteredAnnotationResult;
  private FeatureValueBundle signalBundle;
  /** Gene-matrix SSOT grid or sparse collect matrix for Signal annotate/compare. */
  private ValueGrid signalGrid;
  private SignalComparisonSettings signalComparison = new SignalComparisonSettings();
  private GroupStatTest groupStatTest = GroupStatTest.AUTO;
  private EffectMode effectMode = EffectMode.AUTO;
  private boolean effectModeUserOverride;
  private SignalValueType inferredValueType = SignalValueType.RAW;
  private String scaleDetectSummary = "";
  private double minMeanPrefilter;
  /** Active Signal-slice pattern result (mirrored via {@link SignalSlice}). */
  private SamplePatternEngine.Result lastPatternResult;
  /** Point/SV pattern results (not part of Signal slices). */
  private final Map<AnalysisMode, SamplePatternEngine.Result> mutationPatternResults =
      new EnumMap<>(AnalysisMode.class);
  private SignalSourceSpec signalSpec = new SignalSourceSpec();
  private final CopyOnWriteArrayList<Consumer<AnalysisSession>> listeners = new CopyOnWriteArrayList<>();

  /**
   * When allele-CN annotation is present, sample/master canvases paint Gain/Loss/LOH
   * only where a kept gene×event locus overlaps for that sample (Sample Comparison +
   * type filters). Volatile snapshot rebuilt with {@link #rebuildAlleleCnPaintKeepSet()}.
   */
  private volatile boolean alleleCnPaintGateActive;
  private volatile List<AlleleCnPaintLocus> alleleCnPaintKeepLoci = List.of();

  /**
   * Gene×event locus retained in the filtered annotation (canvas paint gate).
   * {@code presentTracks} are samples with that event at the gene (bundle presence).
   */
  public record AlleleCnPaintLocus(
      String chromKey,
      long start1Based,
      long end1Based,
      AlleleCnEvent event,
      Set<SampleTrack> presentTracks) {}

  private AnalysisSession() {}

  public static AnalysisSession get() {
    return INSTANCE;
  }

  /** Ensure an empty slice exists for {@code datasetId}. */
  public synchronized void ensureSignalSlice(String datasetId) {
    if (datasetId == null || datasetId.isBlank()) {
      return;
    }
    signalSlices.computeIfAbsent(datasetId, id -> new SignalSlice());
  }

  public synchronized String getActiveSignalDatasetId() {
    return activeSignalDatasetId;
  }

  /**
   * Switch the active Signal buffer to {@code datasetId}, stashing the previous
   * active slice first.
   */
  public synchronized void setActiveSignalDatasetId(String datasetId) {
    if (datasetId != null && datasetId.equals(activeSignalDatasetId)) {
      return;
    }
    stashActiveSlice();
    activeSignalDatasetId = datasetId;
    if (datasetId != null) {
      ensureSignalSlice(datasetId);
      restoreSlice(datasetId);
    } else {
      resetActiveSignalBuffer();
    }
    rebuildAlleleCnPaintKeepSet();
    generation.set(generation.get() + 1);
    notifyListeners();
  }

  /** Remove one dataset slice (tab closed / emptied). */
  public synchronized void clearSignalSlice(String datasetId) {
    if (datasetId == null) {
      return;
    }
    signalSlices.remove(datasetId);
    if (datasetId.equals(activeSignalDatasetId)) {
      activeSignalDatasetId = null;
      resetActiveSignalBuffer();
      results.remove(AnalysisMode.SIGNAL);
      filteredResults.remove(AnalysisMode.SIGNAL);
      matrices.remove(AnalysisMode.SIGNAL);
    }
    generation.set(generation.get() + 1);
    notifyListeners();
  }

  public synchronized Set<String> signalSliceIds() {
    return Set.copyOf(signalSlices.keySet());
  }

  private void stashActiveSlice() {
    if (activeSignalDatasetId == null) {
      return;
    }
    SignalSlice slice = signalSlices.computeIfAbsent(activeSignalDatasetId, id -> new SignalSlice());
    slice.thresholds = thresholds != null ? thresholds.copy() : new DifferenceThresholds();
    slice.valueThresholds = valueThresholds != null
        ? valueThresholds.copy()
        : new SignalValueThresholds();
    slice.annotationResult = annotationResult;
    slice.filteredAnnotationResult = filteredAnnotationResult;
    slice.signalBundle = signalBundle;
    slice.signalGrid = signalGrid;
    slice.signalComparison = signalComparison != null
        ? signalComparison.copy()
        : new SignalComparisonSettings();
    slice.groupStatTest = groupStatTest;
    slice.effectMode = effectMode;
    slice.effectModeUserOverride = effectModeUserOverride;
    slice.inferredValueType = inferredValueType;
    slice.scaleDetectSummary = scaleDetectSummary;
    slice.minMeanPrefilter = minMeanPrefilter;
    slice.lastPatternResult = lastPatternResult;
    slice.signalSpec = signalSpec != null ? signalSpec : new SignalSourceSpec();
    slice.groupResult = results.get(AnalysisMode.SIGNAL);
    slice.filteredGroupResult = filteredResults.get(AnalysisMode.SIGNAL);
    slice.matrix = matrices.get(AnalysisMode.SIGNAL);
  }

  private void restoreSlice(String datasetId) {
    SignalSlice slice = signalSlices.get(datasetId);
    if (slice == null) {
      resetActiveSignalBuffer();
      results.remove(AnalysisMode.SIGNAL);
      filteredResults.remove(AnalysisMode.SIGNAL);
      matrices.remove(AnalysisMode.SIGNAL);
      return;
    }
    thresholds = slice.thresholds != null ? slice.thresholds.copy() : new DifferenceThresholds();
    valueThresholds = slice.valueThresholds != null
        ? slice.valueThresholds.copy()
        : new SignalValueThresholds();
    annotationResult = slice.annotationResult;
    filteredAnnotationResult = slice.filteredAnnotationResult;
    signalBundle = slice.signalBundle;
    signalGrid = slice.signalGrid;
    signalComparison = slice.signalComparison != null
        ? slice.signalComparison.copy()
        : new SignalComparisonSettings();
    groupStatTest = slice.groupStatTest != null ? slice.groupStatTest : GroupStatTest.AUTO;
    effectMode = slice.effectMode != null ? slice.effectMode : EffectMode.AUTO;
    effectModeUserOverride = slice.effectModeUserOverride;
    inferredValueType = slice.inferredValueType != null ? slice.inferredValueType : SignalValueType.RAW;
    scaleDetectSummary = slice.scaleDetectSummary != null ? slice.scaleDetectSummary : "";
    minMeanPrefilter = slice.minMeanPrefilter;
    lastPatternResult = slice.lastPatternResult;
    signalSpec = slice.signalSpec != null ? slice.signalSpec : new SignalSourceSpec();
    if (slice.groupResult != null) {
      results.put(AnalysisMode.SIGNAL, slice.groupResult);
    } else {
      results.remove(AnalysisMode.SIGNAL);
    }
    if (slice.filteredGroupResult != null) {
      filteredResults.put(AnalysisMode.SIGNAL, slice.filteredGroupResult);
    } else {
      filteredResults.remove(AnalysisMode.SIGNAL);
    }
    if (slice.matrix != null) {
      matrices.put(AnalysisMode.SIGNAL, slice.matrix);
    } else {
      matrices.remove(AnalysisMode.SIGNAL);
    }
    rebuildAlleleCnPaintKeepSet();
  }

  private void resetActiveSignalBuffer() {
    thresholds = new DifferenceThresholds();
    valueThresholds = new SignalValueThresholds();
    annotationResult = null;
    filteredAnnotationResult = null;
    signalBundle = null;
    signalGrid = null;
    signalComparison = new SignalComparisonSettings();
    groupStatTest = GroupStatTest.AUTO;
    effectMode = EffectMode.AUTO;
    effectModeUserOverride = false;
    inferredValueType = SignalValueType.RAW;
    scaleDetectSummary = "";
    minMeanPrefilter = 0;
    lastPatternResult = null;
    signalSpec = new SignalSourceSpec();
    clearAlleleCnPaintKeepSet();
  }

  public IntegerProperty generationProperty() {
    return generation;
  }

  public BooleanProperty showOnAggregateProperty() {
    return showOnAggregate;
  }

  public boolean isShowOnAggregate() {
    return showOnAggregate.get();
  }

  public void setShowOnAggregate(boolean show) {
    showOnAggregate.set(show);
    notifyListeners();
  }

  public BooleanProperty showAlleleCnGenotypeProperty() {
    return showAlleleCnGenotype;
  }

  public boolean isShowAlleleCnGenotype() {
    return showAlleleCnGenotype.get();
  }

  public void setShowAlleleCnGenotype(boolean show) {
    showAlleleCnGenotype.set(show);
    notifyListeners();
  }

  public synchronized boolean isAggregateGroupVisible(int groupId) {
    return !hiddenAggregateGroupIds.contains(groupId);
  }

  public synchronized Set<Integer> getHiddenAggregateGroupIds() {
    return Collections.unmodifiableSet(new HashSet<>(hiddenAggregateGroupIds));
  }

  public synchronized void setAggregateGroupVisible(int groupId, boolean visible) {
    if (visible) {
      if (!hiddenAggregateGroupIds.remove(groupId)) {
        return;
      }
    } else if (!hiddenAggregateGroupIds.add(groupId)) {
      return;
    }
    notifyListeners();
  }

  /** Show or hide every listed group on the aggregate band (one notify). */
  public synchronized void setAggregateGroupsVisible(
      Iterable<Integer> groupIds, boolean visible) {
    if (groupIds == null) {
      return;
    }
    boolean changed = false;
    for (Integer groupId : groupIds) {
      if (groupId == null) {
        continue;
      }
      if (visible) {
        changed |= hiddenAggregateGroupIds.remove(groupId);
      } else {
        changed |= hiddenAggregateGroupIds.add(groupId);
      }
    }
    if (changed) {
      notifyListeners();
    }
  }

  public synchronized void toggleAggregateGroupVisible(int groupId) {
    if (hiddenAggregateGroupIds.contains(groupId)) {
      hiddenAggregateGroupIds.remove(groupId);
    } else {
      hiddenAggregateGroupIds.add(groupId);
    }
    notifyListeners();
  }

  public AnalysisMode getActiveCanvasMode() {
    return activeCanvasMode;
  }

  public void setActiveCanvasMode(AnalysisMode mode) {
    if (mode != null) {
      this.activeCanvasMode = AnalysisMode.fromPersisted(mode.name());
      notifyListeners();
    }
  }

  public synchronized DifferenceThresholds getThresholds() {
    return thresholds.copy();
  }

  public synchronized void setThresholds(DifferenceThresholds thresholds) {
    this.thresholds = thresholds != null ? thresholds.copy() : new DifferenceThresholds();
    refilterAll();
    generation.set(generation.get() + 1);
    notifyListeners();
  }

  public synchronized SignalValueThresholds getValueThresholds() {
    return valueThresholds.copy();
  }

  public synchronized void setValueThresholds(SignalValueThresholds valueThresholds) {
    this.valueThresholds = valueThresholds != null
        ? valueThresholds.copy()
        : new SignalValueThresholds();
    refilterAnnotation();
    rebuildAlleleCnPaintKeepSet();
    generation.set(generation.get() + 1);
    notifyListeners();
  }

  public synchronized SignalSourceSpec getSignalSpec() {
    return signalSpec;
  }

  public synchronized void setSignalSpec(SignalSourceSpec signalSpec) {
    if (signalSpec != null) {
      this.signalSpec = signalSpec;
    }
  }

  /** Re-apply allele-CN type filters + Sample Comparison without recollecting. */
  public synchronized void refilterSignalAnnotation() {
    refilterAnnotation();
    rebuildAlleleCnPaintKeepSet();
    stashActiveSlice();
    generation.set(generation.get() + 1);
    notifyListeners();
  }

  public synchronized GroupStatTest getGroupStatTest() {
    return groupStatTest;
  }

  public synchronized void setGroupStatTest(GroupStatTest test) {
    this.groupStatTest = test != null ? test : GroupStatTest.AUTO;
    notifyListeners();
  }

  public synchronized EffectMode getEffectMode() {
    return effectMode;
  }

  public synchronized void setEffectMode(EffectMode mode) {
    setEffectMode(mode, true);
  }

  public synchronized void setEffectMode(EffectMode mode, boolean userOverride) {
    this.effectMode = mode != null ? mode : EffectMode.AUTO;
    if (userOverride) {
      this.effectModeUserOverride = true;
    }
    notifyListeners();
  }

  public synchronized boolean isEffectModeUserOverride() {
    return effectModeUserOverride;
  }

  public synchronized SignalValueType getInferredValueType() {
    return inferredValueType;
  }

  public synchronized String getScaleDetectSummary() {
    return scaleDetectSummary != null ? scaleDetectSummary : "";
  }

  public synchronized double getMinMeanPrefilter() {
    return minMeanPrefilter;
  }

  public synchronized void setMinMeanPrefilter(double minMeanPrefilter) {
    this.minMeanPrefilter = Math.max(0.0, minMeanPrefilter);
    notifyListeners();
  }

  /** Signal-mode pattern result (active dataset slice). */
  public synchronized SamplePatternEngine.Result getLastPatternResult() {
    return getLastPatternResult(AnalysisMode.SIGNAL);
  }

  public synchronized SamplePatternEngine.Result getLastPatternResult(AnalysisMode mode) {
    if (mode == null || mode == AnalysisMode.SIGNAL) {
      return lastPatternResult;
    }
    return mutationPatternResults.get(mode);
  }

  /** Store Signal-mode pattern result on the active dataset slice. */
  public synchronized void setLastPatternResult(SamplePatternEngine.Result result) {
    setLastPatternResult(AnalysisMode.SIGNAL, result);
  }

  public synchronized void setLastPatternResult(
      AnalysisMode mode, SamplePatternEngine.Result result) {
    if (mode == null || mode == AnalysisMode.SIGNAL) {
      this.lastPatternResult = result;
      stashActiveSlice();
    } else if (result == null) {
      mutationPatternResults.remove(mode);
    } else {
      mutationPatternResults.put(mode, result);
    }
    notifyListeners();
  }

  /** Primary channel type for effect Auto; falls back to inferred type. */
  public synchronized SignalValueType resolveValueTypeForEffect() {
    if (signalSpec != null && signalSpec.hasChannels()) {
      List<SignalChannel> channels = signalSpec.getChannels();
      if (channels != null && !channels.isEmpty() && channels.get(0) != null) {
        return channels.get(0).type();
      }
    }
    return inferredValueType != null ? inferredValueType : SignalValueType.RAW;
  }

  /**
   * Infer scale from the current signal grid when the user has not overridden effect mode.
   */
  public synchronized void maybeInferScaleFromGrid() {
    ValueGrid grid = getSignalGrid();
    if (grid == null || grid.isEmpty()) {
      return;
    }
    SignalScaleInfer.Suggestion suggestion = SignalScaleInfer.inferFromGrid(grid);
    inferredValueType = suggestion.type();
    scaleDetectSummary = suggestion.summary();
    if (!effectModeUserOverride) {
      effectMode = suggestion.effectMode();
    }
    notifyListeners();
  }

  /**
   * Recompute stats from the stored matrix for {@code mode} using the current test choice.
   * Returns null when no matrix is available.
   */
  public synchronized GroupStatResult recomputeFromMatrix(
      AnalysisMode mode,
      SampleRegistry registry,
      List<Integer> groupIds,
      Integer baselineGroupId,
      String scoreLabel) {
    FeatureValueMatrix matrix = matrices.get(mode);
    if (matrix == null || matrix.isEmpty() || registry == null || groupIds == null) {
      // Signal may still have a compact grid without a FeatureValueMatrix copy.
      if (mode != AnalysisMode.SIGNAL) {
        return null;
      }
    }
    ValueGrid grid = matrix;
    if (mode == AnalysisMode.SIGNAL) {
      grid = getSignalGridForGroupRun();
      if (grid == null || grid.isEmpty()) {
        return null;
      }
    } else if (grid == null || grid.isEmpty()) {
      return null;
    }
    GroupStatResult result = GroupStatEngine.compute(
        mode,
        grid,
        registry,
        groupIds,
        baselineGroupId,
        groupStatTest,
        scoreLabel,
        effectMode,
        resolveValueTypeForEffect(),
        minMeanPrefilter);
    FeatureValueMatrix store = grid instanceof FeatureValueMatrix fvm ? fvm : matrix;
    putResult(mode, result, store, thresholds);
    return getFilteredResult(mode);
  }

  public synchronized void putResult(
      AnalysisMode mode,
      GroupStatResult result,
      FeatureValueMatrix matrix,
      DifferenceThresholds appliedThresholds) {
    if (mode == null) {
      return;
    }
    if (appliedThresholds != null) {
      this.thresholds = appliedThresholds.copy();
    }
    if (result != null) {
      // Allele-CN event grids use gene::EVENT unitIds — expose geneName + Dir.
      GroupStatResult tagged = mode == AnalysisMode.SIGNAL
          ? AlleleCnEventMatrix.tagEventRows(result)
          : result;
      GroupStatResult afterThr = ThresholdFilter.apply(tagged, this.thresholds);
      // When filters are on (significant-only DE), keep a single slim copy —
      // do not retain the unfiltered row list in parallel. Gene-type visibility
      // is view-only (filteredResults) so legend toggles can restore rows.
      GroupStatResult view = applyGeneVisibility(mode, afterThr != null ? afterThr : tagged);
      if (this.thresholds != null && this.thresholds.isEnabled() && afterThr != null) {
        results.put(mode, afterThr);
        filteredResults.put(mode, view != null ? view : afterThr);
      } else {
        results.put(mode, tagged);
        filteredResults.put(mode, view != null ? view : tagged);
      }
    } else {
      results.remove(mode);
      filteredResults.remove(mode);
    }
    if (matrix != null) {
      matrices.put(mode, matrix);
    } else {
      matrices.remove(mode);
    }
    activeCanvasMode = mode;
    stashActiveSlice();
    generation.set(generation.get() + 1);
    notifyListeners();
  }

  /** Convenience when thresholds already stored on the session. */
  public synchronized void putResult(AnalysisMode mode, GroupStatResult result, FeatureValueMatrix matrix) {
    putResult(mode, result, matrix, thresholds);
  }

  public synchronized GroupStatResult getResult(AnalysisMode mode) {
    return results.get(mode);
  }

  /** Threshold-filtered view used by table (when filter on), canvas, and export. */
  public synchronized GroupStatResult getFilteredResult(AnalysisMode mode) {
    GroupStatResult filtered = filteredResults.get(mode);
    return filtered != null ? filtered : results.get(mode);
  }

  public synchronized FeatureValueMatrix getMatrix(AnalysisMode mode) {
    return matrices.get(mode);
  }

  /**
   * Store a groupless annotation listing. Keeps the matrix for later group comparison
   * without applying {@link DifferenceThresholds}.
   */
  public synchronized void putAnnotation(
      AnalysisMode mode,
      GroupStatResult annotation,
      FeatureValueMatrix matrix,
      SignalValueThresholds applied) {
    putAnnotation(mode, annotation, matrix, applied, null);
  }

  public synchronized void putAnnotation(
      AnalysisMode mode,
      GroupStatResult annotation,
      FeatureValueMatrix matrix,
      SignalValueThresholds applied,
      FeatureValueBundle bundle) {
    putAnnotation(mode, annotation, (ValueGrid) matrix, applied, bundle);
  }

  public synchronized void putAnnotation(
      AnalysisMode mode,
      GroupStatResult annotation,
      ValueGrid grid,
      SignalValueThresholds applied,
      FeatureValueBundle bundle) {
    if (mode == null) {
      return;
    }
    if (applied != null) {
      this.valueThresholds = applied.copy();
    }
    this.signalGrid = grid;
    if (grid instanceof FeatureValueMatrix fvm) {
      matrices.put(mode, fvm);
    } else if (mode != null) {
      // Compact SSOT grid — no boxed FeatureValueMatrix copy.
      matrices.remove(mode);
    }
    this.signalBundle = bundle;
    // Filter changes invalidate prior group-comparison rows; user can re-Run.
    results.remove(mode);
    filteredResults.remove(mode);
    annotationResult = annotation;
    filteredAnnotationResult = applyAnnotationViewFilters(annotation);
    rebuildAlleleCnPaintKeepSet();
    activeCanvasMode = mode;
    maybeInferScaleFromGrid();
    stashActiveSlice();
    generation.set(generation.get() + 1);
    notifyListeners();
  }

  public synchronized FeatureValueBundle getSignalBundle() {
    return signalBundle;
  }

  /** Signal value grid (compact gene matrix or sparse collect). */
  public synchronized ValueGrid getSignalGrid() {
    if (signalGrid != null) {
      return signalGrid;
    }
    return matrices.get(AnalysisMode.SIGNAL);
  }

  /** Update SSOT grid after masking without clearing annotation (refilter separately). */
  public synchronized void replaceSignalGrid(ValueGrid grid) {
    this.signalGrid = grid;
    if (grid instanceof FeatureValueMatrix fvm) {
      matrices.put(AnalysisMode.SIGNAL, fvm);
    } else {
      matrices.remove(AnalysisMode.SIGNAL);
    }
    stashActiveSlice();
  }

  public synchronized SignalComparisonSettings getSignalComparison() {
    return signalComparison.copy();
  }

  public synchronized void setSignalComparison(SignalComparisonSettings settings) {
    this.signalComparison = settings != null ? settings.copy() : new SignalComparisonSettings();
    filteredAnnotationResult = applyAnnotationViewFilters(annotationResult);
    rebuildAlleleCnPaintKeepSet();
    // Group results must be re-Run; clear stale comparison rows for Signal.
    results.remove(AnalysisMode.SIGNAL);
    filteredResults.remove(AnalysisMode.SIGNAL);
    stashActiveSlice();
    generation.set(generation.get() + 1);
    notifyListeners();
  }

  /** Matrix for group Run with Sample Comparison units removed. */
  public synchronized FeatureValueMatrix getSignalMatrixForGroupRun() {
    FeatureValueMatrix events = alleleCnEventMatrixOrNull();
    if (events != null) {
      return filterEventMatrixForComparison(events);
    }
    FeatureValueMatrix matrix = matrices.get(AnalysisMode.SIGNAL);
    if (matrix != null && !matrix.isEmpty()) {
      return filterSignalMatrixForComparison(matrix);
    }
    return null;
  }

  /** Grid for group Run (compact SSOT or sparse matrix) with Sample Comparison applied. */
  public synchronized ValueGrid getSignalGridForGroupRun() {
    FeatureValueMatrix events = alleleCnEventMatrixOrNull();
    if (events != null) {
      return filterEventMatrixForComparison(events);
    }
    ValueGrid grid = getSignalGrid();
    if (grid == null || grid.isEmpty()) {
      return grid;
    }
    if (grid instanceof FeatureValueMatrix matrix) {
      return filterSignalMatrixForComparison(matrix);
    }
    return SignalComparisonFilter.filterGridUnits(grid, signalComparison, signalRoster(grid));
  }

  /**
   * Allele-CN event presence grid for pattern discovery (no Sample Comparison filter).
   * Null when not allele-CN or bundle missing.
   */
  public synchronized FeatureValueMatrix getAlleleCnEventMatrixForDiscovery() {
    return alleleCnEventMatrixOrNull();
  }

  private FeatureValueMatrix alleleCnEventMatrixOrNull() {
    if (signalBundle == null || signalBundle.isEmpty() || signalSpec == null
        || !signalSpec.hasChannels()
        || !SignalChannels.isAlleleCnOnly(signalSpec.getChannels())) {
      return null;
    }
    List<SampleTrack> roster = signalRoster(getSignalGrid());
    return AlleleCnEventMatrix.build(
        signalBundle,
        signalSpec.getChannels(),
        roster,
        signalSpec.getAllowedEventDirections());
  }

  /**
   * Drop units that fail Sample Comparison. Presence = finite cell in the SSOT
   * (value thresholds already applied via compact mask when using gene matrices).
   */
  private FeatureValueMatrix filterSignalMatrixForComparison(FeatureValueMatrix matrix) {
    return SignalComparisonFilter.filterMatrixUnits(
        matrix, signalComparison, signalRoster(matrix));
  }

  /** Event matrix: present = hit (value &gt; 0); Sample Comparison on gene×event units. */
  private FeatureValueMatrix filterEventMatrixForComparison(FeatureValueMatrix events) {
    SignalValueThresholds hitOnly = new SignalValueThresholds();
    hitOnly.setPositiveOnly(true);
    return SignalComparisonFilter.filterMatrixUnits(
        events, signalComparison, signalRoster(events), null, null, hitOnly);
  }

  private List<SampleTrack> signalRoster(ValueGrid grid) {
    if (signalBundle != null && !signalBundle.tracks().isEmpty()) {
      return new ArrayList<>(signalBundle.tracks());
    }
    if (grid instanceof CompactTableGrid ctg) {
      return new ArrayList<>(ctg.trackOrder());
    }
    return grid != null ? new ArrayList<>(grid.tracks()) : List.of();
  }

  public synchronized GroupStatResult getAnnotationResult() {
    return filteredAnnotationResult != null ? filteredAnnotationResult : annotationResult;
  }

  public synchronized GroupStatResult getRawAnnotationResult() {
    return annotationResult;
  }

  /**
   * Signal annotation listing for the Signals results tab.
   * Group comparison stays in {@link #getFilteredResult(AnalysisMode)} / canvas path.
   */
  public synchronized GroupStatResult getSignalDisplayResult() {
    return getAnnotationResult();
  }

  public synchronized GroupStatResult getCanvasResult() {
    if (!showOnAggregate.get()) {
      return null;
    }
    return getFilteredResult(activeCanvasMode);
  }

  public void addListener(Consumer<AnalysisSession> listener) {
    if (listener != null) {
      listeners.add(listener);
    }
  }

  public void removeListener(Consumer<AnalysisSession> listener) {
    listeners.remove(listener);
  }

  public synchronized void clear() {
    results.clear();
    filteredResults.clear();
    matrices.clear();
    signalSlices.clear();
    activeSignalDatasetId = null;
    resetActiveSignalBuffer();
    lastPatternResult = null;
    mutationPatternResults.clear();
    hiddenAggregateGroupIds.clear();
    clearAlleleCnPaintKeepSet();
    generation.set(generation.get() + 1);
    notifyListeners();
  }

  /**
   * Allele-CN paint classifier for sample/master canvases: applies Sample Comparison
   * and event-type filters via the kept annotation loci for {@code track}.
   * <ul>
   *   <li>{@link AlleleCnEvent#NONE} — true diploid; always paints</li>
   *   <li>GAIN/LOSS/LOH — paint when kept for this sample</li>
   *   <li>{@code null} — gated out; do not paint (never recolor as diploid)</li>
   * </ul>
   */
  public AlleleCnEvent alleleCnEventForPaint(
      SampleTrack track,
      String chromosome,
      long start1Based,
      long end1Based,
      Double minorCn,
      Double majorCn) {
    AlleleCnEvent event = AlleleCnEvent.fromAlleleCn(minorCn, majorCn);
    if (event == AlleleCnEvent.NONE) {
      return AlleleCnEvent.NONE;
    }
    return alleleCnEventVisibleInView(track, chromosome, start1Based, end1Based, event)
        ? event
        : null;
  }

  /**
   * True when a Gain/Loss/LOH segment may paint on {@code track} (overlaps a kept
   * gene×event locus where this sample is present, or the paint gate is inactive).
   */
  public boolean alleleCnEventVisibleInView(
      SampleTrack track,
      String chromosome,
      long start1Based,
      long end1Based,
      AlleleCnEvent event) {
    if (event == null || event == AlleleCnEvent.NONE) {
      return true;
    }
    if (!alleleCnPaintGateActive) {
      return true;
    }
    List<AlleleCnPaintLocus> kept = alleleCnPaintKeepLoci;
    if (kept == null || kept.isEmpty()) {
      return false;
    }
    String chromKey = ChromosomeNames.key(chromosome);
    if (chromKey == null || chromKey.isBlank()) {
      return false;
    }
    long start = Math.min(start1Based, end1Based);
    long end = Math.max(start1Based, end1Based);
    for (AlleleCnPaintLocus loc : kept) {
      if (loc == null || loc.event() != event) {
        continue;
      }
      if (loc.chromKey() == null || !loc.chromKey().equals(chromKey)) {
        continue;
      }
      if (loc.end1Based() < start || loc.start1Based() > end) {
        continue;
      }
      Set<SampleTrack> present = loc.presentTracks();
      if (present == null || present.isEmpty()) {
        continue;
      }
      if (track != null && present.contains(track)) {
        return true;
      }
    }
    return false;
  }

  /** Package-visible for tests. */
  List<AlleleCnPaintLocus> alleleCnPaintKeepLociSnapshot() {
    return alleleCnPaintKeepLoci;
  }

  boolean isAlleleCnPaintGateActive() {
    return alleleCnPaintGateActive;
  }

  private void clearAlleleCnPaintKeepSet() {
    alleleCnPaintGateActive = false;
    alleleCnPaintKeepLoci = List.of();
  }

  /**
   * Rebuild canvas keep-set from the filtered allele-CN annotation.
   * Inactive when not allele-CN or no raw annotation. Empty filtered rows keep the
   * gate active with an empty keep-set (hide all Gain/Loss/LOH).
   */
  private void rebuildAlleleCnPaintKeepSet() {
    boolean alleleCn = signalSpec != null
        && signalSpec.hasChannels()
        && SignalChannels.isAlleleCnOnly(signalSpec.getChannels());
    if (!alleleCn || annotationResult == null || annotationResult.rows() == null) {
      clearAlleleCnPaintKeepSet();
      return;
    }
    GroupStatResult ann =
        filteredAnnotationResult != null ? filteredAnnotationResult : annotationResult;
    if (ann.rows() == null || ann.rows().isEmpty()) {
      alleleCnPaintGateActive = true;
      alleleCnPaintKeepLoci = List.of();
      return;
    }
    List<AlleleCnPaintLocus> kept = new ArrayList<>();
    for (GroupStatResult.Row row : ann.rows()) {
      if (row == null) {
        continue;
      }
      AlleleCnEvent event = alleleCnEventFromDirection(row.direction());
      if (event == AlleleCnEvent.NONE) {
        continue;
      }
      String chromKey = ChromosomeNames.key(row.chromosome());
      if (chromKey == null || chromKey.isBlank()) {
        continue;
      }
      long start = row.start1Based();
      long end = row.end1Based();
      if (end < start) {
        long tmp = start;
        start = end;
        end = tmp;
      }
      Set<SampleTrack> present = presentTracksForPaintRow(row, event);
      if (present.isEmpty()) {
        continue;
      }
      kept.add(new AlleleCnPaintLocus(chromKey, start, end, event, present));
    }
    alleleCnPaintGateActive = true;
    alleleCnPaintKeepLoci = List.copyOf(kept);
  }

  /** Samples with this gene×event in the Signal bundle (same presence as comparison). */
  private Set<SampleTrack> presentTracksForPaintRow(
      GroupStatResult.Row row, AlleleCnEvent event) {
    if (signalBundle == null || signalSpec == null || !signalSpec.hasChannels()) {
      return Set.of();
    }
    SignalEventDirection dir = switch (event) {
      case GAIN -> SignalEventDirection.GAIN;
      case LOSS -> SignalEventDirection.LOSS;
      case LOH -> SignalEventDirection.LOH;
      case NONE -> SignalEventDirection.NONE;
    };
    if (dir == SignalEventDirection.NONE) {
      return Set.of();
    }
    String locusId = SignalEventDirection.locusUnitId(
        row.unitId() != null && !row.unitId().isBlank() ? row.unitId() : row.geneName());
    if (locusId == null || locusId.isBlank()) {
      return Set.of();
    }
    List<SignalChannel> channels = signalSpec.getChannels();
    List<SampleTrack> roster = signalRoster(getSignalGrid());
    if (roster.isEmpty()) {
      roster = new ArrayList<>(signalBundle.tracks());
    }
    Set<SampleTrack> out = new HashSet<>();
    for (SampleTrack track : roster) {
      if (track == null) {
        continue;
      }
      if (SignalEventDirection.fromBundleSample(signalBundle, channels, locusId, track) == dir) {
        out.add(track);
      }
    }
    return out.isEmpty() ? Set.of() : Set.copyOf(out);
  }

  private static AlleleCnEvent alleleCnEventFromDirection(String direction) {
    SignalEventDirection dir = SignalEventDirection.parseRowDirection(direction);
    return switch (dir) {
      case GAIN -> AlleleCnEvent.GAIN;
      case LOSS -> AlleleCnEvent.LOSS;
      case LOH -> AlleleCnEvent.LOH;
      case NONE -> AlleleCnEvent.NONE;
    };
  }

  private void refilterAll() {
    for (AnalysisMode mode : AnalysisMode.values()) {
      GroupStatResult raw = results.get(mode);
      if (raw != null) {
        GroupStatResult afterThr = ThresholdFilter.apply(raw, thresholds);
        filteredResults.put(mode, applyGeneVisibility(mode, afterThr != null ? afterThr : raw));
      }
    }
  }

  /**
   * Gene-biotype / COSMIC legend filter for table/export views.
   * Skipped for Signal window/feature units (not gene-typed).
   */
  private GroupStatResult applyGeneVisibility(AnalysisMode mode, GroupStatResult result) {
    if (result == null) {
      return null;
    }
    if (mode == AnalysisMode.SIGNAL) {
      ComparisonUnit unit = signalSpec != null ? signalSpec.getUnit() : ComparisonUnit.GENE;
      if (unit != null && unit != ComparisonUnit.GENE) {
        return result;
      }
    }
    return GeneVisibilityFilter.apply(result);
  }

  /**
   * Re-apply value thresholds and gene-biotype visibility without recollecting.
   * Called when Genome sidebar gene types change.
   */
  public synchronized void refilterAnnotationForVisibility() {
    refilterAnnotation();
    rebuildAlleleCnPaintKeepSet();
    refilterAll();
    stashActiveSlice();
    generation.set(generation.get() + 1);
    notifyListeners();
  }

  /**
   * Re-apply absolute value thresholds without recollecting.
   * Multi-channel: refilter {@link #signalBundle} with channel thresholds from spec.
   */
  private void refilterAnnotation() {
    String scoreLabel = signalSpec.getValueKind() != null
        ? "Signal " + signalSpec.getValueKind().name()
            + " / " + signalSpec.getAggregation().name()
        : "Signal";
    if (signalBundle != null && !signalBundle.isEmpty() && signalSpec.hasChannels()) {
      List<SampleTrack> tracks = new ArrayList<>(signalBundle.tracks());
      annotationResult = SignalAnnotator.annotateBundle(
          AnalysisMode.SIGNAL, signalBundle, signalSpec.getChannels(), tracks, scoreLabel);
      filteredAnnotationResult = applyAnnotationViewFilters(annotationResult);
      return;
    }
    ValueGrid grid = getSignalGrid();
    if (grid == null || grid.isEmpty()) {
      return;
    }
    List<SampleTrack> tracks = signalRoster(grid);
    // Compact SSOT: values already NaN-masked — annotate finite cells only.
    SignalValueThresholds thr = grid instanceof CompactTableGrid
        ? topNOnly(valueThresholds)
        : valueThresholds;
    annotationResult = SignalAnnotator.annotate(
        AnalysisMode.SIGNAL, grid, tracks, thr, scoreLabel);
    filteredAnnotationResult = applyAnnotationViewFilters(annotationResult);
  }

  /** Allele-CN type filter then Sample Comparison. */
  private GroupStatResult applyAnnotationViewFilters(GroupStatResult raw) {
    GroupStatResult directed = SignalEventDirection.filterResult(
        raw,
        signalSpec != null
            ? signalSpec.getAllowedEventDirections()
            : SignalEventDirection.defaultAllowed());
    return applySignalSampleComparison(directed);
  }

  private static SignalValueThresholds topNOnly(SignalValueThresholds src) {
    SignalValueThresholds t = new SignalValueThresholds();
    if (src != null) {
      t.setMaxRows(src.getMaxRows());
    }
    return t;
  }

  private GroupStatResult applySignalSampleComparison(GroupStatResult raw) {
    if (raw == null) {
      return null;
    }
    ValueGrid grid = getSignalGrid();
    List<SampleTrack> tracks = signalRoster(grid);
    FeatureValueMatrix matrix = grid instanceof FeatureValueMatrix fvm ? fvm : null;
    return SignalComparisonFilter.apply(
        raw,
        signalComparison,
        tracks,
        matrix,
        signalBundle,
        signalSpec != null && signalSpec.hasChannels() ? signalSpec.getChannels() : List.of(),
        valueThresholds,
        grid,
        signalSpec != null ? signalSpec.getAllowedEventDirections() : null);
  }

  private void notifyListeners() {
    for (Consumer<AnalysisSession> listener : listeners) {
      try {
        listener.accept(this);
      } catch (RuntimeException ignored) {
        // ignore
      }
    }
  }

  /** Persisted / stashed Signal state for one dataset. */
  static final class SignalSlice {
    DifferenceThresholds thresholds = new DifferenceThresholds();
    SignalValueThresholds valueThresholds = new SignalValueThresholds();
    GroupStatResult annotationResult;
    GroupStatResult filteredAnnotationResult;
    FeatureValueBundle signalBundle;
    ValueGrid signalGrid;
    SignalComparisonSettings signalComparison = new SignalComparisonSettings();
    GroupStatTest groupStatTest = GroupStatTest.AUTO;
    EffectMode effectMode = EffectMode.AUTO;
    boolean effectModeUserOverride;
    SignalValueType inferredValueType = SignalValueType.RAW;
    String scaleDetectSummary = "";
    double minMeanPrefilter;
    SamplePatternEngine.Result lastPatternResult;
    SignalSourceSpec signalSpec = new SignalSourceSpec();
    GroupStatResult groupResult;
    GroupStatResult filteredGroupResult;
    FeatureValueMatrix matrix;
  }
}
