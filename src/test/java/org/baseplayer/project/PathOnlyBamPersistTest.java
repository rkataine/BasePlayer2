package org.baseplayer.project;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;

import org.baseplayer.samples.Sample;
import org.baseplayer.samples.SampleTrack;
import org.baseplayer.services.SampleRegistry;
import org.baseplayer.services.ServiceRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javafx.application.Platform;

/**
 * Path-only BAM samples (never {@code ensureOpen}'d) must still round-trip into
 * the project document — otherwise reopen drops all alignments.
 */
class PathOnlyBamPersistTest {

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
  void writeSampleTracksPersistsUnopenedBamPath() {
    SampleRegistry registry = ServiceRegistry.getInstance().getSampleRegistry();
    Path bamPath = Path.of("/tmp/unopened-sample.bam").toAbsolutePath().normalize();
    Sample bam = new Sample(bamPath);
    assertEquals(Sample.DataType.BAM, bam.getDataType());
    // Never opened — no AlignmentFile handle.
    assertTrue(bam.getBamFile() == null);

    SampleTrack track = new SampleTrack(bam);
    track.setName("UnopenedBam");

    registry.beginBatchTrackMutation();
    try {
      registry.getSampleTracks().setAll(track);
      registry.getSampleList().clear();
      registry.getSampleList().add("UnopenedBam");
    } finally {
      registry.endBatchTrackMutation();
    }

    SessionDocumentSync.writeSampleTracksFromRuntime(Path.of("/tmp/bam-persist-test.bpj"));

    ProjectDocument.SampleTrackSpec spec =
        ProjectSessionState.get().getDocument().sampleTracks.get(0);
    assertEquals("UnopenedBam", spec.displayName);
    assertFalse(spec.samples.isEmpty(), "expected BAM sample entry, got empty");
    ProjectDocument.SampleFileSpec file = spec.samples.get(0);
    assertEquals("BAM", file.type);
    assertNotNull(file.path);
    assertTrue(file.path.contains("unopened-sample.bam"), file.path);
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
