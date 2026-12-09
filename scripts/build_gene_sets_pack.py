#!/usr/bin/env python3
"""Build additions/GENE_SETS pack from Reactome GMT + Complex Portal.

Downloads (or reuses --cache-dir) public sources, maps Complex Portal UniProt
accessions to HGNC gene symbols via UniProt reviewed human entries, and writes:

  additions/GENE_SETS/gene_sets.tsv.gz
  additions/GENE_SETS/ATTRIBUTION.md
  additions/GENE_SETS/README.md

Usage:
  python3 scripts/build_gene_sets_pack.py [--cache-dir DIR] [--out-dir DIR]
"""

from __future__ import annotations

import argparse
import gzip
import io
import sys
import urllib.request
import zipfile
from datetime import date
from pathlib import Path

REACTOME_GMT_ZIP = (
    "https://reactome.org/download/current/ReactomePathways.gmt.zip"
)
COMPLEXPORTAL_TSV = (
    "https://ftp.ebi.ac.uk/pub/databases/intact/complex/current/complextab/9606.tsv"
)
UNIPROT_GENES = (
    "https://rest.uniprot.org/uniprotkb/stream"
    "?compressed=true&format=tsv&fields=accession%2Cgene_primary"
    "&query=%28organism_id%3A9606%29%20AND%20%28reviewed%3Atrue%29"
)

def fetch(url: str, dest: Path) -> Path:
    if dest.exists() and dest.stat().st_size > 0:
        print(f"  reuse {dest} ({dest.stat().st_size:,} bytes)")
        return dest
    print(f"  download {url}")
    req = urllib.request.Request(url, headers={"User-Agent": "BasePlayer-gene-sets-builder/1.0"})
    with urllib.request.urlopen(req, timeout=180) as resp, open(dest, "wb") as out:
        while True:
            chunk = resp.read(1 << 20)
            if not chunk:
                break
            out.write(chunk)
    print(f"  wrote {dest} ({dest.stat().st_size:,} bytes)")
    return dest


def load_uniprot_gene_map(path: Path) -> dict[str, str]:
    mapping: dict[str, str] = {}
    with gzip.open(path, "rt", encoding="utf-8") as fh:
        header = fh.readline()
        for line in fh:
            parts = line.rstrip("\n").split("\t")
            if len(parts) < 2:
                continue
            ac, gene = parts[0].strip(), parts[1].strip()
            if ac and gene and gene != "-":
                mapping[ac] = gene
    return mapping


def parse_participants(field: str) -> list[str]:
    """Extract UniProt accessions from ComplexTAB participant fields."""
    out: list[str] = []
    if not field or field == "-":
        return out
    for token in field.split("|"):
        token = token.strip()
        if not token:
            continue
        ac = token.split("(", 1)[0].strip()
        # Skip nested complexes, chemicals, RNA, other DB prefixes
        if (
            not ac
            or ac.startswith("CPX-")
            or ac.startswith("CHEBI:")
            or ":" in ac
            or ac.startswith("URS")
        ):
            continue
        # Drop isoform suffix (P12345-2 → P12345)
        if "-" in ac:
            ac = ac.split("-", 1)[0]
        out.append(ac)
    return out


def load_reactome_gmt(zip_path: Path) -> list[tuple[str, str, str, list[str]]]:
    """Return (setId, name, source, genes)."""
    rows: list[tuple[str, str, str, list[str]]] = []
    with zipfile.ZipFile(zip_path) as zf:
        names = [n for n in zf.namelist() if n.endswith(".gmt")]
        if not names:
            raise SystemExit(f"No .gmt in {zip_path}")
        with zf.open(names[0]) as raw:
            text = io.TextIOWrapper(raw, encoding="utf-8")
            for line in text:
                parts = line.rstrip("\n").split("\t")
                if len(parts) < 3:
                    continue
                name, set_id = parts[0].strip(), parts[1].strip()
                genes = sorted({g.strip() for g in parts[2:] if g.strip()})
                if len(genes) < 2 or not set_id:
                    continue
                rows.append((set_id, name, "Reactome", genes))
    return rows


def load_complexes(tsv_path: Path, uniprot_to_gene: dict[str, str]) -> list[tuple[str, str, str, list[str]]]:
    rows: list[tuple[str, str, str, list[str]]] = []
    skipped_unmap = 0
    with open(tsv_path, encoding="utf-8") as fh:
        header = fh.readline()
        # Columns: 0=ac, 1=name, 4=participants, 18=expanded (0-based)
        for line in fh:
            parts = line.rstrip("\n").split("\t")
            if len(parts) < 5:
                continue
            cpx_id = parts[0].strip()
            name = parts[1].strip()
            participants = parts[18] if len(parts) > 18 and parts[18] not in ("", "-") else parts[4]
            acs = parse_participants(participants)
            genes: list[str] = []
            seen: set[str] = set()
            for ac in acs:
                gene = uniprot_to_gene.get(ac)
                if not gene:
                    skipped_unmap += 1
                    continue
                if gene not in seen:
                    seen.add(gene)
                    genes.append(gene)
            genes.sort()
            if len(genes) < 2 or not cpx_id:
                continue
            rows.append((cpx_id, name, "ComplexPortal", genes))
    print(f"  Complex Portal: {len(rows)} complexes (≥2 mapped genes); "
          f"{skipped_unmap} unmapped subunit mentions skipped")
    return rows


def write_pack(
    out_dir: Path,
    pathways: list[tuple[str, str, str, list[str]]],
    complexes: list[tuple[str, str, str, list[str]]],
) -> None:
    out_dir.mkdir(parents=True, exist_ok=True)
    pack_path = out_dir / "gene_sets.tsv.gz"
    gene_count: set[str] = set()
    with gzip.open(pack_path, "wt", encoding="utf-8") as out:
        out.write("# BasePlayer gene sets pack (pathway + complex)\n")
        out.write("# columns: setId\\tname\\ttype\\tsource\\tgenes(comma-separated)\n")
        out.write(f"# built: {date.today().isoformat()}\n")
        for set_id, name, source, genes in pathways:
            gene_count.update(genes)
            out.write(
                f"{set_id}\t{name}\tpathway\t{source}\t{','.join(genes)}\n"
            )
        for set_id, name, source, genes in complexes:
            gene_count.update(genes)
            out.write(
                f"{set_id}\t{name}\tcomplex\t{source}\t{','.join(genes)}\n"
            )

    attribution = f"""# Gene sets pack attribution

Built: {date.today().isoformat()}

## Reactome pathways

- Source: Reactome Pathways Gene Set (`ReactomePathways.gmt`)
- URL: https://reactome.org/download-data/
- License: Creative Commons Public Domain Dedication (CC0) for Reactome data
- Sets in this pack: {len(pathways)} pathways (gene-symbol GMT, ≥2 genes)

## Complex Portal complexes

- Source: Complex Portal human ComplexTAB (`9606.tsv`, curated only)
- URL: https://www.ebi.ac.uk/complexportal/ / https://ftp.ebi.ac.uk/pub/databases/intact/complex/current/complextab/
- License: Complex Portal data is dedicated to the public domain (CC0)
- UniProt → gene symbol mapping: UniProtKB/Swiss-Prot reviewed human entries (CC BY 4.0)
- Sets in this pack: {len(complexes)} complexes (≥2 mapped gene symbols)

## Pack contents

- Unique gene symbols: {len(gene_count)}
- File: `gene_sets.tsv.gz`
"""
    (out_dir / "ATTRIBUTION.md").write_text(attribution, encoding="utf-8")

    readme = """# GENE_SETS addition pack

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
"""
    (out_dir / "README.md").write_text(readme, encoding="utf-8")

    size = pack_path.stat().st_size
    print(f"Wrote {pack_path} ({size:,} bytes)")
    print(f"  pathways={len(pathways)} complexes={len(complexes)} genes={len(gene_count)}")


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    root = Path(__file__).resolve().parents[1]
    ap.add_argument(
        "--cache-dir",
        type=Path,
        default=Path("/tmp/gene_sets_build"),
        help="Directory for downloaded source files",
    )
    ap.add_argument(
        "--out-dir",
        type=Path,
        default=root / "additions" / "GENE_SETS",
        help="Output pack directory",
    )
    args = ap.parse_args()
    cache: Path = args.cache_dir
    cache.mkdir(parents=True, exist_ok=True)

    print("Fetching sources…")
    gmt_zip = fetch(REACTOME_GMT_ZIP, cache / "ReactomePathways.gmt.zip")
    complex_tsv = fetch(COMPLEXPORTAL_TSV, cache / "9606.tsv")
    uniprot_gz = fetch(UNIPROT_GENES, cache / "uniprot_human_genes.tsv.gz")

    print("Mapping UniProt → gene symbols…")
    uniprot_to_gene = load_uniprot_gene_map(uniprot_gz)
    print(f"  {len(uniprot_to_gene):,} reviewed human accessions")

    print("Parsing Reactome GMT…")
    pathways = load_reactome_gmt(gmt_zip)
    print(f"  {len(pathways)} pathways")

    print("Parsing Complex Portal…")
    complexes = load_complexes(complex_tsv, uniprot_to_gene)

    write_pack(args.out_dir, pathways, complexes)
    return 0


if __name__ == "__main__":
    sys.exit(main())
