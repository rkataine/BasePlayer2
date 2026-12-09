package org.baseplayer.analysis.signal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.baseplayer.analysis.AnalysisMode;
import org.baseplayer.analysis.AnalysisSession;
import org.baseplayer.analysis.export.AnalysisLongTsvExport;
import org.baseplayer.analysis.grid.FeatureValueBundle;
import org.baseplayer.analysis.grid.FeatureValueMatrix;
import org.baseplayer.analysis.groupstat.GroupStatResult;
import org.baseplayer.io.table.MappedTableColumnRole;
import org.baseplayer.samples.SampleTrack;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AlleleCnGenotypeAnnotationTest {

  @TempDir
  Path tempDir;

  @AfterEach
  void resetFlag() {
    AnalysisSession.get().setShowAlleleCnGenotype(false);
  }

  @Test
  void bundleGenotypeSurvivesCollect() {
    SampleTrack track = new SampleTrack("child");
    List<SignalChannel> channels = alleleCnChannels();
    FeatureValueBundle bundle = new FeatureValueBundle(channels);
    bundle.put("minor", "TP53", track, 0.0);
    bundle.put("major", "TP53", track, 2.0);
    bundle.putLocus("TP53", "17", 100, 200);
    bundle.putGenotype("TP53", track, "BB");
    assertEquals("BB", bundle.genotype("TP53", track));
  }

  @Test
  void annotationTsvExpandsPerSampleWhenFlagOn() throws Exception {
    SampleTrack track = new SampleTrack("child");
    List<SignalChannel> channels = alleleCnChannels();
    FeatureValueBundle bundle = new FeatureValueBundle(channels);
    bundle.put("minor", "TP53", track, 0.0);
    bundle.put("major", "TP53", track, 2.0);
    bundle.putLocus("TP53", "17", 100, 200);
    bundle.putGenotype("TP53", track, "AA");
    GroupStatResult result = SignalAnnotator.annotateBundle(
        AnalysisMode.SIGNAL, bundle, channels, List.of(track), "Allele-CN");

    AnalysisSession session = AnalysisSession.get();
    session.putAnnotation(
        AnalysisMode.SIGNAL, result, new FeatureValueMatrix(), null, bundle);

    session.setShowAlleleCnGenotype(false);
    Path offPath = tempDir.resolve("off.tsv");
    AnalysisLongTsvExport.writeSignalAnnotation(offPath, session);
    String off = Files.readString(offPath);
    assertFalse(off.contains("Genotype"));
    assertTrue(off.startsWith(
        "Gene\tChrom\tStart\tEnd\tMinor\tMajor\tSample count\tSamples\tEvent type\n"));

    session.setShowAlleleCnGenotype(true);
    Path onPath = tempDir.resolve("on.tsv");
    AnalysisLongTsvExport.writeSignalAnnotation(onPath, session);
    String text = Files.readString(onPath);
    assertTrue(text.contains("Genotype"));
    assertTrue(text.contains("child"));
    assertTrue(text.contains("AA"));
  }

  @Test
  void annotationHeadersHelper() {
    assertEquals(8, AnalysisLongTsvExport.annotationHeaders(false).size());
    assertEquals(9, AnalysisLongTsvExport.annotationHeaders(true).size());
    assertEquals(
        "Genotype",
        AnalysisLongTsvExport.annotationHeaders(true).get(8));
    assertEquals(
        List.of("Gene", "Chrom", "Start", "End", "Minor", "Major",
            "Sample count", "Samples", "Event type"),
        AnalysisLongTsvExport.annotationHeaders(false, alleleCnChannels()));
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
