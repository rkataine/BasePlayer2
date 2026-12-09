package org.baseplayer.io;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SampleFileNameVariantsTest {

  @TempDir
  Path temp;

  @Test
  void commonDelimitedPrefixStopsAtBoundary() {
    // Diverges after "..._somatic_" → boundary cut keeps "..._somatic".
    assertEquals(
        "ALE8_S18_ZKDN_L1_nodups_recal_somatic",
        SampleFileNameVariants.commonDelimitedPrefix(
            "ALE8_S18_ZKDN_L1_nodups_recal_somatic_PASS",
            "ALE8_S18_ZKDN_L1_nodups_recal_somatic_raw"));
    // BAM stem as prefix still yields the full meaningful VCF suffixes.
    assertTrue(SampleFileNameVariants.isDelimitedPrefix(
        "ALE8_S18_ZKDN_L1_nodups_recal_somatic_PASS",
        "ALE8_S18_ZKDN_L1_nodups_recal"));
  }

  @Test
  void labelForPrimaryAndSuffix() {
    assertEquals("primary", SampleFileNameVariants.labelFor(""));
    assertEquals("*_somatic_PASS", SampleFileNameVariants.labelFor("_somatic_PASS"));
  }

  @Test
  void isDelimitedPrefixRequiresBoundary() {
    assertTrue(SampleFileNameVariants.isDelimitedPrefix(
        "ALE8_S18_nodups_recal_hc", "ALE8_S18_nodups_recal"));
    assertFalse(SampleFileNameVariants.isDelimitedPrefix(
        "ALE8_S18_nodups_recal", "ALE8_S1"));
  }

  @Test
  void longestCommonDelimitedPrefixAcrossList() {
    assertEquals(
        "S1_nodups_recal",
        SampleFileNameVariants.longestCommonDelimitedPrefix(List.of(
            "S1_nodups_recal_somatic_PASS",
            "S1_nodups_recal_somatic_raw",
            "S1_nodups_recal_hc")));
  }

  @Test
  void cleanTrailingDelimiters() {
    assertEquals("U0001-T", SampleFileNameVariants.cleanTrailingDelimiters("U0001-T"));
    assertEquals(
        "1063_cnv_CRC-SW-U0001-T",
        SampleFileNameVariants.cleanTrailingDelimiters("1063_cnv_CRC-SW-U0001-T_-"));
  }

  @Test
  void partsForStemStripsSharedSuffixKeepsPrefix() {
    var parts = SampleFileNameVariants.partsForStem(
        "ALE8_S18_ZKDN_L1_nodups_recal_somatic_PASS", "_somatic_PASS");
    assertEquals("ALE8_S18_ZKDN_L1_nodups_recal", parts.sampleBase());
    assertEquals("_somatic_PASS", parts.sharedSuffix());
  }

  @Test
  void uppsalaPeersKeepFullStemAndAreNotSharedRoles() {
    List<String> stems = List.of(
        "1063_cnv_CRC-SW-U0001-T",
        "1063_cnv_CRC-SW-U0002-T",
        "1063_cnv_CRC-SW-U0005-TB",
        "1063_cnv_CRC-SW-U0006-TB");
    Map<String, SampleFileNameVariants.FileNameParts> parts =
        SampleFileNameVariants.analyzeKindCohort(stems, List.of());
    assertEquals("1063_cnv_CRC-SW-U0001-T", parts.get("1063_cnv_CRC-SW-U0001-T").sampleBase());
    assertEquals("", parts.get("1063_cnv_CRC-SW-U0001-T").sharedSuffix());
    assertEquals("1063_cnv_CRC-SW-U0005-TB", parts.get("1063_cnv_CRC-SW-U0005-TB").sampleBase());

    assertFalse(
        SampleFileNameVariants.isSharedRoleSet(
            List.of("-U0001-T", "-U0002-T", "-U0005-TB", "-U0006-TB"), false));
  }

  @Test
  void bamRelativeRemaindersAreSharedRolesEvenIfEachAppearsOnce() {
    String bam = "ALE8_S18_ZKDN_L1_nodups_recal";
    List<String> stems = List.of(
        bam + "_somatic_PASS",
        bam + "_somatic_raw",
        bam + "_hc");
    Map<String, SampleFileNameVariants.FileNameParts> parts =
        SampleFileNameVariants.analyzeKindCohort(stems, bam, List.of(bam));
    assertEquals(bam, parts.get(bam + "_somatic_PASS").sampleBase());
    assertEquals("_somatic_PASS", parts.get(bam + "_somatic_PASS").sharedSuffix());
    assertEquals("_hc", parts.get(bam + "_hc").sharedSuffix());
  }

  @Test
  void discoverMultiVariantsSkipsUppsalaStyleUniqueRemainders() throws IOException {
    Path dir = temp.resolve("uppsala_CNV");
    Files.createDirectories(dir);
    Files.writeString(dir.resolve("1063_cnv_CRC-SW-U0001-T.vcf.gz"), "vcf");
    Files.writeString(dir.resolve("1063_cnv_CRC-SW-U0002-T.vcf.gz"), "vcf");
    Files.writeString(dir.resolve("1063_cnv_CRC-SW-U0005-TB.vcf.gz"), "vcf");

    Map<File, List<File>> byDir = new LinkedHashMap<>();
    byDir.put(dir.toFile(), SampleDataManager.listSampleFiles(dir.toFile()));

    var variants = SampleFileNameVariants.discoverMultiVariants(byDir);
    assertFalse(variants.containsKey(SampleFileKind.VCF),
        "unique per-file remainders must not become dialog variants");
  }

  @Test
  void discoverMultiVariantsFindsBamRelativeVcfRoles() throws IOException {
    Path s18 = temp.resolve("ALE8_S18");
    Path hc = temp.resolve("hc");
    Files.createDirectories(s18);
    Files.createDirectories(hc);
    String stem = "ALE8_S18_ZKDN_L1_nodups_recal";
    Files.writeString(s18.resolve(stem + ".bam"), "bam");
    Files.writeString(s18.resolve(stem + "_somatic_PASS.vcf.gz"), "vcf");
    Files.writeString(s18.resolve(stem + "_somatic_raw.vcf.gz"), "vcf");
    Files.writeString(hc.resolve(stem + "_hc.vcf.gz"), "vcf");

    Map<File, List<File>> byDir = new LinkedHashMap<>();
    byDir.put(s18.toFile(), SampleDataManager.listSampleFiles(s18.toFile()));
    byDir.put(hc.toFile(), SampleDataManager.listSampleFiles(hc.toFile()));

    var variants = SampleFileNameVariants.discoverMultiVariants(byDir);
    assertTrue(variants.containsKey(SampleFileKind.VCF));
    var discs = variants.get(SampleFileKind.VCF).stream()
        .map(SampleFileNameVariants.VariantOption::discriminator)
        .toList();
    assertTrue(discs.contains("_somatic_PASS"));
    assertTrue(discs.contains("_somatic_raw"));
    assertTrue(discs.contains("_hc"));
  }
}
