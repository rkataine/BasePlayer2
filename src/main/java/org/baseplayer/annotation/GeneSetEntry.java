package org.baseplayer.annotation;

import java.util.List;

/**
 * One pathway or protein-complex gene set from the optional {@code additions/GENE_SETS} pack.
 *
 * @param id      stable identifier (e.g. Reactome {@code R-HSA-…} or Complex Portal {@code CPX-…})
 * @param name    display name
 * @param type    {@code pathway} or {@code complex}
 * @param source  upstream database label (e.g. {@code Reactome}, {@code ComplexPortal})
 * @param genes   gene symbols in the set (sorted, unique)
 */
public record GeneSetEntry(
    String id,
    String name,
    String type,
    String source,
    List<String> genes) {

  public boolean isComplex() {
    return "complex".equalsIgnoreCase(type);
  }

  public boolean isPathway() {
    return "pathway".equalsIgnoreCase(type);
  }

  public int size() {
    return genes != null ? genes.size() : 0;
  }
}
