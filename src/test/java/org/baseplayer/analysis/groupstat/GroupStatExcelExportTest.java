package org.baseplayer.analysis.groupstat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.baseplayer.analysis.AnalysisMode;
import org.baseplayer.analysis.AnalysisSession;
import org.baseplayer.analysis.grid.FeatureValueBundle;
import org.baseplayer.analysis.grid.FeatureValueMatrix;
import org.baseplayer.analysis.signal.SignalAnnotator;
import org.baseplayer.analysis.signal.SignalChannel;
import org.baseplayer.analysis.signal.SignalValueThresholds;
import org.baseplayer.analysis.signal.SignalValueType;
import org.baseplayer.io.VariantTableExcelWriter.SheetSource;
import org.baseplayer.io.table.MappedTableColumnRole;
import org.baseplayer.samples.SampleGroup;
import org.baseplayer.samples.SampleTrack;
import org.baseplayer.services.SampleRegistry;
import org.baseplayer.services.ServiceRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javafx.application.Platform;

class GroupStatExcelExportTest {

  @BeforeAll
  static void initJavaFx() {
    try {
      Platform.startup(() -> {});
    } catch (IllegalStateException ignored) {
      // toolkit already started
    }
  }

  @BeforeEach
  @AfterEach
  void clearSessionAndGroups() {
    AnalysisSession.get().clear();
    AnalysisSession.get().setShowAlleleCnGenotype(false);
    SampleRegistry registry = ServiceRegistry.getInstance().getSampleRegistry();
    for (SampleGroup group : List.copyOf(registry.getSampleGroups())) {
      if (group != null) {
        registry.removeSampleGroup(group.getId());
      }
    }
    registry.getSampleTracks().clear();
  }

  @Test
  void hasActiveAnalysisSheetsIsTrueWithoutBuildingSheets() {
    SampleTrack a = new SampleTrack("A");
    FeatureValueMatrix matrix = new FeatureValueMatrix();
    matrix.putLocus("G", "chr1", 1, 2);
    matrix.put("G", a, 1.0);
    GroupStatResult annotated = SignalAnnotator.annotate(
        AnalysisMode.SIGNAL, matrix, List.of(a), new SignalValueThresholds(), "test");
    AnalysisSession.get().putAnnotation(AnalysisMode.SIGNAL, annotated, matrix, null);

    assertTrue(GroupStatExcelExport.hasActiveAnalysisSheets(AnalysisSession.get()));
    assertFalse(GroupStatExcelExport.hasActiveAnalysisSheets(null));
  }

  @Test
  void annotationSheetsBySampleGroupAreLazyUntilWriteRows() {
    List<SignalChannel> channels = alleleCnChannels();
    FeatureValueBundle bundle = new FeatureValueBundle(channels);
    SampleTrack a = new SampleTrack("A");
    SampleTrack b = new SampleTrack("B");
    bundle.putLocus("TP53", "17", 100, 200);
    bundle.put("minor", "TP53", a, 0.0);
    bundle.put("major", "TP53", a, 1.0);
    bundle.put("minor", "TP53", b, 0.0);
    bundle.put("major", "TP53", b, 1.0);

    SampleRegistry registry = ServiceRegistry.getInstance().getSampleRegistry();
    registry.getSampleTracks().add(a);
    registry.getSampleTracks().add(b);
    SampleGroup g1 = registry.createSampleGroup("Group1");
    SampleGroup g2 = registry.createSampleGroup("Group2");
    registry.setTracksExclusiveGroup(List.of(a), g1.getId());
    registry.setTracksExclusiveGroup(List.of(b), g2.getId());

    GroupStatResult annotated = SignalAnnotator.annotateBundle(
        AnalysisMode.SIGNAL, bundle, channels, List.of(a, b), "Allele-CN");
    AnalysisSession.get().putAnnotation(
        AnalysisMode.SIGNAL, annotated, bundle.primaryMatrix(), null, bundle);

    List<SheetSource> sheets =
        GroupStatExcelExport.annotationSheetsBySampleGroup(annotated, new LinkedHashSet<>());
    assertEquals(2, sheets.size());

    AtomicInteger rows = new AtomicInteger();
    for (SheetSource sheet : sheets) {
      sheet.writeRows(cells -> rows.incrementAndGet());
    }
    assertTrue(rows.get() >= 2, "each group should emit at least one gene row");
  }

  @Test
  void excelMergesSamplesAndSplitsRowsByGenotype() {
    List<SignalChannel> channels = alleleCnChannels();
    FeatureValueBundle bundle = new FeatureValueBundle(channels);
    SampleTrack aa1 = new SampleTrack("aa1");
    SampleTrack aa2 = new SampleTrack("aa2");
    SampleTrack bb1 = new SampleTrack("bb1");
    for (SampleTrack t : List.of(aa1, aa2, bb1)) {
      bundle.putLocus("TP53", "17", 100, 200);
      bundle.put("minor", "TP53", t, 0.0);
      bundle.put("major", "TP53", t, 1.0);
    }
    bundle.putGenotype("TP53", aa1, "AA");
    bundle.putGenotype("TP53", aa2, "AA");
    bundle.putGenotype("TP53", bb1, "BB");

    SampleRegistry registry = ServiceRegistry.getInstance().getSampleRegistry();
    registry.getSampleTracks().addAll(List.of(aa1, aa2, bb1));
    SampleGroup all = registry.createSampleGroup("All");
    registry.setTracksExclusiveGroup(List.of(aa1, aa2, bb1), all.getId());

    GroupStatResult annotated = SignalAnnotator.annotateBundle(
        AnalysisMode.SIGNAL, bundle, channels, List.of(aa1, aa2, bb1), "Allele-CN");
    AnalysisSession.get().putAnnotation(
        AnalysisMode.SIGNAL, annotated, bundle.primaryMatrix(), null, bundle);
    AnalysisSession.get().setShowAlleleCnGenotype(true);

    List<SheetSource> sheets =
        GroupStatExcelExport.annotationSheetsBySampleGroup(annotated, new LinkedHashSet<>());
    assertEquals(1, sheets.size());
    List<String> headers = sheets.get(0).headers();
    assertTrue(headers.contains("Genotype"));
    assertTrue(headers.contains("Sample count"));
    assertTrue(headers.contains("Samples"));

    int geneIdx = headers.indexOf("Gene");
    int nIdx = headers.indexOf("Sample count");
    int samplesIdx = headers.indexOf("Samples");
    int gtIdx = headers.indexOf("Genotype");
    List<List<String>> tp53 = new ArrayList<>();
    sheets.get(0).writeRows(cells -> {
      if ("TP53".equals(cells.get(geneIdx))) {
        tp53.add(List.copyOf(cells));
      }
    });
    assertEquals(2, tp53.size(), "AA and BB → two merged rows");
    Map<String, List<String>> byGt = new LinkedHashMap<>();
    for (List<String> row : tp53) {
      byGt.put(row.get(gtIdx), row);
    }
    assertTrue(byGt.containsKey("AA"));
    assertTrue(byGt.containsKey("BB"));
    assertEquals("2", byGt.get("AA").get(nIdx));
    assertEquals("aa1;aa2", byGt.get("AA").get(samplesIdx));
    assertEquals("1", byGt.get("BB").get(nIdx));
    assertEquals("bb1", byGt.get("BB").get(samplesIdx));
  }

  private static List<SignalChannel> alleleCnChannels() {
    return List.of(
        new SignalChannel(
            "minor", "Minor", SignalValueType.ALLELE_CN, MappedTableColumnRole.MINOR_CN,
            SignalValueThresholds.defaultsFor(SignalValueType.ALLELE_CN)),
        new SignalChannel(
            "major", "Major", SignalValueType.ALLELE_CN, MappedTableColumnRole.MAJOR_CN,
            SignalValueThresholds.defaultsFor(SignalValueType.ALLELE_CN)));
  }
}
