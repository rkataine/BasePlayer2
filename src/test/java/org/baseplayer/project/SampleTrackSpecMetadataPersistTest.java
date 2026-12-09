package org.baseplayer.project;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.Map;

import org.baseplayer.samples.Sample;
import org.baseplayer.samples.SampleTrack;
import org.baseplayer.services.SampleRegistry;
import org.baseplayer.services.ServiceRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javafx.application.Platform;

class SampleTrackSpecMetadataPersistTest {

  @BeforeAll
  static void initJavaFx() {
    try {
      Platform.startup(() -> {});
    } catch (IllegalStateException ignored) {
      // toolkit already started
    }
  }

  @BeforeEach
  void setUp() {
    clearRegistry();
    ProjectSessionState.get().resetDocument();
  }

  @AfterEach
  void tearDown() {
    clearRegistry();
    ProjectSessionState.get().resetDocument();
  }

  @Test
  void writeSampleTracksPersistsMetadataAndIncludeFlag() {
    SampleRegistry registry = ServiceRegistry.getInstance().getSampleRegistry();
    SampleTrack track = new SampleTrack(new Sample(Path.of("/tmp/meta-s1.bam")));
    track.setName("MetaS1");
    track.setIncludedInProject(false);
    track.setMetadata(Map.of("purity", 0.42, "ploidy", 1.9));

    registry.beginBatchTrackMutation();
    try {
      registry.getSampleTracks().setAll(track);
      registry.getSampleList().clear();
      registry.getSampleList().add("MetaS1");
    } finally {
      registry.endBatchTrackMutation();
    }

    SessionDocumentSync.writeSampleTracksFromRuntime(Path.of("/tmp/meta-test.bpj"));

    ProjectDocument.SampleTrackSpec spec =
        ProjectSessionState.get().getDocument().sampleTracks.get(0);
    assertEquals("MetaS1", spec.displayName);
    assertFalse(Boolean.TRUE.equals(spec.includedInProject));
    assertEquals(0.42, spec.metadata.get("purity"), 1e-9);
    assertEquals(1.9, spec.metadata.get("ploidy"), 1e-9);
  }

  @Test
  void sampleTrackSpecNullIncludeMeansIncluded() throws Exception {
    ProjectDocument.SampleTrackSpec spec = new ProjectDocument.SampleTrackSpec();
    try (SampleTrack track = new SampleTrack("Restored")) {
      track.setIncludedInProject(
          spec.includedInProject == null || Boolean.TRUE.equals(spec.includedInProject));
      track.setMetadata(spec.metadata);
      assertTrue(track.isIncludedInProject());
      assertTrue(track.getMetadata().isEmpty());
    }
  }

  private static void clearRegistry() {
    SampleRegistry registry = ServiceRegistry.getInstance().getSampleRegistry();
    registry.beginBatchTrackMutation();
    try {
      registry.getSampleTracks().clear();
      registry.getSampleList().clear();
    } finally {
      registry.endBatchTrackMutation();
    }
  }
}
