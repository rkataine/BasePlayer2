package org.baseplayer.analysis.groupstat;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import org.baseplayer.analysis.export.AnalysisLongTsvExport;
import org.baseplayer.analysis.export.GroupExcelSheets;
import org.baseplayer.analysis.grid.FeatureValueBundle;
import org.baseplayer.analysis.grid.FeatureValueMatrix;
import org.baseplayer.io.VariantTableExcelWriter;
import org.baseplayer.io.VariantTableExcelWriter.SheetSource;
import org.baseplayer.analysis.AnalysisMode;
import org.baseplayer.analysis.AnalysisSession;
import org.baseplayer.analysis.ThresholdFilter;
import org.baseplayer.analysis.signal.SignalAnnotator;
import org.baseplayer.analysis.signal.SignalChannel;
import org.baseplayer.analysis.signal.SignalEventDirection;
import org.baseplayer.analysis.signal.SignalValueType;
import org.baseplayer.samples.SampleTrack;

/** Wide Excel export for {@link GroupStatResult} (all multiomics modes). */
public final class GroupStatExcelExport {

  private GroupStatExcelExport() {}

  /** Standalone workbook write (legacy callers). */
  public static void write(GroupStatResult result, File file) throws IOException {
    if (result == null || file == null) {
      throw new IllegalArgumentException("result/file required");
    }
    List<SheetSource> sheets = sheetSources(result);
    if (sheets.isEmpty()) {
      throw new IOException("No group comparison rows to export.");
    }
    VariantTableExcelWriter.write(file.toPath(), sheets, null);
  }

  /**
   * Sheets for the shared variant-table Excel button: one results tab per mode
   * plus a short Method tab.
   */
  public static List<SheetSource> sheetSources(GroupStatResult result) {
    if (result == null || result.rows() == null || result.rows().isEmpty()) {
      return List.of();
    }
    List<String> groupNames = orderedGroupNames(result);
    List<String> headers = buildHeaders(groupNames);
    String modeName = result.mode() != null ? result.mode().name() : "GROUP";
    String resultsName = safeSheetName("Group - " + modeName);
    List<GroupStatResult.Row> rows = List.copyOf(result.rows());

    SheetSource results = new SheetSource() {
      @Override
      public String name() {
        return resultsName;
      }

      @Override
      public List<String> headers() {
        return headers;
      }

      @Override
      public int estimatedRows() {
        return rows.size();
      }

      @Override
      public void writeRows(Consumer<List<String>> rowConsumer) {
        for (GroupStatResult.Row row : rows) {
          rowConsumer.accept(toCells(row, result, groupNames));
        }
      }
    };

    String methodText = buildMethodText(result);
    SheetSource method = new SheetSource() {
      @Override
      public String name() {
        return safeSheetName("Group method - " + modeName);
      }

      @Override
      public List<String> headers() {
        return List.of("Method");
      }

      @Override
      public int estimatedRows() {
        return 1;
      }

      @Override
      public void writeRows(Consumer<List<String>> rowConsumer) {
        rowConsumer.accept(List.of(methodText));
      }
    };

    return List.of(results, method);
  }

  /** All non-empty analysis modes currently in the session (legacy multi-mode dump). */
  public static List<SheetSource> sheetSourcesFromSession() {
    return sheetSourcesFromSession(AnalysisSession.get());
  }

  /**
   * Sheets for every non-empty mode result plus the Signal annotation listing when present.
   * Prefer {@link #activeAnalysisSheets(AnalysisSession)} for the Signal Excel button.
   */
  public static List<SheetSource> sheetSourcesFromSession(AnalysisSession session) {
    List<SheetSource> out = new ArrayList<>();
    Set<String> used = new LinkedHashSet<>();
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
      appendSheets(out, used, result);
    }
    GroupStatResult annotation = session.getAnnotationResult();
    if (annotation != null
        && annotation.rows() != null
        && !annotation.rows().isEmpty()) {
      out.addAll(annotationListingSheets(annotation, used));
    }
    return out;
  }

  /**
   * One workbook for the current Signal analysis: annotation listing when present (group → sheet),
   * otherwise the active SIGNAL comparison result.
   */
  public static List<SheetSource> activeAnalysisSheets(AnalysisSession session) {
    if (session == null) {
      return List.of();
    }
    Set<String> used = new LinkedHashSet<>();
    GroupStatResult annotation = session.getAnnotationResult();
    if (annotation != null && annotation.rows() != null && !annotation.rows().isEmpty()) {
      return annotationListingSheets(annotation, used);
    }
    GroupStatResult comparison = session.getFilteredResult(AnalysisMode.SIGNAL);
    if (comparison == null || comparison.rows() == null || comparison.rows().isEmpty()) {
      comparison = session.getResult(AnalysisMode.SIGNAL);
    }
    if (comparison == null || comparison.rows() == null || comparison.rows().isEmpty()) {
      return List.of();
    }
    return sheetSources(comparison);
  }

  /**
   * Cheap emptiness check for UI enablement — does <strong>not</strong> build sheet cells.
   * Prefer this over {@link #activeAnalysisSheets} on the FX thread.
   */
  public static boolean hasActiveAnalysisSheets(AnalysisSession session) {
    if (session == null) {
      return false;
    }
    GroupStatResult annotation = session.getAnnotationResult();
    if (annotation != null && annotation.rows() != null && !annotation.rows().isEmpty()) {
      return true;
    }
    GroupStatResult comparison = session.getFilteredResult(AnalysisMode.SIGNAL);
    if (comparison == null || comparison.rows() == null || comparison.rows().isEmpty()) {
      comparison = session.getResult(AnalysisMode.SIGNAL);
    }
    return comparison != null && comparison.rows() != null && !comparison.rows().isEmpty();
  }

  /** Annotation rows: one sheet per included SampleGroup, or a single Results sheet. */
  public static List<SheetSource> annotationListingSheets(
      GroupStatResult annotation, Set<String> usedNamesLower) {
    if (annotation == null || annotation.rows() == null || annotation.rows().isEmpty()) {
      return List.of();
    }
    Set<String> used = usedNamesLower != null ? usedNamesLower : new LinkedHashSet<>();
    List<SheetSource> perGroup = annotationSheetsBySampleGroup(annotation, used);
    if (!perGroup.isEmpty()) {
      return perGroup;
    }
    // No included groups — one Results sheet; rows materialize in writeRows.
    boolean sampleGt = AnalysisSession.get().isShowAlleleCnGenotype();
    List<String> headers =
        AnalysisLongTsvExport.annotationHeaders(sampleGt, annotation.signalChannels());
    List<GroupStatResult.Row> allRows = List.copyOf(annotation.rows());
    FeatureValueBundle bundle = AnalysisSession.get().getSignalBundle();
    String name = uniqueName("Results", used);
    used.add(name.toLowerCase(Locale.ROOT));
    return List.of(new SheetSource() {
      @Override public String name() { return name; }
      @Override public List<String> headers() { return headers; }
      @Override public int estimatedRows() { return allRows.size(); }
      @Override public void writeRows(Consumer<List<String>> rowConsumer) {
        for (GroupStatResult.Row row : allRows) {
          for (List<String> cells : annotationRows(annotation, row, null, sampleGt, bundle)) {
            rowConsumer.accept(cells);
          }
        }
      }
    });
  }

  /**
   * Merged gene×event rows: {@code Sample count} = sample count, {@code Samples} = semicolon list.
   * When genotype export is on, AA / BB / other labels become separate merged rows
   * (not one row per sample). Event types (Gain / Loss / LOH) are already separate
   * annotation rows from annotate.
   */
  private static List<List<String>> annotationRows(
      GroupStatResult annotation,
      GroupStatResult.Row row,
      Set<String> sampleNamesInGroup,
      boolean sampleGt,
      FeatureValueBundle bundle) {
    if (row == null) {
      return List.of();
    }
    String gene = row.geneName() != null && !row.geneName().isBlank()
        ? row.geneName()
        : (row.unitId() != null ? row.unitId() : "");
    String chrom = row.chromosome() != null ? row.chromosome() : "";
    String start = Long.toString(row.start1Based());
    String end = Long.toString(row.end1Based());
    String direction = row.direction() != null ? row.direction() : "";
    String locusId = annotationLocusId(row);
    List<SampleTrack> samples =
        matchingSamplesForExport(annotation, row, sampleNamesInGroup, bundle, locusId);
    if (samples.isEmpty()) {
      return List.of();
    }
    if (!sampleGt) {
      return List.of(mergedAnnotationCells(
          annotation, row, bundle, locusId, gene, chrom, start, end, direction,
          samples, null));
    }
    Map<String, List<SampleTrack>> byGenotype = new LinkedHashMap<>();
    for (SampleTrack track : samples) {
      String gt = genotypeForSample(bundle, locusId, track);
      if (gt == null || gt.isBlank()) {
        gt = "?";
      }
      byGenotype.computeIfAbsent(gt, k -> new ArrayList<>()).add(track);
    }
    List<List<String>> out = new ArrayList<>(byGenotype.size());
    for (Map.Entry<String, List<SampleTrack>> e : byGenotype.entrySet()) {
      out.add(mergedAnnotationCells(
          annotation, row, bundle, locusId, gene, chrom, start, end, direction,
          e.getValue(), e.getKey()));
    }
    return out;
  }

  /** One Excel row: locus + value columns + Sample count + semicolon Samples + Event type [+ Genotype]. */
  private static List<String> mergedAnnotationCells(
      GroupStatResult annotation,
      GroupStatResult.Row row,
      FeatureValueBundle bundle,
      String locusId,
      String gene,
      String chrom,
      String start,
      String end,
      String direction,
      List<SampleTrack> samples,
      String genotypeOrNull) {
    StringBuilder joined = new StringBuilder();
    int n = 0;
    for (SampleTrack track : samples) {
      String name = track != null ? track.getDisplayName() : null;
      if (name == null || name.isBlank()) {
        continue;
      }
      if (joined.length() > 0) {
        joined.append(';');
      }
      joined.append(name);
      n++;
    }
    List<String> cells = new ArrayList<>();
    cells.add(gene);
    cells.add(chrom);
    cells.add(start);
    cells.add(end);
    cells.addAll(valueCellsForTracks(annotation, row, bundle, locusId, samples));
    cells.add(Integer.toString(n));
    cells.add(joined.toString());
    cells.add(direction);
    if (genotypeOrNull != null) {
      cells.add(genotypeOrNull);
    }
    return cells;
  }

  /** Channel means over {@code samples}, or legacy single value when no channels. */
  private static List<String> valueCellsForTracks(
      GroupStatResult annotation,
      GroupStatResult.Row row,
      FeatureValueBundle bundle,
      String locusId,
      List<SampleTrack> samples) {
    List<SignalChannel> channels =
        annotation != null ? annotation.signalChannels() : List.of();
    if (channels == null || channels.isEmpty()) {
      return AnalysisLongTsvExport.annotationValueCells(annotation, row, bundle, null);
    }
    List<String> cells = new ArrayList<>(channels.size());
    for (SignalChannel ch : channels) {
      Double mean = null;
      if (bundle != null && locusId != null && samples != null) {
        FeatureValueMatrix matrix = bundle.matrix(ch.id());
        if (matrix != null) {
          List<Double> vals = matrix.valuesFor(locusId, samples);
          double m = GroupStatEngine.mean(vals);
          if (Double.isFinite(m)) {
            mean = m;
          }
        }
      }
      if (mean == null && annotation != null && row != null) {
        mean = annotation.channelValue(row.unitId(), ch.id());
      }
      cells.add(SignalValueType.format(ch.type(), mean));
    }
    return cells;
  }

  /**
   * Samples that belong on this annotation export row.
   * Prefer bundle pass + optional allele-CN event match so slim table summaries
   * do not drop genes from per-group sheets.
   */
  private static List<SampleTrack> matchingSamplesForExport(
      GroupStatResult annotation,
      GroupStatResult.Row row,
      Set<String> sampleNamesInGroup,
      FeatureValueBundle bundle,
      String locusId) {
    List<SignalChannel> channels =
        annotation != null ? annotation.signalChannels() : List.of();
    if (bundle != null && !bundle.isEmpty() && locusId != null && !locusId.isBlank()) {
      List<SampleTrack> deviant =
          SignalAnnotator.deviantTracksForUnit(bundle, channels, null, locusId);
      SignalEventDirection wantDir = SignalEventDirection.parseRowDirection(
          row != null ? row.direction() : null);
      List<SampleTrack> out = new ArrayList<>();
      for (SampleTrack track : deviant) {
        if (track == null || track.getDisplayName() == null) {
          continue;
        }
        if (sampleNamesInGroup != null && !sampleNamesInGroup.contains(track.getDisplayName())) {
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
    // Fallback: table expand summaries (may be slimmed).
    List<SampleTrack> fromGroups = new ArrayList<>();
    if (row == null || row.groups() == null) {
      return fromGroups;
    }
    for (GroupStatResult.GroupSummary g : row.groups()) {
      if (g == null || g.groupName() == null || SignalAnnotator.isCohortExpandSummary(g)) {
        continue;
      }
      if (sampleNamesInGroup != null && !sampleNamesInGroup.contains(g.groupName())) {
        continue;
      }
      SampleTrack track = trackByName(bundle, g.groupName());
      if (track != null) {
        fromGroups.add(track);
      } else {
        fromGroups.add(new SampleTrack(g.groupName()));
      }
    }
    return fromGroups;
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
      FeatureValueBundle bundle,
      String unitId,
      SampleTrack track) {
    if (bundle == null || unitId == null || track == null) {
      return "";
    }
    String gt = bundle.genotype(unitId, track);
    return gt != null ? gt : "";
  }

  /**
   * Compact gene/signal listing sheets — one per {@link SampleGroup} — using the same
   * columns as {@link org.baseplayer.analysis.export.AnalysisLongTsvExport} annotation TSV.
   * Sheet wrappers are cheap; row cells materialize in {@link SheetSource#writeRows}.
   */
  public static List<SheetSource> annotationSheetsBySampleGroup(
      GroupStatResult annotation, Set<String> usedNamesLower) {
    if (annotation == null || annotation.rows() == null || annotation.rows().isEmpty()) {
      return List.of();
    }
    List<GroupStatResult.Row> allRows = List.copyOf(annotation.rows());
    boolean sampleGt = AnalysisSession.get().isShowAlleleCnGenotype();
    List<String> headers =
        AnalysisLongTsvExport.annotationHeaders(sampleGt, annotation.signalChannels());
    FeatureValueBundle bundle = AnalysisSession.get().getSignalBundle();
    return GroupExcelSheets.forEachSampleGroup(usedNamesLower, (sheetName, group) -> {
      Set<String> inGroup = GroupExcelSheets.sampleNamesInGroup(group);
      if (inGroup.isEmpty()) {
        return null;
      }
      String name = sheetName.startsWith("Signals") ? sheetName : ("Signals - " + sheetName);
      if (name.length() > 31) {
        name = name.substring(0, 31);
      }
      final String sheet = name;
      final Set<String> groupNames = Set.copyOf(inGroup);
      return new SheetSource() {
        @Override public String name() { return sheet; }
        @Override public List<String> headers() { return headers; }
        @Override public int estimatedRows() { return allRows.size(); }
        @Override public void writeRows(Consumer<List<String>> rowConsumer) {
          for (GroupStatResult.Row row : allRows) {
            for (List<String> cells :
                annotationRows(annotation, row, groupNames, sampleGt, bundle)) {
              rowConsumer.accept(cells);
            }
          }
        }
      };
    });
  }

  private static void appendSheets(
      List<SheetSource> out, Set<String> used, GroupStatResult result) {
    for (SheetSource sheet : sheetSources(result)) {
      String name = uniqueName(sheet.name(), used);
      used.add(name.toLowerCase(Locale.ROOT));
      out.add(rename(sheet, name));
    }
  }

  private static SheetSource rename(SheetSource sheet, String name) {
    return new SheetSource() {
      @Override
      public String name() {
        return name;
      }

      @Override
      public List<String> headers() {
        return sheet.headers();
      }

      @Override
      public int estimatedRows() {
        return sheet.estimatedRows();
      }

      @Override
      public void writeRows(Consumer<List<String>> rowConsumer) {
        sheet.writeRows(rowConsumer);
      }
    };
  }

  private static String uniqueName(String base, Set<String> usedLower) {
    String candidate = base != null ? base : "Group";
    if (!usedLower.contains(candidate.toLowerCase(Locale.ROOT))) {
      return candidate;
    }
    int n = 2;
    while (usedLower.contains((candidate + " (" + n + ")").toLowerCase(Locale.ROOT))) {
      n++;
    }
    return candidate + " (" + n + ")";
  }

  private static List<String> buildHeaders(List<String> groupNames) {
    List<String> headers = new ArrayList<>();
    headers.add("Unit");
    headers.add("Chromosome");
    headers.add("Start");
    headers.add("End");
    headers.add("effect");
    headers.add("Delta");
    headers.add("p");
    headers.add("q");
    headers.add("Diff");
    headers.add("Test");
    headers.add("Mode");
    for (String gName : groupNames) {
      String prefix = safePrefix(gName);
      headers.add(prefix + "_nTotal");
      headers.add(prefix + "_nObserved");
      headers.add(prefix + "_nSignal");
      headers.add(prefix + "_pctSignal");
      headers.add(prefix + "_nPos");
      headers.add(prefix + "_nNeg");
      headers.add(prefix + "_mean");
      headers.add(prefix + "_median");
      headers.add(prefix + "_meanSignal");
      headers.add(prefix + "_sd");
      headers.add(prefix + "_min");
      headers.add(prefix + "_max");
      headers.add(prefix + "_p10");
      headers.add(prefix + "_p90");
      headers.add(prefix + "_p95");
      headers.add(prefix + "_meanTop10Pct");
      headers.add(prefix + "_meanTop5Pct");
      headers.add(prefix + "_meanBottom10Pct");
      headers.add(prefix + "_meanBottom5Pct");
    }
    return headers;
  }

  private static List<String> toCells(
      GroupStatResult.Row row,
      GroupStatResult result,
      List<String> groupNames) {
    List<String> cells = new ArrayList<>(32 + groupNames.size() * 19);
    cells.add(nz(row.geneName()));
    cells.add(nz(row.chromosome()));
    cells.add(Long.toString(row.start1Based()));
    cells.add(Long.toString(row.end1Based()));
    cells.add(fmt(row.effectVsBaseline()));
    cells.add(fmt(ThresholdFilter.differenceMagnitude(row)));
    cells.add(fmt(row.pValue()));
    cells.add(fmt(row.qValue()));
    cells.add(GroupComparisonDiffFormat.formatDiffPlain(result.mode(), row));
    cells.add(nz(row.testName()));
    cells.add(result.mode() != null ? result.mode().name() : "");
    for (String gName : groupNames) {
      GroupStatResult.GroupSummary g = findGroup(row.groups(), gName);
      if (g == null) {
        for (int i = 0; i < 19; i++) {
          cells.add("");
        }
        continue;
      }
      cells.add(Integer.toString(g.nTotal()));
      cells.add(Integer.toString(g.nObserved()));
      cells.add(Integer.toString(g.nSignal()));
      cells.add(fmt(g.pctSignal()));
      cells.add(Integer.toString(g.nPos()));
      cells.add(Integer.toString(g.nNeg()));
      cells.add(fmt(g.mean()));
      cells.add(fmt(g.median()));
      cells.add(fmt(g.meanSignal()));
      cells.add(fmt(g.sd()));
      cells.add(fmt(g.min()));
      cells.add(fmt(g.max()));
      cells.add(fmt(g.p10()));
      cells.add(fmt(g.p90()));
      cells.add(fmt(g.p95()));
      cells.add(fmt(g.meanTop10Pct()));
      cells.add(fmt(g.meanTop5Pct()));
      cells.add(fmt(g.meanBottom10Pct()));
      cells.add(fmt(g.meanBottom5Pct()));
    }
    return cells;
  }

  private static String buildMethodText(GroupStatResult result) {
    StringBuilder sb = new StringBuilder();
    if (result.summary() != null) {
      sb.append(result.summary());
    }
    String strip = result.methodStrip();
    if (strip != null && !strip.isBlank()) {
      if (sb.length() > 0) {
        sb.append('\n');
      }
      sb.append(strip);
    }
    if (sb.length() > 0) {
      sb.append('\n');
    }
    sb.append("Top/bottom 5%/10% means are exploratory only and do not drive Δ / p / q.\n");
    sb.append("nSignal = samples with non-zero value; nObserved = explicit matrix values; ");
    sb.append("nTotal = group roster.\n");
    if (GroupStatResult.usesPolarityRateDiff(result.mode())) {
      sb.append("Diff for mutations/SV: direction split (gain vs loss) or hit-rate extremes ");
      sb.append("(e.g. group3 −80% · group1 −10%); flags mixed +/- within a group. ");
      sb.append("Hits show polarity + percent only. Δ is |max−min| roster means (zeros dilute).");
    } else {
      sb.append("Diff for Signal: ↑/↓ mark highest/lowest group means. ");
      sb.append("Δ is |max−min| roster means.");
    }
    return sb.toString();
  }

  private static List<String> orderedGroupNames(GroupStatResult result) {
    Set<String> names = new LinkedHashSet<>();
    if (result.rows() != null) {
      for (GroupStatResult.Row row : result.rows()) {
        if (row.groups() == null) {
          continue;
        }
        for (GroupStatResult.GroupSummary g : row.groups()) {
          if (g != null && g.groupName() != null) {
            names.add(g.groupName());
          }
        }
      }
    }
    return new ArrayList<>(names);
  }

  private static GroupStatResult.GroupSummary findGroup(
      List<GroupStatResult.GroupSummary> groups, String name) {
    if (groups == null || name == null) {
      return null;
    }
    for (GroupStatResult.GroupSummary g : groups) {
      if (g != null && name.equals(g.groupName())) {
        return g;
      }
    }
    return null;
  }

  private static String safePrefix(String name) {
    if (name == null || name.isBlank()) {
      return "G";
    }
    return name.replaceAll("[^A-Za-z0-9]+", "_");
  }

  private static String safeSheetName(String name) {
    if (name == null || name.isBlank()) {
      return "Results";
    }
    String cleaned = name.replaceAll("[\\\\/?*\\[\\]]", "_");
    return cleaned.length() > 31 ? cleaned.substring(0, 31) : cleaned;
  }

  private static String nz(String s) {
    return s != null ? s : "";
  }

  private static String fmt(Double v) {
    if (v == null || Double.isNaN(v)) {
      return "";
    }
    return Double.toString(v);
  }

  private static String fmt(double v) {
    if (Double.isNaN(v)) {
      return "";
    }
    return Double.toString(v);
  }
}
