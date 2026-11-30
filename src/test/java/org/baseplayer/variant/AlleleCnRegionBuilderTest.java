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
  void tieYieldsUnknown() {
    Map<Integer, List<SiteHit>> tie = new HashMap<>();
    tie.put(0, List.of(
        new SiteHit(10, ChildClass.HOM_AA),
        new SiteHit(20, ChildClass.HOM_BB)));
    assertEquals(
        AlleleCnInterval.GT_UNKNOWN,
        AlleleCnRegionBuilder.mergeCollectedSites("1", tie, 1000).get(0).genotype());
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
