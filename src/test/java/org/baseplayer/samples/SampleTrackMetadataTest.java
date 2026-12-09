package org.baseplayer.samples;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;

import org.junit.jupiter.api.Test;

class SampleTrackMetadataTest {

  @Test
  void metadataSetClearAndReplace() throws Exception {
    try (SampleTrack track = new SampleTrack("S1")) {
      assertTrue(track.getMetadata().isEmpty());
      track.setMetadataValue("purity", 0.7);
      assertEquals(0.7, track.getMetadataValue("purity"), 1e-9);
      track.setMetadataValue("purity", null);
      assertNull(track.getMetadataValue("purity"));
      track.setMetadata(Map.of("purity", 0.4, "ploidy", 2.0));
      assertEquals(2, track.getMetadata().size());
      track.clearMetadata();
      assertTrue(track.getMetadata().isEmpty());
    }
  }

  @Test
  void includedInProjectDefaultsTrue() throws Exception {
    try (SampleTrack track = new SampleTrack("S1")) {
      assertTrue(track.isIncludedInProject());
      track.setIncludedInProject(false);
      assertFalse(track.isIncludedInProject());
    }
  }
}
