package org.baseplayer.analysis.allelecn;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.baseplayer.analysis.signal.SignalEventDirection;
import org.junit.jupiter.api.Test;

class AlleleCnEventTest {

  @Test
  void diploidOneOneIsNone() {
    assertEquals(AlleleCnEvent.NONE, AlleleCnEvent.fromAlleleCn(1.0, 1.0));
    assertEquals(AlleleCnEvent.NONE,
        AlleleCnEvent.fromSegment(new AlleleCnSegment("1", 100, 200, "s1", 1.0, 1.0, 2.0, null)));
  }

  @Test
  void minorLostMajorRemainsIsLoh() {
    assertEquals(AlleleCnEvent.LOH, AlleleCnEvent.fromAlleleCn(0.0, 1.0));
    assertEquals(AlleleCnEvent.LOH, AlleleCnEvent.fromAlleleCn(0.0, 2.0));
    assertEquals(AlleleCnEvent.LOH,
        AlleleCnEvent.fromSegment(new AlleleCnSegment("1", 100, 200, "s1", 0.0, 2.0, 2.0, null)));
  }

  @Test
  void elevatedTotalIsGain() {
    assertEquals(AlleleCnEvent.GAIN, AlleleCnEvent.fromAlleleCn(1.0, 2.0));
    assertEquals(AlleleCnEvent.GAIN, AlleleCnEvent.fromAlleleCn(2.0, 2.0));
  }

  @Test
  void homozygousDeletionIsLoss() {
    assertEquals(AlleleCnEvent.LOSS, AlleleCnEvent.fromAlleleCn(0.0, 0.0));
  }

  @Test
  void missingValuesAreNone() {
    assertEquals(AlleleCnEvent.NONE, AlleleCnEvent.fromAlleleCn(null, null));
    assertEquals(AlleleCnEvent.NONE, AlleleCnEvent.fromSegment(null));
  }

  @Test
  void colorsAndLabels() {
    assertArrayEquals(new int[] {45, 95, 210}, AlleleCnEvent.GAIN.rgb());
    assertArrayEquals(new int[] {180, 90, 40}, AlleleCnEvent.LOSS.rgb());
    assertArrayEquals(new int[] {210, 55, 55}, AlleleCnEvent.LOH.rgb());
    assertArrayEquals(new int[] {128, 128, 128}, AlleleCnEvent.NONE.rgb());
    assertEquals("LOH", AlleleCnEvent.LOH.filterLabel());
    assertEquals("↑ Gain", AlleleCnEvent.GAIN.label());
  }

  @Test
  void signalEventDirectionDelegates() {
    for (double[] cn : new double[][] {{0, 0}, {0, 1}, {0, 2}, {1, 1}, {1, 2}, {2, 2}}) {
      AlleleCnEvent event = AlleleCnEvent.fromAlleleCn(cn[0], cn[1]);
      assertEquals(event.name(), SignalEventDirection.fromAlleleCn(cn[0], cn[1]).name());
    }
    assertEquals(AlleleCnEvent.GAIN_TOTAL_CN, SignalEventDirection.GAIN_TOTAL_CN);
    assertEquals(AlleleCnEvent.LOSS_TOTAL_CN, SignalEventDirection.LOSS_TOTAL_CN);
  }
}
