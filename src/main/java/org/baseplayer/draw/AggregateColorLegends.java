package org.baseplayer.draw;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import javafx.scene.canvas.GraphicsContext;

/**
 * Single owner for interactive sample-aggregate color legends across file types
 * (VCF, methylation, allele-CN, mapped VALUE). Callers collect {@link Section}s
 * for what is actually in view, then {@link #draw} lays them out without overlap.
 */
public final class AggregateColorLegends {

  /** File-type family for a legend section (select-all routing). */
  public enum Kind {
    VCF,
    METHYL,
    ALLELE_CN,
    VALUE
  }

  /**
   * Distinct select-all id per {@link Kind} so stacked "All" checkboxes do not
   * share {@link CanvasColorLegend#SELECT_ALL}.
   */
  public record SectionSelectAll(Kind kind) {
    public SectionSelectAll {
      Objects.requireNonNull(kind, "kind");
    }
  }

  /** One filetype's swatches for a paint pass. */
  public record Section(Kind kind, String allLabel, List<CanvasColorLegend.Item> items) {
    public Section {
      Objects.requireNonNull(kind, "kind");
      items = items == null ? List.of() : List.copyOf(items);
    }

    public boolean isEmpty() {
      return items.isEmpty();
    }
  }

  private static final double SECTION_GAP = 2;

  private final CanvasColorLegend legend = new CanvasColorLegend();
  private final SectionSelectAll vcfAll = new SectionSelectAll(Kind.VCF);
  private final SectionSelectAll methylAll = new SectionSelectAll(Kind.METHYL);
  private final SectionSelectAll alleleCnAll = new SectionSelectAll(Kind.ALLELE_CN);
  private final SectionSelectAll valueAll = new SectionSelectAll(Kind.VALUE);

  public void clear() {
    legend.clear();
  }

  public Object hitTest(double x, double y) {
    return legend.hitTest(x, y);
  }

  public boolean isOver(double x, double y) {
    return legend.isOver(x, y);
  }

  public static boolean isSelectAll(Object id) {
    return id instanceof SectionSelectAll || CanvasColorLegend.isSelectAll(id);
  }

  public static Kind selectAllKind(Object id) {
    if (id instanceof SectionSelectAll ssa) {
      return ssa.kind();
    }
    return null;
  }

  /**
   * Draw all non-empty sections stacked top-to-bottom (each may wrap internally).
   * Rebuilds hit boxes for this paint.
   */
  public void draw(
      GraphicsContext gc,
      List<Section> sections,
      double startX,
      double startY,
      double maxRight,
      double maxBottom) {
    legend.clear();
    if (gc == null || sections == null || sections.isEmpty()) {
      return;
    }
    double y = startY;
    boolean first = true;
    for (Section section : sections) {
      if (section == null || section.isEmpty()) {
        continue;
      }
      if (!first) {
        y += SECTION_GAP;
      }
      if (y + 10 > maxBottom) {
        break;
      }
      double nextY = legend.draw(
          gc,
          section.items(),
          startX,
          y,
          maxRight,
          maxBottom,
          section.allLabel(),
          selectAllId(section.kind()),
          false);
      if (nextY <= y) {
        break;
      }
      y = nextY;
      first = false;
    }
  }

  /** Stable select-all ids (one per kind) for hit routing. */
  public Object selectAllId(Kind kind) {
    return switch (kind) {
      case VCF -> vcfAll;
      case METHYL -> methylAll;
      case ALLELE_CN -> alleleCnAll;
      case VALUE -> valueAll;
    };
  }

  /** Convenience builder that drops empty item lists. */
  public static Section section(Kind kind, String allLabel, List<CanvasColorLegend.Item> items) {
    if (items == null || items.isEmpty()) {
      return null;
    }
    List<CanvasColorLegend.Item> cleaned = new ArrayList<>(items.size());
    for (CanvasColorLegend.Item item : items) {
      if (item != null && item.id() != null) {
        cleaned.add(item);
      }
    }
    if (cleaned.isEmpty()) {
      return null;
    }
    return new Section(kind, allLabel, cleaned);
  }
}
