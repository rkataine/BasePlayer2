package org.baseplayer.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.EnumSet;
import java.util.List;

import org.baseplayer.analysis.allelecn.AlleleCnEvent;
import org.baseplayer.analysis.grid.FeatureValueBundle;
import org.baseplayer.analysis.groupstat.GroupStatResult;
import org.baseplayer.analysis.signal.SignalAnnotator;
import org.baseplayer.analysis.signal.SignalChannel;
import org.baseplayer.analysis.signal.SignalComparisonSettings;
import org.baseplayer.analysis.signal.SignalEventDirection;
import org.baseplayer.analysis.signal.SignalSourceSpec;
import org.baseplayer.analysis.signal.SignalValueThresholds;
import org.baseplayer.analysis.signal.SignalValueType;
import org.baseplayer.io.table.MappedTableColumnRole;
import org.baseplayer.samples.SampleTrack;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Allele-CN canvas paint gate: Sample Comparison + event-type filters drive keep-set.
 */
class AnalysisSessionAlleleCnPaintGateTest {

  private static SignalChannel minor() {
    return new SignalChannel(
        "minor", "Minor", SignalValueType.ALLELE_CN, MappedTableColumnRole.MINOR_CN,
        SignalValueThresholds.defaultsFor(SignalValueType.ALLELE_CN));
  }

  private static SignalChannel major() {
    return new SignalChannel(
        "major", "Major", SignalValueType.ALLELE_CN, MappedTableColumnRole.MAJOR_CN,
        SignalValueThresholds.defaultsFor(SignalValueType.ALLELE_CN));
  }

  @BeforeEach
  void clear() {
    AnalysisSession.get().clear();
  }

  @Test
  void minSharedDropsSingletonLocusFromPaintGate() {
    SampleTrack a = new SampleTrack("A");
    SampleTrack b = new SampleTrack("B");
    List<SignalChannel> channels = List.of(minor(), major());
    FeatureValueBundle bundle = new FeatureValueBundle(channels);

    // SHARED: LOH in both samples
    bundle.putLocus("SHARED", "chr1", 100, 200);
    bundle.put("minor", "SHARED", a, 0.0);
    bundle.put("major", "SHARED", a, 2.0);
    bundle.put("minor", "SHARED", b, 0.0);
    bundle.put("major", "SHARED", b, 2.0);

    // SINGLE: Gain in A only
    bundle.putLocus("SINGLE", "chr1", 300, 400);
    bundle.put("minor", "SINGLE", a, 1.0);
    bundle.put("major", "SINGLE", a, 2.0);

    GroupStatResult annotated = SignalAnnotator.annotateBundle(
        AnalysisMode.SIGNAL, bundle, channels, List.of(a, b), "test");

    SignalSourceSpec spec = new SignalSourceSpec();
    spec.setChannels(channels);
    AnalysisSession session = AnalysisSession.get();
    session.setSignalSpec(spec);
    session.putAnnotation(AnalysisMode.SIGNAL, annotated, null, null, bundle);

    assertTrue(session.isAlleleCnPaintGateActive());
    assertEquals(2, session.alleleCnPaintKeepLociSnapshot().size());

    // Overlapping diploid segment always paints as NONE.
    assertEquals(
        AlleleCnEvent.NONE,
        session.alleleCnEventForPaint(a, "chr1", 100, 200, 1.0, 1.0));

    // Both event loci paint before Sample Comparison.
    assertEquals(
        AlleleCnEvent.LOH,
        session.alleleCnEventForPaint(a, "chr1", 100, 200, 0.0, 2.0));
    assertEquals(
        AlleleCnEvent.LOH,
        session.alleleCnEventForPaint(b, "chr1", 100, 200, 0.0, 2.0));
    assertEquals(
        AlleleCnEvent.GAIN,
        session.alleleCnEventForPaint(a, "chr1", 300, 400, 1.0, 2.0));

    SignalComparisonSettings settings = new SignalComparisonSettings();
    settings.setGeneLevel(true);
    settings.setMinSharedSamples(2);
    session.setSignalComparison(settings);

    assertTrue(session.isAlleleCnPaintGateActive());
    assertEquals(1, session.alleleCnPaintKeepLociSnapshot().size());
    assertEquals(
        AlleleCnEvent.LOH,
        session.alleleCnPaintKeepLociSnapshot().get(0).event());

    // SHARED LOH still paints for both present samples; SINGLE Gain gated out.
    assertEquals(
        AlleleCnEvent.LOH,
        session.alleleCnEventForPaint(a, "chr1", 100, 200, 0.0, 2.0));
    assertEquals(
        AlleleCnEvent.LOH,
        session.alleleCnEventForPaint(b, "chr1", 100, 200, 0.0, 2.0));
    assertNull(session.alleleCnEventForPaint(a, "chr1", 300, 400, 1.0, 2.0));
    assertFalse(
        session.alleleCnEventVisibleInView(
            a, "chr1", 300, 400, AlleleCnEvent.GAIN));
  }

  @Test
  void emptyFilteredAnnotationKeepsGateActiveAndHidesEvents() {
    SampleTrack a = new SampleTrack("A");
    SampleTrack b = new SampleTrack("B");
    List<SignalChannel> channels = List.of(minor(), major());
    FeatureValueBundle bundle = new FeatureValueBundle(channels);

    bundle.putLocus("SHARED", "chr1", 100, 200);
    bundle.put("minor", "SHARED", a, 0.0);
    bundle.put("major", "SHARED", a, 2.0);
    bundle.put("minor", "SHARED", b, 0.0);
    bundle.put("major", "SHARED", b, 2.0);

    bundle.putLocus("SINGLE", "chr1", 300, 400);
    bundle.put("minor", "SINGLE", a, 1.0);
    bundle.put("major", "SINGLE", a, 2.0);

    GroupStatResult annotated = SignalAnnotator.annotateBundle(
        AnalysisMode.SIGNAL, bundle, channels, List.of(a, b), "test");

    SignalSourceSpec spec = new SignalSourceSpec();
    spec.setChannels(channels);
    AnalysisSession session = AnalysisSession.get();
    session.setSignalSpec(spec);
    session.putAnnotation(AnalysisMode.SIGNAL, annotated, null, null, bundle);

    // Impossible shared floor → every unit dropped from the table.
    SignalComparisonSettings settings = new SignalComparisonSettings();
    settings.setGeneLevel(true);
    settings.setMinSharedSamples(3);
    session.setSignalComparison(settings);

    assertTrue(session.isAlleleCnPaintGateActive());
    assertTrue(session.alleleCnPaintKeepLociSnapshot().isEmpty());
    assertNull(session.alleleCnEventForPaint(a, "chr1", 100, 200, 0.0, 2.0));
    assertNull(session.alleleCnEventForPaint(a, "chr1", 300, 400, 1.0, 2.0));
    assertEquals(
        AlleleCnEvent.NONE,
        session.alleleCnEventForPaint(a, "chr1", 100, 200, 1.0, 1.0));
  }

  @Test
  void paintGateRequiresSamplePresentForOverlappingKeptLocus() {
    SampleTrack a = new SampleTrack("A");
    SampleTrack b = new SampleTrack("B");
    List<SignalChannel> channels = List.of(minor(), major());
    FeatureValueBundle bundle = new FeatureValueBundle(channels);

    // Shared artefact gene — LOH in both (dropped by maxShared=1).
    bundle.putLocus("SHARED", "chr1", 100, 200);
    bundle.put("minor", "SHARED", a, 0.0);
    bundle.put("major", "SHARED", a, 2.0);
    bundle.put("minor", "SHARED", b, 0.0);
    bundle.put("major", "SHARED", b, 2.0);

    // Private gene inside the artefact span — LOH in A only (kept).
    bundle.putLocus("PRIVATE", "chr1", 140, 160);
    bundle.put("minor", "PRIVATE", a, 0.0);
    bundle.put("major", "PRIVATE", a, 2.0);

    GroupStatResult annotated = SignalAnnotator.annotateBundle(
        AnalysisMode.SIGNAL, bundle, channels, List.of(a, b), "test");

    SignalSourceSpec spec = new SignalSourceSpec();
    spec.setChannels(channels);
    AnalysisSession session = AnalysisSession.get();
    session.setSignalSpec(spec);
    session.putAnnotation(AnalysisMode.SIGNAL, annotated, null, null, bundle);

    SignalComparisonSettings settings = new SignalComparisonSettings();
    settings.setGeneLevel(true);
    settings.setMaxSharedSamples(1);
    session.setSignalComparison(settings);

    assertTrue(session.isAlleleCnPaintGateActive());
    assertEquals(1, session.alleleCnPaintKeepLociSnapshot().size());
    assertEquals(
        AlleleCnEvent.LOH,
        session.alleleCnPaintKeepLociSnapshot().get(0).event());

    // Long artefact segment overlaps PRIVATE; only A is present for that unit.
    assertEquals(
        AlleleCnEvent.LOH,
        session.alleleCnEventForPaint(a, "chr1", 100, 200, 0.0, 2.0));
    assertNull(session.alleleCnEventForPaint(b, "chr1", 100, 200, 0.0, 2.0));
  }

  @Test
  void eventTypeFilterRemovesDisallowedLociFromPaintGate() {
    SampleTrack track = new SampleTrack("s1");
    List<SignalChannel> channels = List.of(minor(), major());
    FeatureValueBundle bundle = new FeatureValueBundle(channels);

    bundle.putLocus("LOH_GENE", "chr1", 100, 200);
    bundle.put("minor", "LOH_GENE", track, 0.0);
    bundle.put("major", "LOH_GENE", track, 2.0);

    bundle.putLocus("GAIN_GENE", "chr1", 300, 400);
    bundle.put("minor", "GAIN_GENE", track, 1.0);
    bundle.put("major", "GAIN_GENE", track, 2.0);

    GroupStatResult annotated = SignalAnnotator.annotateBundle(
        AnalysisMode.SIGNAL, bundle, channels, List.of(track), "test");

    SignalSourceSpec spec = new SignalSourceSpec();
    spec.setChannels(channels);
    AnalysisSession session = AnalysisSession.get();
    session.setSignalSpec(spec);
    session.putAnnotation(AnalysisMode.SIGNAL, annotated, null, null, bundle);

    assertEquals(2, session.alleleCnPaintKeepLociSnapshot().size());

    spec.setAllowedEventDirections(EnumSet.of(SignalEventDirection.LOH));
    session.setSignalSpec(spec);
    session.refilterSignalAnnotation();

    assertEquals(1, session.alleleCnPaintKeepLociSnapshot().size());
    assertEquals(
        AlleleCnEvent.LOH,
        session.alleleCnEventForPaint(track, "chr1", 100, 200, 0.0, 2.0));
    assertNull(session.alleleCnEventForPaint(track, "chr1", 300, 400, 1.0, 2.0));
  }

  @Test
  void nonAlleleCnAnnotationLeavesPaintGateInactive() {
    GroupStatResult.Row row = new GroupStatResult.Row(
        "G", "G", "1", 1, 2,
        List.of(GroupStatResult.GroupSummary.basic(1, "g1", 5, 1.0, 1.0)),
        null, null, null, "t", "up");
    GroupStatResult ann = new GroupStatResult(
        AnalysisMode.SIGNAL, List.of(1), null, List.of(row), "raw");

    AnalysisSession session = AnalysisSession.get();
    session.putAnnotation(AnalysisMode.SIGNAL, ann, null, null, null);

    assertFalse(session.isAlleleCnPaintGateActive());
    // Without gate, raw classifier wins (Gain paints).
    assertEquals(
        AlleleCnEvent.GAIN,
        session.alleleCnEventForPaint(null, "1", 1, 2, 1.0, 2.0));
  }
}
