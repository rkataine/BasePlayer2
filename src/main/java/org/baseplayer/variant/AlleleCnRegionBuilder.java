package org.baseplayer.variant;

import org.baseplayer.analysis.allelecn.AlleleCnInterval;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Builds allele-CN intervals from the parental/marker heterozygous marker grid.
 *
 * <p>Informative sites are positions where a Parental/Marker cohort is heterozygous.
 * At each such site the Child is scored {@code AA} (HomRef or missing marker call),
 * {@code BB} (HomAlt), or heterozygous. Missing child genotype at a parental-het site
 * means the marker ALT is absent → AA. Consecutive homozygous sites merge across
 * REF- vs ALT-retained flips; spans break on retained het or a gap larger than the
 * threshold. Each emitted interval carries one representative genotype (majority AA
 * vs BB). Output is {@link AlleleCnInterval} records — not {@link VariantNode}s.
 */
public final class AlleleCnRegionBuilder {

  /** Default merge gap when comparison window is unset. */
  public static final int DEFAULT_GAP_BP = 100_000;

  private AlleleCnRegionBuilder() {}

  /**
   * Walk {@code listHead} and emit allele-CN intervals for {@code chromosome}, restricted to
   * the given heterozygous / homozygous track index sets.
   */
  public static List<AlleleCnInterval> buildIntervals(
      String chromosome,
      VariantNode listHead,
      VariantFilter filter,
      Set<Integer> hetTracks,
      Set<Integer> homTracks,
      int gapBp,
      ComparisonProgress progress) {
    if (listHead == null
        || hetTracks == null
        || homTracks == null
        || hetTracks.isEmpty()
        || homTracks.isEmpty()) {
      return List.of();
    }
    String chrom = chromosome != null ? chromosome : "";
    Map<Integer, List<SiteHit>> byTrack = new HashMap<>();
    int processed = 0;
    for (VariantNode node = listHead; node != null; node = node.next) {
      processed++;
      if ((processed & 0x3FF) == 0) {
        if (Thread.currentThread().isInterrupted()) {
          return List.of();
        }
        if (progress != null) {
          progress.reportNodes(processed);
        }
      }
      collectInformativeSite(node, filter, hetTracks, homTracks, byTrack);
    }
    if (progress != null) {
      progress.reportNodes(processed);
    }
    return mergeCollectedSites(chrom, byTrack, gapBp);
  }

  /**
   * Convenience: use het/hom roles and gap from {@code filter}. Empty when not in allele-CN mode.
   */
  public static List<AlleleCnInterval> buildIntervals(
      String chromosome,
      VariantNode listHead,
      VariantFilter filter,
      ComparisonProgress progress) {
    if (filter == null || !filter.isAlleleCnMode() || listHead == null) {
      return List.of();
    }
    return buildIntervals(
        chromosome,
        listHead,
        filter,
        filter.getAlleleCnHetTrackIndices(),
        filter.getAlleleCnHomTrackIndices(),
        filter.alleleCnGapBp(),
        progress);
  }

  /** Record one site into {@code byTrack} when parental/marker het is present. */
  public static void collectInformativeSite(
      VariantNode node,
      VariantFilter filter,
      Set<Integer> hetTracks,
      Set<Integer> homTracks,
      Map<Integer, List<SiteHit>> byTrack) {
    if (node == null || byTrack == null || hetTracks == null || homTracks == null) {
      return;
    }
    if (VariantTypeVisuals.isSpanningCall(node.type)) {
      return;
    }
    if (!hasParentalMarkerHet(node, hetTracks, filter)) {
      return;
    }
    for (Integer trackIndex : homTracks) {
      if (trackIndex == null || trackIndex < 0) {
        continue;
      }
      VariantNode.SampleCall call = node.getSampleCall(trackIndex);
      ChildClass childClass = classifyChild(node, call);
      byTrack.computeIfAbsent(trackIndex, k -> new ArrayList<>())
          .add(new SiteHit(node.position, childClass));
    }
  }

  static List<AlleleCnInterval> mergeCollectedSites(
      String chromosome, Map<Integer, List<SiteHit>> byTrack, int gapBp) {
    if (byTrack == null || byTrack.isEmpty()) {
      return List.of();
    }
    List<AlleleCnInterval> out = new ArrayList<>();
    for (Map.Entry<Integer, List<SiteHit>> entry : byTrack.entrySet()) {
      Integer trackIndex = entry.getKey();
      List<SiteHit> sites = entry.getValue();
      if (trackIndex == null || sites == null || sites.isEmpty()) {
        continue;
      }
      List<SiteHit> sorted = new ArrayList<>(sites);
      sorted.sort(Comparator.comparingLong(s -> s.position));
      mergeTrackSites(chromosome, trackIndex, sorted, gapBp, out);
    }
    out.sort(Comparator
        .comparingInt(AlleleCnInterval::trackIndex)
        .thenComparing(AlleleCnInterval::chromosome)
        .thenComparingLong(AlleleCnInterval::start1Based)
        .thenComparingLong(AlleleCnInterval::end1Based));
    return out;
  }

  private static void mergeTrackSites(
      String chromosome,
      int trackIndex,
      List<SiteHit> sites,
      int gapBp,
      List<AlleleCnInterval> out) {
    int i = 0;
    while (i < sites.size()) {
      SiteHit first = sites.get(i);
      if (!first.childClass.isHomozygous()) {
        i++;
        continue;
      }
      long start = first.position;
      long end = first.position;
      int j = i + 1;
      while (j < sites.size()) {
        SiteHit next = sites.get(j);
        if (next.childClass == ChildClass.HET) {
          break;
        }
        if (next.position - end > gapBp) {
          break;
        }
        end = next.position;
        j++;
      }
      out.add(new AlleleCnInterval(
          trackIndex, chromosome, start, end, representativeGenotype(sites, i, j)));
      if (j < sites.size() && sites.get(j).childClass == ChildClass.HET) {
        i = j + 1;
      } else {
        i = j;
      }
    }
  }

  /** Majority AA vs BB over {@code [from, to)}. */
  static String representativeGenotype(List<SiteHit> sites, int from, int to) {
    int aa = 0;
    int bb = 0;
    for (int k = from; k < to; k++) {
      ChildClass c = sites.get(k).childClass;
      if (c == ChildClass.HOM_AA) {
        aa++;
      } else if (c == ChildClass.HOM_BB) {
        bb++;
      }
    }
    if (aa > bb) {
      return AlleleCnInterval.GT_AA;
    }
    if (bb > aa) {
      return AlleleCnInterval.GT_BB;
    }
    // Empty span or exact tie — should be rare after missing→AA.
    return AlleleCnInterval.GT_UNKNOWN;
  }

  private static boolean hasParentalMarkerHet(
      VariantNode node, Set<Integer> hetTracks, VariantFilter filter) {
    for (Integer trackIndex : hetTracks) {
      if (trackIndex == null || trackIndex < 0) {
        continue;
      }
      VariantNode.SampleCall call = node.getSampleCall(trackIndex);
      if (call == null) {
        continue;
      }
      if (filter != null && !filter.passesSampleThresholds(node, call)) {
        continue;
      }
      if (node.isHeterozygous(call)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Missing / HomRef / unusable → AA (marker ALT absent); HomAlt → BB; Het → break.
   */
  private static ChildClass classifyChild(VariantNode node, VariantNode.SampleCall call) {
    if (call == null) {
      return ChildClass.HOM_AA;
    }
    if (node.isHeterozygous(call)) {
      return ChildClass.HET;
    }
    if (node.isHomozygousAlt(call)) {
      return ChildClass.HOM_BB;
    }
    // HomRef and unusable GT: marker not called as ALT → AA.
    return ChildClass.HOM_AA;
  }

  /** Package-visible for unit tests of merge behavior. */
  enum ChildClass {
    HOM_AA,
    HOM_BB,
    HET;

    boolean isHomozygous() {
      return this != HET;
    }
  }

  /** Package-visible so fused rebuild can stream sites without a second scan. */
  record SiteHit(long position, ChildClass childClass) {}
}
