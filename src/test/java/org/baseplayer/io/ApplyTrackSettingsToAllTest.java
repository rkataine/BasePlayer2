package org.baseplayer.io;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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

class ApplyTrackSettingsToAllTest {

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
  }

  @AfterEach
  void tearDown() {
    clearRegistry();
  }

  @Test
  void applyVcfVisibilityFallsBackWhenBamStemRolesDiverge() {
    // Source has BAM → role VCF|_somatic_pass
    SampleTrack source = new SampleTrack(new Sample(Path.of("/data/S1_nodups_recal.bam")));
    Sample sourceVcf = new Sample(
        Path.of("/data/S1_nodups_recal_somatic_PASS.vcf.gz"), Sample.DataType.VCF);
    sourceVcf.visible = false;
    source.addSample(sourceVcf);

    // Target without BAM → role uses display-name strip, not BAM stem
    SampleTrack target = new SampleTrack("S2");
    Sample targetVcf = new Sample(
        Path.of("/data/S2_nodups_recal_somatic_PASS.vcf.gz"), Sample.DataType.VCF);
    targetVcf.visible = true;
    target.addSample(targetVcf);

    assertNotEquals(
        SampleDataManager.sampleFileRoleKey(sourceVcf, source),
        SampleDataManager.sampleFileRoleKey(targetVcf, target));

    SampleRegistry registry = ServiceRegistry.getInstance().getSampleRegistry();
    registry.beginBatchTrackMutation();
    try {
      registry.getSampleTracks().setAll(source, target);
      registry.getSampleList().clear();
      registry.getSampleList().add("S1");
      registry.getSampleList().add("S2");
    } finally {
      registry.endBatchTrackMutation();
    }

    SampleDataManager.applyTrackSettingsToAll(source);

    assertFalse(targetVcf.visible, "VCF visibility should copy even when role keys diverge");
    assertTrue(sourceVcf.visible == false);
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
