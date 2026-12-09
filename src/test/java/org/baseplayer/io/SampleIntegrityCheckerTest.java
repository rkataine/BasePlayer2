package org.baseplayer.io;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;

import org.baseplayer.io.SampleIntegrityChecker.IntegrityReport;
import org.baseplayer.io.SampleIntegrityChecker.Issue;
import org.baseplayer.samples.Sample;
import org.baseplayer.samples.SampleTrack;
import org.junit.jupiter.api.Test;

class SampleIntegrityCheckerTest {

  @Test
  void emptyListIsClean() {
    IntegrityReport report = SampleIntegrityChecker.check(List.of());
    assertTrue(report.isClean());
    assertEquals(0, report.trackCount());
  }

  @Test
  void reportsMissingRawVcfVariant() {
    SampleTrack a = track("S1",
        bam("S1_nodups_recal.bam"),
        vcf("S1_nodups_recal_somatic_PASS.vcf.gz"),
        vcf("S1_nodups_recal_somatic_raw.vcf.gz"));
    SampleTrack b = track("S2",
        bam("S2_nodups_recal.bam"),
        vcf("S2_nodups_recal_somatic_PASS.vcf.gz"),
        vcf("S2_nodups_recal_somatic_raw.vcf.gz"));
    SampleTrack c = track("S3",
        bam("S3_nodups_recal.bam"),
        vcf("S3_nodups_recal_somatic_PASS.vcf.gz"));

    IntegrityReport report = SampleIntegrityChecker.check(List.of(a, b, c));

    assertFalse(report.isClean());
    assertEquals(1, report.tracksWithIssues());
    assertTrue(hasIssue(report, "S3", "Missing VCF *_somatic_raw"),
        () -> "issues=" + report.issues());
  }

  @Test
  void minorityBigWigNotRequired() {
    SampleTrack a = track("S1", bam("S1.bam"), vcf("S1.vcf.gz"));
    SampleTrack b = track("S2", bam("S2.bam"), vcf("S2.vcf.gz"));
    SampleTrack c = track("S3",
        bam("S3.bam"),
        vcf("S3.vcf.gz"),
        bigwig("S3.bw"));

    IntegrityReport report = SampleIntegrityChecker.check(List.of(a, b, c));

    assertTrue(report.issues().stream().noneMatch(i -> i.detail().contains("BigWig")),
        () -> "issues=" + report.issues());
  }

  @Test
  void reportsMissingMetadataField() {
    SampleTrack a = track("S1", bam("S1.bam"));
    a.setMetadataValue("purity", 0.7);
    SampleTrack b = track("S2", bam("S2.bam"));
    b.setMetadataValue("purity", 0.8);
    SampleTrack c = track("S3", bam("S3.bam"));

    IntegrityReport report = SampleIntegrityChecker.check(List.of(a, b, c));

    assertTrue(hasIssue(report, "S3", "Missing metadata: purity"),
        () -> "issues=" + report.issues());
  }

  @Test
  void consistentTracksAreClean() {
    SampleTrack a = track("S1",
        bam("S1.bam"),
        vcf("S1_somatic_PASS.vcf.gz"),
        vcf("S1_somatic_raw.vcf.gz"));
    a.setMetadataValue("purity", 0.5);
    SampleTrack b = track("S2",
        bam("S2.bam"),
        vcf("S2_somatic_PASS.vcf.gz"),
        vcf("S2_somatic_raw.vcf.gz"));
    b.setMetadataValue("purity", 0.6);

    IntegrityReport report = SampleIntegrityChecker.check(List.of(a, b));
    assertTrue(report.isClean(), () -> "issues=" + report.issues());
  }

  private static boolean hasIssue(IntegrityReport report, String sample, String detail) {
    for (Issue issue : report.issues()) {
      if (sample.equals(issue.sampleName()) && detail.equals(issue.detail())) {
        return true;
      }
    }
    return false;
  }

  private static SampleTrack track(String name, Sample... samples) {
    SampleTrack track = new SampleTrack(name);
    for (Sample sample : samples) {
      track.addSample(sample);
    }
    return track;
  }

  private static Sample bam(String fileName) {
    return new Sample(Path.of("/tmp/" + fileName));
  }

  private static Sample vcf(String fileName) {
    return new Sample(Path.of("/tmp/" + fileName), Sample.DataType.VCF);
  }

  private static Sample bigwig(String fileName) {
    // Path extension drives SampleFileKind; no need to open a real BigWig.
    return new Sample(Path.of("/tmp/" + fileName));
  }
}
