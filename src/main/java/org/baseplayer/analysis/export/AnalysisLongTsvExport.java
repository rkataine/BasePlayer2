package org.baseplayer.analysis.export;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.baseplayer.analysis.AnalysisMode;
import org.baseplayer.analysis.AnalysisSession;
import org.baseplayer.analysis.grid.FeatureValueBundle;
import org.baseplayer.analysis.grid.FeatureValueMatrix;
import org.baseplayer.analysis.grid.ValueGrid;
import org.baseplayer.analysis.groupstat.GroupStatResult;
import org.baseplayer.analysis.signal.SignalAnnotator;
import org.baseplayer.analysis.signal.SignalChannel;
import org.baseplayer.analysis.signal.SignalEventDirection;
import org.baseplayer.analysis.signal.SignalValueThresholds;
import org.baseplayer.analysis.signal.SignalValueType;
import org.baseplayer.samples.SampleTrack;

/**
 * Streaming TSV writers for MOFA-style signal long tables and comparison effect tables.
 */
public final class AnalysisLongTsvExport {

  private AnalysisLongTsvExport() {}

  /** Headers for {@link #writeSignalMofaLong}. */
  public static final List<String> SIGNAL_HEADERS = List.of(
      "sample", "feature", "gene_name", "view", "value", "chrom", "start", "end");

  /**
   * Default annotation headers (single known value, e.g. BigWig / single-matrix).
   * Prefer {@link #annotationHeaders(boolean, List)} when channels are known.
   */
  public static final List<String> ANNOTATION_HEADERS = List.of(
      "gene_name",
      "chrom",
      "start",
      "end",
      "value",
      "n_signal",
      "samples",
      "direction");

  /** Annotation headers with a single {@code value} column. */
  public static List<String> annotationHeaders(boolean includeGenotype) {
    return annotationHeaders(includeGenotype, List.of());
  }

  /**
   * Annotation headers: {@code gene_name}…locus, then one column per selected channel
   * (e.g. Minor / Major), or a single {@code value} when channels are empty
   * (BigWig / single-matrix annotate).
   */
  public static List<String> annotationHeaders(
      boolean includeGenotype, List<SignalChannel> channels) {
    List<String> headers = new ArrayList<>();
    headers.add("gene_name");
    headers.add("chrom");
    headers.add("start");
    headers.add("end");
    headers.addAll(valueColumnHeaders(channels));
    headers.add("n_signal");
    headers.add("samples");
    headers.add("direction");
    if (includeGenotype) {
      headers.add("genotype");
    }
    return headers;
  }

  /**
   * Value column names for annotation export: channel labels when present,
   * otherwise the known single {@code value} field.
   */
  public static List<String> valueColumnHeaders(List<SignalChannel> channels) {
    if (channels == null || channels.isEmpty()) {
      return List.of("value");
    }
    Set<String> used = new LinkedHashSet<>();
    List<String> out = new ArrayList<>(channels.size());
    for (SignalChannel ch : channels) {
      if (ch == null) {
        continue;
      }
      String base = ch.label() != null && !ch.label().isBlank() ? ch.label().trim() : ch.id();
      if (base == null || base.isBlank()) {
        base = "value";
      }
      String name = base;
      int n = 2;
      while (!used.add(name.toLowerCase(Locale.ROOT))) {
        name = base + "_" + n++;
      }
      out.add(name);
    }
    return out.isEmpty() ? List.of("value") : out;
  }

  /**
   * Formatted value cells for one annotation row.
   * When {@code track} is non-null, uses that sample's channel values from {@code bundle};
   * otherwise uses cohort channel means on the result (or the legacy single value).
   */
  public static List<String> annotationValueCells(
      GroupStatResult annotation,
      GroupStatResult.Row row,
      FeatureValueBundle bundle,
      SampleTrack track) {
    List<SignalChannel> channels =
        annotation != null ? annotation.signalChannels() : List.of();
    if (channels != null && !channels.isEmpty()) {
      String locusId = annotationLocusId(row);
      List<String> cells = new ArrayList<>(channels.size());
      for (SignalChannel ch : channels) {
        Double v = null;
        if (track != null && bundle != null && locusId != null) {
          FeatureValueMatrix matrix = bundle.matrix(ch.id());
          if (matrix != null) {
            v = matrix.get(locusId, track);
          }
        } else if (annotation != null && row != null) {
          v = annotation.channelValue(row.unitId(), ch.id());
        }
        cells.add(SignalValueType.format(ch.type(), v));
      }
      return cells;
    }
    if (track != null) {
      double sampleMean = trackMeanFallback(row, track);
      if (Double.isFinite(sampleMean)) {
        return List.of(SignalValueType.RAW.format(sampleMean));
      }
    }
    return List.of(SignalAnnotator.formatAnnotationValue(row));
  }

  private static String annotationLocusId(GroupStatResult.Row row) {
    if (row == null) {
      return null;
    }
    if (row.geneName() != null && !row.geneName().isBlank()) {
      return row.geneName();
    }
    return SignalEventDirection.locusUnitId(row.unitId());
  }

  private static double trackMeanFallback(GroupStatResult.Row row, SampleTrack track) {
    if (row == null || track == null || row.groups() == null) {
      return Double.NaN;
    }
    String name = track.getDisplayName();
    for (GroupStatResult.GroupSummary g : row.groups()) {
      if (g != null && name != null && name.equals(g.groupName()) && Double.isFinite(g.mean())) {
        return g.mean();
      }
    }
    return Double.NaN;
  }

  /** Headers for {@link #writeComparisonEffects}. */
  public static final List<String> COMPARISON_HEADERS = List.of(
      "feature",
      "gene_name",
      "chrom",
      "start",
      "end",
      "effect",
      "p",
      "q",
      "direction",
      "test",
      "mode");

  public static void writeSignalMofaLong(Path path) throws IOException {
    writeSignalMofaLong(path, AnalysisSession.get());
  }

  public static void writeSignalMofaLong(Path path, AnalysisSession session) throws IOException {
    if (path == null || session == null) {
      throw new IllegalArgumentException("path/session required");
    }
    try (BufferedWriter w = Files.newBufferedWriter(path, StandardCharsets.UTF_8)) {
      writeSignalMofaLong(w, session);
    }
  }

  /** Package-visible for tests. */
  static void writeSignalMofaLong(Writer w, AnalysisSession session) throws IOException {
    writeHeader(w, SIGNAL_HEADERS);
    Map<String, ValueGrid> views = signalViews(session);
    if (views.isEmpty()) {
      return;
    }
    for (Map.Entry<String, ValueGrid> entry : views.entrySet()) {
      String view = entry.getKey();
      ValueGrid grid = entry.getValue();
      if (grid == null || grid.isEmpty()) {
        continue;
      }
      List<SampleTrack> tracks = orderedTracks(grid);
      for (String unitId : grid.unitIds()) {
        if (unitId == null || unitId.isBlank()) {
          continue;
        }
        FeatureValueMatrix.Locus locus = grid.locusOf(unitId);
        String chrom = locus != null && locus.chromosome() != null ? locus.chromosome() : "";
        String start = locus != null ? Long.toString(locus.start1Based()) : "";
        String end = locus != null ? Long.toString(locus.end1Based()) : "";
        for (SampleTrack track : tracks) {
          if (track == null || !grid.hasValue(unitId, track)) {
            continue;
          }
          Double v = grid.get(unitId, track);
          if (v == null || !Double.isFinite(v)) {
            continue;
          }
          writeRow(
              w,
              List.of(
                  tsv(track.getDisplayName()),
                  tsv(unitId),
                  tsv(unitId),
                  tsv(view),
                  fmt(v),
                  tsv(chrom),
                  start,
                  end));
        }
      }
    }
  }

  public static void writeSignalAnnotation(Path path) throws IOException {
    writeSignalAnnotation(path, AnalysisSession.get());
  }

  public static void writeSignalAnnotation(Path path, AnalysisSession session) throws IOException {
    if (path == null || session == null) {
      throw new IllegalArgumentException("path/session required");
    }
    try (BufferedWriter w = Files.newBufferedWriter(path, StandardCharsets.UTF_8)) {
      writeSignalAnnotation(w, session);
    }
  }

  static void writeSignalAnnotation(Writer w, AnalysisSession session) throws IOException {
    GroupStatResult result = session.getAnnotationResult();
    FeatureValueBundle bundle = session.getSignalBundle();
    ValueGrid grid = session.getSignalGrid();
    boolean sampleGt = session.isShowAlleleCnGenotype();
    List<SignalChannel> channels =
        result != null ? result.signalChannels() : List.of();
    writeHeader(w, annotationHeaders(sampleGt, channels));
    if (result == null || result.rows() == null || result.rows().isEmpty()) {
      return;
    }
    for (GroupStatResult.Row row : result.rows()) {
      if (row == null) {
        continue;
      }
      String gene = row.geneName() != null && !row.geneName().isBlank()
          ? row.geneName()
          : (row.unitId() != null ? row.unitId() : "");
      String locusId = annotationLocusId(row);
      // Full deviant list from live store — not slim expand groups (Cohort + top K).
      List<SampleTrack> samples = annotationSamplesForExport(result, row, bundle, grid, locusId);
      if (samples.isEmpty()) {
        continue;
      }
      // One export row per sample when showing genotype; otherwise one gene row.
      if (sampleGt) {
        for (SampleTrack track : samples) {
          if (track == null || track.getDisplayName() == null) {
            continue;
          }
          String gt = genotypeForSample(bundle, locusId, track.getDisplayName());
          List<String> cells = new ArrayList<>();
          cells.add(tsv(gene));
          cells.add(tsv(row.chromosome()));
          cells.add(Long.toString(row.start1Based()));
          cells.add(Long.toString(row.end1Based()));
          for (String v : annotationValueCells(result, row, bundle, track)) {
            cells.add(tsv(v));
          }
          cells.add("1");
          cells.add(tsv(track.getDisplayName()));
          cells.add(tsv(row.direction()));
          cells.add(tsv(gt));
          writeRow(w, cells);
        }
      } else {
        StringBuilder joined = new StringBuilder();
        int named = 0;
        for (SampleTrack track : samples) {
          String name = track != null ? track.getDisplayName() : null;
          if (name == null || name.isBlank()) {
            continue;
          }
          if (joined.length() > 0) {
            joined.append(';');
          }
          joined.append(name);
          named++;
        }
        // Prefer Cohort.nTotal / full resolve count — never slim groups().size().
        int nSignal = SignalAnnotator.annotationEventCount(row);
        if (nSignal <= 0) {
          nSignal = named;
        } else if (named > nSignal) {
          nSignal = named;
        }
        List<String> cells = new ArrayList<>();
        cells.add(tsv(gene));
        cells.add(tsv(row.chromosome()));
        cells.add(Long.toString(row.start1Based()));
        cells.add(Long.toString(row.end1Based()));
        for (String v : annotationValueCells(result, row, bundle, null)) {
          cells.add(tsv(v));
        }
        cells.add(Integer.toString(nSignal));
        cells.add(tsv(joined.toString()));
        cells.add(tsv(row.direction()));
        writeRow(w, cells);
      }
    }
  }

  /**
   * Full event-sample list for annotation export. Prefer live bundle/grid
   * (same as Excel); fall back to non-Cohort expand names when the store is gone.
   */
  static List<SampleTrack> annotationSamplesForExport(
      GroupStatResult annotation,
      GroupStatResult.Row row,
      FeatureValueBundle bundle,
      ValueGrid grid,
      String locusId) {
    List<SignalChannel> channels =
        annotation != null ? annotation.signalChannels() : List.of();
    SignalEventDirection wantDir = SignalEventDirection.parseRowDirection(
        row != null ? row.direction() : null);
    if (bundle != null && !bundle.isEmpty() && locusId != null && !locusId.isBlank()) {
      List<SampleTrack> deviant =
          SignalAnnotator.deviantTracksForUnit(bundle, channels, null, locusId);
      List<SampleTrack> out = new ArrayList<>();
      for (SampleTrack track : deviant) {
        if (track == null || track.getDisplayName() == null) {
          continue;
        }
        if (wantDir != null && wantDir != SignalEventDirection.NONE) {
          SignalEventDirection got =
              SignalEventDirection.fromBundleSample(bundle, channels, locusId, track);
          if (got != wantDir) {
            continue;
          }
        }
        out.add(track);
      }
      if (!out.isEmpty()) {
        return out;
      }
    }
    if (grid != null && !grid.isEmpty() && locusId != null && !locusId.isBlank()) {
      List<SampleTrack> roster = new ArrayList<>(grid.tracks());
      List<SampleTrack> deviant = SignalAnnotator.deviantTracksForUnit(
          grid, roster, new SignalValueThresholds(), locusId);
      if (!deviant.isEmpty()) {
        return deviant;
      }
    }
    List<SampleTrack> fromExpand = new ArrayList<>();
    for (String name : SignalAnnotator.annotationExpandSampleNames(row)) {
      SampleTrack track = trackByName(bundle, name);
      fromExpand.add(track != null ? track : new SampleTrack(name));
    }
    return fromExpand;
  }

  private static SampleTrack trackByName(FeatureValueBundle bundle, String sampleName) {
    if (bundle == null || sampleName == null) {
      return null;
    }
    for (SampleTrack track : bundle.tracks()) {
      if (track != null && sampleName.equals(track.getDisplayName())) {
        return track;
      }
    }
    return null;
  }

  private static String genotypeForSample(
      FeatureValueBundle bundle, String unitId, String sampleName) {
    if (bundle == null || unitId == null || sampleName == null) {
      return "";
    }
    for (SampleTrack track : bundle.tracks()) {
      if (track != null && sampleName.equals(track.getDisplayName())) {
        String gt = bundle.genotype(unitId, track);
        return gt != null ? gt : "";
      }
    }
    return "";
  }

  public static void writeComparisonEffects(Path path) throws IOException {
    writeComparisonEffects(path, AnalysisSession.get());
  }

  public static void writeComparisonEffects(Path path, AnalysisSession session) throws IOException {
    if (path == null || session == null) {
      throw new IllegalArgumentException("path/session required");
    }
    try (BufferedWriter w = Files.newBufferedWriter(path, StandardCharsets.UTF_8)) {
      writeComparisonEffects(w, session);
    }
  }

  static void writeComparisonEffects(Writer w, AnalysisSession session) throws IOException {
    writeHeader(w, COMPARISON_HEADERS);
    for (GroupStatResult result : comparisonResults(session)) {
      if (result.rows() == null) {
        continue;
      }
      String mode = result.mode() != null ? result.mode().name() : "";
      for (GroupStatResult.Row row : result.rows()) {
        if (row == null) {
          continue;
        }
        String feature = row.unitId() != null ? row.unitId() : "";
        String gene = row.geneName() != null ? row.geneName() : feature;
        writeRow(
            w,
            List.of(
                tsv(feature),
                tsv(gene),
                tsv(row.chromosome()),
                Long.toString(row.start1Based()),
                Long.toString(row.end1Based()),
                fmt(row.effectVsBaseline()),
                fmt(row.pValue()),
                fmt(row.qValue()),
                tsv(row.direction()),
                tsv(row.testName()),
                tsv(mode)));
      }
    }
  }

  /** Non-annotation group comparison results currently in the session (filtered preferred). */
  public static List<GroupStatResult> comparisonResults(AnalysisSession session) {
    List<GroupStatResult> out = new ArrayList<>();
    if (session == null) {
      return out;
    }
    for (AnalysisMode mode : AnalysisMode.values()) {
      GroupStatResult result = session.getFilteredResult(mode);
      if (result == null || result.rows() == null || result.rows().isEmpty()) {
        result = session.getResult(mode);
      }
      if (result == null || result.rows() == null || result.rows().isEmpty()) {
        continue;
      }
      if (SignalAnnotator.isAnnotationResult(result)) {
        continue;
      }
      out.add(result);
    }
    return out;
  }

  public static boolean hasSignalValues(AnalysisSession session) {
    if (session == null) {
      return false;
    }
    FeatureValueBundle bundle = session.getSignalBundle();
    if (bundle != null && !bundle.isEmpty()) {
      return true;
    }
    ValueGrid grid = session.getSignalGrid();
    return grid != null && !grid.isEmpty();
  }

  public static boolean hasComparisonEffects(AnalysisSession session) {
    return !comparisonResults(session).isEmpty();
  }

  public static boolean hasAnnotation(AnalysisSession session) {
    if (session == null) {
      return false;
    }
    GroupStatResult result = session.getAnnotationResult();
    return result != null && result.rows() != null && !result.rows().isEmpty();
  }

  private static Map<String, ValueGrid> signalViews(AnalysisSession session) {
    Map<String, ValueGrid> views = new LinkedHashMap<>();
    FeatureValueBundle bundle = session.getSignalBundle();
    if (bundle != null && !bundle.isEmpty()) {
      List<SignalChannel> channels = bundle.channels();
      if (!channels.isEmpty()) {
        for (SignalChannel ch : channels) {
          FeatureValueMatrix m = bundle.matrix(ch.id());
          if (m != null && !m.isEmpty()) {
            views.put(viewName(ch), m);
          }
        }
        return views;
      }
    }
    ValueGrid grid = session.getSignalGrid();
    if (grid != null && !grid.isEmpty()) {
      views.put("signal", grid);
    }
    return views;
  }

  private static String viewName(SignalChannel ch) {
    if (ch == null) {
      return "signal";
    }
    String label = ch.label();
    if (label != null && !label.isBlank()) {
      return label;
    }
    return ch.id() != null ? ch.id() : "signal";
  }

  private static List<SampleTrack> orderedTracks(ValueGrid grid) {
    if (grid == null) {
      return List.of();
    }
    return new ArrayList<>(grid.tracks());
  }

  private static void writeHeader(Writer w, List<String> headers) throws IOException {
    writeRow(w, headers);
  }

  private static void writeRow(Writer w, List<String> cells) throws IOException {
    for (int i = 0; i < cells.size(); i++) {
      if (i > 0) {
        w.write('\t');
      }
      w.write(cells.get(i) != null ? cells.get(i) : "");
    }
    w.write('\n');
  }

  private static String tsv(String s) {
    if (s == null) {
      return "";
    }
    if (s.indexOf('\t') >= 0 || s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0) {
      return s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
    }
    return s;
  }

  private static String fmt(Double v) {
    if (v == null || Double.isNaN(v)) {
      return "";
    }
    return Double.toString(v);
  }
}
