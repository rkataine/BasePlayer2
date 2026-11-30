package org.baseplayer.analysis.allelecn;

/**
 * Copy-neutral allele-CN span for one child track (emitted as allele-CN nMinor=0 / nMajor=2).
 * {@code genotype} is a representative label {@code AA} / {@code BB} / {@code ?} for the span.
 */
public record AlleleCnInterval(
    int trackIndex,
    String chromosome,
    long start1Based,
    long end1Based,
    String genotype) {

  public static final String GT_AA = "AA";
  public static final String GT_BB = "BB";
  public static final String GT_UNKNOWN = "?";

  public AlleleCnInterval {
    if (chromosome == null || chromosome.isBlank()) {
      throw new IllegalArgumentException("chromosome required");
    }
    if (end1Based < start1Based) {
      throw new IllegalArgumentException("end < start");
    }
    genotype = normalizeGenotype(genotype);
  }

  public static String normalizeGenotype(String raw) {
    if (raw == null || raw.isBlank()) {
      return GT_UNKNOWN;
    }
    String t = raw.trim();
    if (GT_AA.equalsIgnoreCase(t)) {
      return GT_AA;
    }
    if (GT_BB.equalsIgnoreCase(t)) {
      return GT_BB;
    }
    return GT_UNKNOWN;
  }
}
