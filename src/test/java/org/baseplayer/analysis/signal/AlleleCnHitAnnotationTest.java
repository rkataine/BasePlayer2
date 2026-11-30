package org.baseplayer.analysis.signal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.baseplayer.analysis.AnalysisMode;
import org.baseplayer.analysis.grid.FeatureValueMatrix;
import org.baseplayer.analysis.groupstat.GroupStatResult;
import org.baseplayer.samples.SampleTrack;
import org.junit.jupiter.api.Test;

class AlleleCnHitAnnotationTest {

  @Test
  void positiveOnlyKeepsAnyPositiveValue() {
    SignalValueThresholds thr = new SignalValueThresholds();
    thr.setPositiveOnly(true);
    assertFalse(thr.passes(0.0));
    assertTrue(thr.passes(0.01));
    assertTrue(thr.passes(1.0));
  }

  @Test
  void annotateListsOnlyHitGenes() {
    SampleTrack a = new SampleTrack("A");
    SampleTrack b = new SampleTrack("B");
    FeatureValueMatrix matrix = new FeatureValueMatrix();
    matrix.setMissingDefault(0.0);
    matrix.putLocus("HIT_GENE", "chr1", 100, 200);
    matrix.putLocus("QUIET_GENE", "chr1", 300, 400);
    matrix.put("HIT_GENE", a, 1.0);
    matrix.put("HIT_GENE", b, 0.0);
    matrix.put("QUIET_GENE", a, 0.0);
    matrix.put("QUIET_GENE", b, 0.0);

    SignalValueThresholds thr = new SignalValueThresholds();
    thr.setPositiveOnly(true);
    GroupStatResult result = SignalAnnotator.annotate(
        AnalysisMode.SIGNAL, matrix, List.of(a, b), thr, "Signal TABLE_VALUES / MEAN");

    assertEquals(1, result.rows().size());
    assertEquals("HIT_GENE", result.rows().get(0).geneName());
    assertEquals(1, result.rows().get(0).groups().size());
  }
}
