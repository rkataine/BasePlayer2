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
    List<AlleleCnInterval> intervals = mergeCollectedSites(chrom, byTrack, gapBp);
    logBuildSummary(chrom, processed, byTrack, intervals);
    return intervals;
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
          .add(new SiteHit(
              node.position,
              childClass,
              node.ref,
              node.alt,
              call != null ? call.gt : null));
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
      // Multi-allelic sites are separate VariantNodes at the same position; without
      // collapsing, HomAlt on one ALT + missing→AA on the sibling ALT ties to "?".
      List<SiteHit> collapsed = collapseSamePositionSites(sorted);
      mergeTrackSites(chromosome, trackIndex, collapsed, gapBp, out);
    }
    out.sort(Comparator
        .comparingInt(AlleleCnInterval::trackIndex)
        .thenComparing(AlleleCnInterval::chromosome)
        .thenComparingLong(AlleleCnInterval::start1Based)
        .thenComparingLong(AlleleCnInterval::end1Based));
    return out;
  }

  /**
   * One informative call per genomic position: HET &gt; HOM_BB &gt; HOM_AA.
   * Keeps the hit that supplies the winning class (prefer real GT over missing).
   */
  static List<SiteHit> collapseSamePositionSites(List<SiteHit> sortedByPosition) {
    if (sortedByPosition == null || sortedByPosition.isEmpty()) {
      return List.of();
    }
    List<SiteHit> out = new ArrayList<>(sortedByPosition.size());
    int i = 0;
    while (i < sortedByPosition.size()) {
      long pos = sortedByPosition.get(i).position();
      int j = i + 1;
      while (j < sortedByPosition.size() && sortedByPosition.get(j).position() == pos) {
        j++;
      }
      out.add(pickPositionHit(sortedByPosition, i, j));
      i = j;
    }
    return out;
  }

  private static SiteHit pickPositionHit(List<SiteHit> sites, int from, int to) {
    SiteHit het = null;
    SiteHit bb = null;
    SiteHit aa = null;
    for (int k = from; k < to; k++) {
      SiteHit hit = sites.get(k);
      ChildClass c = hit.childClass();
      if (c == ChildClass.HET) {
        if (het == null || hasObservedGt(hit)) {
          het = hit;
        }
      } else if (c == ChildClass.HOM_BB) {
        if (bb == null || hasObservedGt(hit)) {
          bb = hit;
        }
      } else if (aa == null || hasObservedGt(hit)) {
        aa = hit;
      }
    }
    if (het != null) {
      return het;
    }
    if (bb != null) {
      return bb;
    }
    return aa != null ? aa : sites.get(from);
  }

  private static boolean hasObservedGt(SiteHit hit) {
    return hit != null && hit.childGt() != null && !hit.childGt().isBlank();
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
      String genotype = representativeGenotype(sites, i, j);
      if (AlleleCnInterval.GT_UNKNOWN.equals(genotype)) {
        logUnknownGenotype(chromosome, trackIndex, start, end, sites, i, j);
      }
      out.add(new AlleleCnInterval(trackIndex, chromosome, start, end, genotype));
      if (j < sites.size() && sites.get(j).childClass == ChildClass.HET) {
        i = j + 1;
      } else {
        i = j;
      }
    }
  }

  /**
   * Majority AA vs BB over {@code [from, to)}. On a count tie, prefer the class with
   * more observed child GTs (missing→AA should not cancel a HomAlt BB). If still tied,
   * prefer BB (positive ALT evidence) over AA.
   */
  static String representativeGenotype(List<SiteHit> sites, int from, int to) {
    int aa = 0;
    int bb = 0;
    int aaObs = 0;
    int bbObs = 0;
    for (int k = from; k < to; k++) {
      SiteHit hit = sites.get(k);
      ChildClass c = hit.childClass;
      if (c == ChildClass.HOM_AA) {
        aa++;
        if (hasObservedGt(hit)) {
          aaObs++;
        }
      } else if (c == ChildClass.HOM_BB) {
        bb++;
        if (hasObservedGt(hit)) {
          bbObs++;
        }
      }
    }
    if (aa > bb) {
      return AlleleCnInterval.GT_AA;
    }
    if (bb > aa) {
      return AlleleCnInterval.GT_BB;
    }
    if (aa == 0 && bb == 0) {
      return AlleleCnInterval.GT_UNKNOWN;
    }
    // Count tie: observed GT beats missing→AA; then BB beats AA.
    if (aaObs > bbObs) {
      return AlleleCnInterval.GT_AA;
    }
    if (bbObs > aaObs) {
      return AlleleCnInterval.GT_BB;
    }
    return AlleleCnInterval.GT_BB;
  }

  /** Always-on summary so Calculate is visible even when no {@code ?} ties occur. */
  private static void logBuildSummary(
      String chromosome,
      int nodesScanned,
      Map<Integer, List<SiteHit>> byTrack,
      List<AlleleCnInterval> intervals) {
    int aa = 0;
    int bb = 0;
    int unknown = 0;
    if (intervals != null) {
      for (AlleleCnInterval iv : intervals) {
        if (iv == null) {
          continue;
        }
        if (AlleleCnInterval.GT_AA.equals(iv.genotype())) {
          aa++;
        } else if (AlleleCnInterval.GT_BB.equals(iv.genotype())) {
          bb++;
        } else {
          unknown++;
        }
      }
    }
    int childTracks = byTrack != null ? byTrack.size() : 0;
    int siteHits = 0;
    if (byTrack != null) {
      for (List<SiteHit> sites : byTrack.values()) {
        if (sites != null) {
          siteHits += sites.size();
        }
      }
    }
    System.err.println(
        "[AlleleCN] build chrom=" + chromosome
            + " nodes=" + nodesScanned
            + " childTracks=" + childTracks
            + " siteHits=" + siteHits
            + " intervals=" + (intervals != null ? intervals.size() : 0)
            + " AA=" + aa
            + " BB=" + bb
            + " ?=" + unknown);
    System.err.flush();
  }

  /** Debug: sites that produced a {@code ?} representative genotype (AA/BB tie or empty). */
  private static void logUnknownGenotype(
      String chromosome,
      int trackIndex,
      long start,
      long end,
      List<SiteHit> sites,
      int from,
      int to) {
    int aa = 0;
    int bb = 0;
    int other = 0;
    StringBuilder sitesBuf = new StringBuilder();
    int limit = Math.min(to, from + 40);
    for (int k = from; k < limit; k++) {
      SiteHit hit = sites.get(k);
      ChildClass c = hit.childClass();
      if (c == ChildClass.HOM_AA) {
        aa++;
      } else if (c == ChildClass.HOM_BB) {
        bb++;
      } else {
        other++;
      }
      if (sitesBuf.length() > 0) {
        sitesBuf.append("; ");
      }
      sitesBuf.append(hit.position())
          .append(' ')
          .append(hit.ref() != null ? hit.ref() : ".")
          .append('>')
          .append(hit.alt() != null ? hit.alt() : ".")
          .append(" child=")
          .append(c)
          .append(" gt=")
          .append(hit.childGt() != null && !hit.childGt().isBlank() ? hit.childGt() : "missing");
    }
    // Finish AA/BB counts for sites beyond the print cap.
    for (int k = limit; k < to; k++) {
      ChildClass c = sites.get(k).childClass();
      if (c == ChildClass.HOM_AA) {
        aa++;
      } else if (c == ChildClass.HOM_BB) {
        bb++;
      } else {
        other++;
      }
    }
    if (to - from > 40) {
      sitesBuf.append("; … +").append(to - from - 40).append(" more");
    }
    String reason = (aa == 0 && bb == 0)
        ? "no HOM_AA/HOM_BB sites in span"
        : "AA/BB tie (aa=" + aa + " bb=" + bb + (other > 0 ? " other=" + other : "") + ")";
    System.err.println(
        "[AlleleCN] genotype=? chrom=" + chromosome
            + " trackIndex=" + trackIndex
            + " span=" + start + "-" + end
            + " reason=" + reason
            + " sites=[" + sitesBuf + "]");
    System.err.flush();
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

  /**
   * Package-visible so fused rebuild can stream sites without a second scan.
   * {@code ref}/{@code alt}/{@code childGt} are for {@code ?}-genotype debug logs.
   */
  record SiteHit(
      long position,
      ChildClass childClass,
      String ref,
      String alt,
      String childGt) {
    SiteHit(long position, ChildClass childClass) {
      this(position, childClass, null, null, null);
    }
  }
}
