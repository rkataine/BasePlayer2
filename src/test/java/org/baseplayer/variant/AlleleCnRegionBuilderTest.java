package org.baseplayer.variant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.baseplayer.analysis.allelecn.AlleleCnInterval;
import org.baseplayer.variant.AlleleCnRegionBuilder.ChildClass;
import org.baseplayer.variant.AlleleCnRegionBuilder.SiteHit;
import org.junit.jupiter.api.Test;

class AlleleCnRegionBuilderTest {

  @Test
  void mergesAcrossAlleleFlipsWithMajorityGenotype() {
    Map<Integer, List<SiteHit>> byTrack = new HashMap<>();
    List<SiteHit> sites = new ArrayList<>();
    sites.add(new SiteHit(100, ChildClass.HOM_AA));
    sites.add(new SiteHit(200, ChildClass.HOM_BB));
    sites.add(new SiteHit(300, ChildClass.HOM_BB));
    sites.add(new SiteHit(400, ChildClass.HOM_BB));
    byTrack.put(1, sites);

    List<AlleleCnInterval> out = AlleleCnRegionBuilder.mergeCollectedSites("1", byTrack, 100_000);
    assertEquals(1, out.size());
    assertEquals(100, out.get(0).start1Based());
    assertEquals(400, out.get(0).end1Based());
    assertEquals(AlleleCnInterval.GT_BB, out.get(0).genotype());
  }

  @Test
  void majorityAaWhenHomRefDominates() {
    Map<Integer, List<SiteHit>> byTrack = new HashMap<>();
    List<SiteHit> sites = new ArrayList<>();
    sites.add(new SiteHit(10, ChildClass.HOM_AA));
    sites.add(new SiteHit(20, ChildClass.HOM_AA));
    sites.add(new SiteHit(30, ChildClass.HOM_BB));
    byTrack.put(0, sites);

    List<AlleleCnInterval> out = AlleleCnRegionBuilder.mergeCollectedSites("1", byTrack, 1000);
    assertEquals(1, out.size());
    assertEquals(AlleleCnInterval.GT_AA, out.get(0).genotype());
  }

  @Test
  void missingSitesCountAsAa() {
    Map<Integer, List<SiteHit>> missingOnly = new HashMap<>();
    missingOnly.put(0, List.of(
        new SiteHit(10, ChildClass.HOM_AA),
        new SiteHit(20, ChildClass.HOM_AA)));
    assertEquals(
        AlleleCnInterval.GT_AA,
        AlleleCnRegionBuilder.mergeCollectedSites("1", missingOnly, 1000).get(0).genotype());
  }

  @Test
  void countTiePrefersBbOverAa() {
    Map<Integer, List<SiteHit>> tie = new HashMap<>();
    tie.put(0, List.of(
        new SiteHit(10, ChildClass.HOM_AA),
        new SiteHit(20, ChildClass.HOM_BB)));
    assertEquals(
        AlleleCnInterval.GT_BB,
        AlleleCnRegionBuilder.mergeCollectedSites("1", tie, 1000).get(0).genotype());
  }

  @Test
  void countTiePrefersObservedGtOverMissingAa() {
    // Same pattern as remaining chrom-III ?: HomAlt BB vs missing→AA at another POS.
    Map<Integer, List<SiteHit>> byTrack = new HashMap<>();
    byTrack.put(0, List.of(
        new SiteHit(98984, ChildClass.HOM_BB, "T", "TTTTTC", "TTTTTC/TTTTTC"),
        new SiteHit(104997, ChildClass.HOM_AA, "G", "GA", null)));
    assertEquals(
        AlleleCnInterval.GT_BB,
        AlleleCnRegionBuilder.mergeCollectedSites("III", byTrack, 100_000).get(0).genotype());
  }

  @Test
  void multiAllelicSamePositionDoesNotFakeTie() {
    // Same POS, two ALT nodes: child HomAlt on one allele, missing on the other.
    Map<Integer, List<SiteHit>> byTrack = new HashMap<>();
    byTrack.put(0, List.of(
        new SiteHit(179768, ChildClass.HOM_BB, "G", "GT", "GT/GT"),
        new SiteHit(179768, ChildClass.HOM_AA, "G", "GTT", null)));
    List<AlleleCnInterval> out =
        AlleleCnRegionBuilder.mergeCollectedSites("III", byTrack, 1000);
    assertEquals(1, out.size());
    assertEquals(AlleleCnInterval.GT_BB, out.get(0).genotype());
    assertEquals(179768, out.get(0).start1Based());
    assertEquals(179768, out.get(0).end1Based());
  }

  @Test
  void collapseSamePositionPrefersHetThenBb() {
    List<SiteHit> collapsed = AlleleCnRegionBuilder.collapseSamePositionSites(List.of(
        new SiteHit(10, ChildClass.HOM_AA, "A", "C", null),
        new SiteHit(10, ChildClass.HOM_BB, "A", "G", "G/G"),
        new SiteHit(20, ChildClass.HET, "T", "A", "0/1"),
        new SiteHit(20, ChildClass.HOM_BB, "T", "C", "C/C")));
    assertEquals(2, collapsed.size());
    assertEquals(ChildClass.HOM_BB, collapsed.get(0).childClass());
    assertEquals(ChildClass.HET, collapsed.get(1).childClass());
  }

  @Test
  void breaksOnHetAndGap() {
    Map<Integer, List<SiteHit>> byTrack = new HashMap<>();
    List<SiteHit> sites = new ArrayList<>();
    sites.add(new SiteHit(100, ChildClass.HOM_BB));
    sites.add(new SiteHit(150, ChildClass.HET));
    sites.add(new SiteHit(200, ChildClass.HOM_BB));
    sites.add(new SiteHit(500_000, ChildClass.HOM_AA));
    byTrack.put(0, sites);

    List<AlleleCnInterval> out = AlleleCnRegionBuilder.mergeCollectedSites("2", byTrack, 100_000);
    assertEquals(3, out.size());
    assertEquals(100, out.get(0).start1Based());
    assertEquals(AlleleCnInterval.GT_BB, out.get(0).genotype());
    assertEquals(200, out.get(1).start1Based());
    assertEquals(AlleleCnInterval.GT_BB, out.get(1).genotype());
    assertEquals(500_000, out.get(2).start1Based());
    assertEquals(AlleleCnInterval.GT_AA, out.get(2).genotype());
  }

  @Test
  void emptyInputReturnsEmpty() {
    assertTrue(AlleleCnRegionBuilder.mergeCollectedSites("1", Map.of(), 100).isEmpty());
    assertTrue(AlleleCnRegionBuilder.mergeCollectedSites("1", null, 100).isEmpty());
  }
}
