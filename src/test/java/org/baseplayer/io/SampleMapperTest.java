package org.baseplayer.io;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;

import org.baseplayer.samples.Sample;
import org.baseplayer.samples.SampleTrack;
import org.baseplayer.services.SampleRegistry;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import javafx.application.Platform;

class SampleMapperTest {

  @BeforeAll
  static void initJavaFx() {
    try {
      Platform.startup(() -> {});
    } catch (IllegalStateException ignored) {
      // toolkit already started
    }
  }

  @Test
  void lateBamMergesOntoVcfTrackByStrongPrefix() {
    SampleRegistry registry = new SampleRegistry();
    registry.beginBatchTrackMutation();
    try {
      Sample vcf = new Sample(
          Path.of("/data/ALE8_S18_nodups_recal_somatic_PASS.vcf.gz"), Sample.DataType.VCF);
      vcf.setFileNameParts("ALE8_S18_nodups_recal", "_somatic_PASS");
      assertTrue(SampleMapper.attachSample(registry, vcf));
      assertEquals(1, registry.getSampleTracks().size());

      Sample bam = new Sample(Path.of("/data/ALE8_S18_nodups_recal.bam"));
      bam.setFileNameParts("ALE8_S18_nodups_recal", "");
      assertFalse(SampleMapper.attachSample(registry, bam));
      assertEquals(1, registry.getSampleTracks().size());
      SampleTrack track = registry.getSampleTracks().get(0);
      assertEquals(2, track.getSamples().size());
    } finally {
      registry.endBatchTrackMutation();
    }
  }

  @Test
  void shortAle8IdMergesOntoLongBamStemViaPrefix() {
    SampleRegistry registry = new SampleRegistry();
    registry.beginBatchTrackMutation();
    try {
      Sample bam = new Sample(Path.of("/data/ALE8_S18_nodups_recal.bam"));
      bam.setFileNameParts("ALE8_S18_nodups_recal", "");
      assertTrue(SampleMapper.attachSample(registry, bam));

      Sample vcf = new Sample(Path.of("/data/ALE8_S18_somatic_PASS.vcf.gz"), Sample.DataType.VCF);
      vcf.setFileNameParts("ALE8_S18", "_somatic_PASS");
      assertFalse(SampleMapper.attachSample(registry, vcf));
      assertEquals(1, registry.getSampleTracks().size());
      assertEquals(2, registry.getSampleTracks().get(0).getSamples().size());
    } finally {
      registry.endBatchTrackMutation();
    }
  }

  @Test
  void lateBamMergesOntoVcfViaOpenBaseContainmentMidStringId() {
    SampleRegistry registry = new SampleRegistry();
    registry.beginBatchTrackMutation();
    try {
      Sample vcf = new Sample(
          Path.of("/data/1063_cnv_CRC-SW-U0001-T.vcf.gz"), Sample.DataType.VCF);
      vcf.setFileNameParts("1063_cnv_CRC-SW-U0001-T", "");
      assertTrue(SampleMapper.attachSample(registry, vcf));

      Sample bam = new Sample(Path.of("/data/run1_CRC-SW-U0001-T_nodups.bam"));
      bam.setFileNameParts("run1_CRC-SW-U0001-T_nodups", "");
      assertFalse(SampleMapper.attachSample(registry, bam));
      assertEquals(1, registry.getSampleTracks().size());
      assertEquals(2, registry.getSampleTracks().get(0).getSamples().size());
    } finally {
      registry.endBatchTrackMutation();
    }
  }

  @Test
  void openBaseContainmentTieRefusesMerge() {
    SampleRegistry registry = new SampleRegistry();
    registry.beginBatchTrackMutation();
    try {
      Sample a = new Sample(Path.of("/data/studyA_CRC-SW-U0001-T.vcf.gz"), Sample.DataType.VCF);
      a.setFileNameParts("studyA_CRC-SW-U0001-T", "");
      Sample b = new Sample(Path.of("/data/studyB_CRC-SW-U0001-T.vcf.gz"), Sample.DataType.VCF);
      b.setFileNameParts("studyB_CRC-SW-U0001-T", "");
      assertTrue(SampleMapper.attachSample(registry, a));
      assertTrue(SampleMapper.attachSample(registry, b));
      assertEquals(2, registry.getSampleTracks().size());

      SampleTrack tied = SampleMapper.findUniqueOpenBaseContainment(
          registry, "run1_CRC-SW-U0001-T_nodups", null);
      assertNull(tied);

      Sample bam = new Sample(Path.of("/data/run1_CRC-SW-U0001-T_nodups.bam"));
      bam.setFileNameParts("run1_CRC-SW-U0001-T_nodups", "");
      assertTrue(SampleMapper.attachSample(registry, bam));
      assertEquals(3, registry.getSampleTracks().size());
    } finally {
      registry.endBatchTrackMutation();
    }
  }

  @Test
  void preferShorterTrackNameKeepsStudyPrefixedBase() {
    SampleRegistry registry = new SampleRegistry();
    registry.beginBatchTrackMutation();
    try {
      Sample vcf = new Sample(
          Path.of("/data/1063_cnv_CRC-SW-U0001-T.vcf.gz"), Sample.DataType.VCF);
      vcf.setFileNameParts("1063_cnv_CRC-SW-U0001-T", "");
      SampleMapper.attachSample(registry, vcf);
      SampleTrack track = registry.getSampleTracks().get(0);
      assertEquals("1063_cnv_CRC-SW-U0001-T", track.getDisplayName());

      // Raw contains would strip to U0001-T; delimiter-bounded prefix must not.
      SampleDataManager.preferShorterTrackName(track, "U0001-T");
      assertEquals("1063_cnv_CRC-SW-U0001-T", track.getDisplayName());
    } finally {
      registry.endBatchTrackMutation();
    }
  }

  @Test
  void preferShorterTrackNameAllowsDelimitedPrefix() {
    SampleRegistry registry = new SampleRegistry();
    registry.beginBatchTrackMutation();
    try {
      Sample bam = new Sample(Path.of("/data/ALE8_S18_nodups_recal.bam"));
      bam.setFileNameParts("ALE8_S18_nodups_recal", "");
      SampleMapper.attachSample(registry, bam);
      SampleTrack track = registry.getSampleTracks().get(0);

      SampleDataManager.preferShorterTrackName(track, "ALE8_S18");
      assertEquals("ALE8_S18", track.getDisplayName());
    } finally {
      registry.endBatchTrackMutation();
    }
  }

  @Test
  void uppsalaPeersDoNotMergeOnWeakLcp() {
    SampleRegistry registry = new SampleRegistry();
    registry.beginBatchTrackMutation();
    try {
      Sample a = new Sample(Path.of("/data/1063_cnv_CRC-SW-U0001-T.vcf.gz"), Sample.DataType.VCF);
      a.setFileNameParts("1063_cnv_CRC-SW-U0001-T", "");
      Sample b = new Sample(Path.of("/data/1063_cnv_CRC-SW-U0002-T.vcf.gz"), Sample.DataType.VCF);
      b.setFileNameParts("1063_cnv_CRC-SW-U0002-T", "");
      assertTrue(SampleMapper.attachSample(registry, a));
      assertTrue(SampleMapper.attachSample(registry, b));
      assertEquals(2, registry.getSampleTracks().size());
    } finally {
      registry.endBatchTrackMutation();
    }
  }

  @Test
  void remapAllMergesAfterRename() {
    SampleRegistry registry = new SampleRegistry();
    registry.beginBatchTrackMutation();
    try {
      Sample vcf = new Sample(Path.of("/data/ALE8_S18_somatic_PASS.vcf.gz"), Sample.DataType.VCF);
      vcf.setFileNameParts("ALE8_S18", "_somatic_PASS");
      SampleMapper.attachSample(registry, vcf);

      Sample bam = new Sample(Path.of("/data/other_name.bam"));
      bam.setFileNameParts("other_name", "");
      SampleMapper.attachSample(registry, bam);
      assertEquals(2, registry.getSampleTracks().size());

      // User renames BAM track / sample base to match VCF individual.
      SampleTrack bamTrack = registry.findTrackMatchingName("other_name");
      bam.setFileNameParts("ALE8_S18", "");
      bamTrack.setName("ALE8_S18");

      SampleMapper.RemapResult result = SampleMapper.remapAll(registry);
      assertTrue(result.merged() >= 1);
      assertEquals(1, registry.getSampleTracks().size());
      assertSame(registry.getSampleTracks().get(0), registry.findTrackMatchingName("ALE8_S18"));
    } finally {
      registry.endBatchTrackMutation();
    }
  }

  @Test
  void findTrackWithSkipTrackDoesNotMatchSelf() {
    SampleRegistry registry = new SampleRegistry();
    registry.beginBatchTrackMutation();
    try {
      Sample bam = new Sample(Path.of("/data/orphan_only.bam"));
      bam.setFileNameParts("orphan_only", "");
      SampleMapper.attachSample(registry, bam);
      SampleTrack only = registry.getSampleTracks().get(0);
      assertNotNull(SampleMapper.findTrack(registry, "orphan_only", null));
      assertNull(SampleMapper.findTrack(registry, "orphan_only", null, only));
    } finally {
      registry.endBatchTrackMutation();
    }
  }

  @Test
  void remapMovesOrphanBamOntoRenamedVcfTrack() {
    SampleRegistry registry = new SampleRegistry();
    registry.beginBatchTrackMutation();
    try {
      Sample vcf = new Sample(Path.of("/data/short_id_somatic.vcf.gz"), Sample.DataType.VCF);
      vcf.setFileNameParts("unrelated_vcf_name", "");
      SampleMapper.attachSample(registry, vcf);

      Sample bam = new Sample(Path.of("/data/orphan_bam_file.bam"));
      bam.setFileNameParts("orphan_bam_file", "");
      SampleMapper.attachSample(registry, bam);
      assertEquals(2, registry.getSampleTracks().size());

      SampleTrack vcfTrack = registry.findTrackMatchingName("unrelated_vcf_name");
      assertNotNull(vcfTrack);
      vcf.setFileNameParts("shared_individual_id", "");
      vcfTrack.setName("shared_individual_id");
      bam.setFileNameParts("shared_individual_id", "");

      SampleMapper.RemapResult result = SampleMapper.remapAll(registry);
      assertTrue(result.merged() >= 1);
      assertEquals(1, registry.getSampleTracks().size());
    } finally {
      registry.endBatchTrackMutation();
    }
  }

  @Test
  void containsDelimitedRequiresBoundaries() {
    assertTrue(SampleMapper.containsDelimited("run1_crc-sw-u0001-t_nodups", "crc-sw-u0001-t"));
    assertFalse(SampleMapper.containsDelimited("run1_crc-sw-u0001-tx_nodups", "crc-sw-u0001-t"));
    assertTrue(SampleMapper.delimitedSuffixContainedIn(
        "run1_crc-sw-u0001-t_nodups", "1063_cnv_crc-sw-u0001-t"));
  }
}
