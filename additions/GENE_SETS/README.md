# GENE_SETS addition pack

Optional BasePlayer content: pathway and protein-complex membership for gene symbols.

## Install

1. Place this folder at `additions/GENE_SETS/` next to the BasePlayer working directory
   (same level as `additions/COSMIC_CANCER_CENSUS/`).
2. Restart BasePlayer (or reload genome annotation). Membership appears in:
   - Variant details (Pathways / complexes section)
   - Mutation-list search (set names)
   - Pattern / comparison heatmaps (shared-set highlight)

## Rebuild

```bash
python3 scripts/build_gene_sets_pack.py
```

See `ATTRIBUTION.md` for upstream licenses and counts.
