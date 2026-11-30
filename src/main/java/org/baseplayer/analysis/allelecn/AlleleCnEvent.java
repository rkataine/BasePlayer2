package org.baseplayer.analysis.allelecn;

/**
 * Sole classifier for allele-specific copy-number events (Gain / Loss / LOH).
 * Independent of file format (ASCAT, FACETS, …).
 */
public enum AlleleCnEvent {
  NONE,
  GAIN,
  LOSS,
  LOH;

  /** Total CN at/above this counts as gain. */
  public static final double GAIN_TOTAL_CN = 2.5;
  /** Total CN at/below this counts as loss (when not LOH), e.g. homozygous deletion 0/0. */
  public static final double LOSS_TOTAL_CN = 1.5;
  /** Minor CN at/below this counts as lost (LOH when major remains). */
  public static final double LOH_EPSILON = 0.0;

  /**
   * Classify from minor/major allele copy numbers.
   * <ul>
   *   <li>LOH — minor lost and major remains (0/1, 0/2, …)</li>
   *   <li>Gain — total CN ≥ {@link #GAIN_TOTAL_CN}</li>
   *   <li>Loss — low total without LOH (e.g. homozygous deletion 0/0)</li>
   * </ul>
   */
  public static AlleleCnEvent fromAlleleCn(Double minor, Double major) {
    double mi = minor != null && Double.isFinite(minor) ? minor : Double.NaN;
    double ma = major != null && Double.isFinite(major) ? major : Double.NaN;
    if (!Double.isFinite(mi) && !Double.isFinite(ma)) {
      return NONE;
    }
    if (!Double.isFinite(mi)) {
      mi = 0.0;
    }
    if (!Double.isFinite(ma)) {
      ma = 0.0;
    }
    if (mi <= LOH_EPSILON && ma > LOH_EPSILON) {
      return LOH;
    }
    double total = mi + ma;
    if (total >= GAIN_TOTAL_CN) {
      return GAIN;
    }
    if (total <= LOSS_TOTAL_CN) {
      return LOSS;
    }
    return NONE;
  }

  public static AlleleCnEvent fromSegment(AlleleCnSegment segment) {
    if (segment == null) {
      return NONE;
    }
    return fromAlleleCn(segment.minorCn(), segment.majorCn());
  }

  /** RGB for swatches / row tint. */
  public int[] rgb() {
    return switch (this) {
      case GAIN -> new int[] {45, 95, 210};
      case LOSS -> new int[] {180, 90, 40};
      case LOH -> new int[] {210, 55, 55};
      case NONE -> new int[] {128, 128, 128};
    };
  }

  /** Short label for filter toggles (Gain / Loss / LOH). */
  public String filterLabel() {
    return switch (this) {
      case GAIN -> "Gain";
      case LOSS -> "Loss";
      case LOH -> "LOH";
      case NONE -> "—";
    };
  }

  /** Table / Dir column label. */
  public String label() {
    return switch (this) {
      case GAIN -> "↑ Gain";
      case LOSS -> "↓ Loss";
      case LOH -> "LOH";
      case NONE -> "—";
    };
  }
}
