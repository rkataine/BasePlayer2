package org.baseplayer.annotation;

import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Optional pathway / protein-complex membership index.
 * Loads from {@code additions/GENE_SETS/gene_sets.tsv.gz} (or {@code .tsv}) when present.
 */
public final class GeneSetIndex {

  private static final int CACHE_VERSION = 1;
  private static final Path GENE_SETS_DIR = Path.of("additions/GENE_SETS");
  private static final Path CACHE_FILE = GENE_SETS_DIR.resolve("gene_sets.cache");

  private static Map<String, GeneSetEntry> setsById = Map.of();
  private static Map<String, List<String>> setIdsByGene = Map.of();
  private static boolean loaded = false;

  private GeneSetIndex() {}

  public static void load() {
    if (loaded) {
      return;
    }
    if (Files.exists(CACHE_FILE) && loadFromCache()) {
      loaded = true;
      return;
    }
    Path source = findSourceFile();
    if (source != null) {
      loadFromTsv(source);
      saveToCache();
    } else {
      setsById = Map.of();
      setIdsByGene = Map.of();
    }
    loaded = true;
  }

  public static boolean isAvailable() {
    if (!loaded) {
      load();
    }
    return !setsById.isEmpty();
  }

  public static GeneSetEntry getSet(String setId) {
    if (!loaded) {
      load();
    }
    return setId != null ? setsById.get(setId) : null;
  }

  /** Sets that include {@code geneSymbol} (may be empty). */
  public static List<GeneSetEntry> setsForGene(String geneSymbol) {
    if (!loaded) {
      load();
    }
    if (geneSymbol == null || geneSymbol.isBlank() || setIdsByGene.isEmpty()) {
      return List.of();
    }
    List<String> ids = setIdsByGene.get(geneSymbol);
    if (ids == null || ids.isEmpty()) {
      return List.of();
    }
    List<GeneSetEntry> out = new ArrayList<>(ids.size());
    for (String id : ids) {
      GeneSetEntry e = setsById.get(id);
      if (e != null) {
        out.add(e);
      }
    }
    return out;
  }

  /**
   * Prefer complexes, then smaller pathways — useful for badges / details without drowning
   * in huge parent pathways.
   */
  public static List<GeneSetEntry> cappedSetsForGene(String geneSymbol, int maxComplexes, int maxPathways) {
    List<GeneSetEntry> all = setsForGene(geneSymbol);
    if (all.isEmpty()) {
      return List.of();
    }
    List<GeneSetEntry> complexes = new ArrayList<>();
    List<GeneSetEntry> pathways = new ArrayList<>();
    for (GeneSetEntry e : all) {
      if (e.isComplex()) {
        complexes.add(e);
      } else {
        pathways.add(e);
      }
    }
    complexes.sort(Comparator.comparingInt(GeneSetEntry::size).thenComparing(GeneSetEntry::name));
    pathways.sort(Comparator.comparingInt(GeneSetEntry::size).thenComparing(GeneSetEntry::name));
    List<GeneSetEntry> out = new ArrayList<>(maxComplexes + maxPathways);
    out.addAll(complexes.subList(0, Math.min(maxComplexes, complexes.size())));
    out.addAll(pathways.subList(0, Math.min(maxPathways, pathways.size())));
    return out;
  }

  /**
   * Sets with at least {@code minMembers} genes from {@code genes} (case-sensitive symbols).
   * Sorted by hit count desc, then set size asc (tighter sets first), then name.
   */
  public static List<SharedSetHit> sharedSets(Collection<String> genes, int minMembers) {
    if (!loaded) {
      load();
    }
    if (genes == null || genes.isEmpty() || setsById.isEmpty() || minMembers < 2) {
      return List.of();
    }
    Set<String> query = new HashSet<>();
    for (String g : genes) {
      if (g != null && !g.isBlank()) {
        query.add(g);
      }
    }
    if (query.size() < minMembers) {
      return List.of();
    }

    Map<String, Integer> hitCount = new HashMap<>();
    for (String gene : query) {
      List<String> ids = setIdsByGene.get(gene);
      if (ids == null) {
        continue;
      }
      for (String id : ids) {
        hitCount.merge(id, 1, Integer::sum);
      }
    }

    List<SharedSetHit> hits = new ArrayList<>();
    for (Map.Entry<String, Integer> e : hitCount.entrySet()) {
      int hitsInQuery = e.getValue();
      if (hitsInQuery < minMembers) {
        continue;
      }
      GeneSetEntry set = setsById.get(e.getKey());
      if (set == null) {
        continue;
      }
      hits.add(new SharedSetHit(set, hitsInQuery));
    }
    hits.sort(Comparator
        .comparingInt(SharedSetHit::hitCount).reversed()
        .thenComparingInt(h -> h.set().size())
        .thenComparing(h -> h.set().isComplex() ? 0 : 1)
        .thenComparing(h -> h.set().name(), String.CASE_INSENSITIVE_ORDER));
    return hits;
  }

  /** Lowercase tokens for search haystacks (set names + ids). */
  public static void appendSearchTokens(String geneSymbol, StringBuilder sb) {
    for (GeneSetEntry e : cappedSetsForGene(geneSymbol, 8, 8)) {
      appendToken(sb, e.name());
      appendToken(sb, e.id());
      appendToken(sb, e.type());
      appendToken(sb, e.source());
    }
  }

  public static int setCount() {
    if (!loaded) {
      load();
    }
    return setsById.size();
  }

  public static boolean isLoaded() {
    return loaded;
  }

  /** A gene set that overlaps a query gene list. */
  public record SharedSetHit(GeneSetEntry set, int hitCount) {
    public String summary() {
      String kind = set.isComplex() ? "Complex" : "Pathway";
      return kind + ": " + set.name() + " (" + hitCount + "/" + set.size() + " genes)";
    }
  }

  private static Path findSourceFile() {
    if (!Files.isDirectory(GENE_SETS_DIR)) {
      return null;
    }
    Path preferredGz = GENE_SETS_DIR.resolve("gene_sets.tsv.gz");
    if (Files.isRegularFile(preferredGz)) {
      return preferredGz;
    }
    Path preferred = GENE_SETS_DIR.resolve("gene_sets.tsv");
    if (Files.isRegularFile(preferred)) {
      return preferred;
    }
    try (DirectoryStream<Path> stream = Files.newDirectoryStream(GENE_SETS_DIR, "gene_sets*.tsv*")) {
      for (Path path : stream) {
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        if (name.endsWith(".tsv") || name.endsWith(".tsv.gz")) {
          return path;
        }
      }
    } catch (IOException e) {
      System.err.println("Error scanning GENE_SETS directory: " + e.getMessage());
    }
    return null;
  }

  private static void loadFromTsv(Path source) {
    Map<String, GeneSetEntry> byId = new LinkedHashMap<>();
    Map<String, List<String>> byGene = new HashMap<>();
    try (BufferedReader reader = openReader(source)) {
      String line;
      while ((line = reader.readLine()) != null) {
        if (line.isBlank() || line.startsWith("#")) {
          continue;
        }
        String[] parts = line.split("\t", -1);
        if (parts.length < 5) {
          continue;
        }
        String id = parts[0].trim();
        String name = parts[1].trim();
        String type = parts[2].trim();
        String src = parts[3].trim();
        if (id.isEmpty() || name.isEmpty()) {
          continue;
        }
        String[] geneParts = parts[4].split(",");
        List<String> genes = new ArrayList<>(geneParts.length);
        Set<String> seen = new HashSet<>();
        for (String g : geneParts) {
          String gene = g.trim();
          if (gene.isEmpty() || !seen.add(gene)) {
            continue;
          }
          genes.add(gene);
        }
        if (genes.size() < 2) {
          continue;
        }
        GeneSetEntry entry = new GeneSetEntry(
            id, name, type, src, Collections.unmodifiableList(genes));
        byId.put(id, entry);
        for (String gene : genes) {
          byGene.computeIfAbsent(gene, k -> new ArrayList<>()).add(id);
        }
      }
    } catch (IOException e) {
      System.err.println("Failed to load gene sets: " + e.getMessage());
      setsById = Map.of();
      setIdsByGene = Map.of();
      return;
    }
    setsById = Collections.unmodifiableMap(byId);
    Map<String, List<String>> frozen = new HashMap<>(byGene.size());
    for (Map.Entry<String, List<String>> e : byGene.entrySet()) {
      frozen.put(e.getKey(), Collections.unmodifiableList(e.getValue()));
    }
    setIdsByGene = Collections.unmodifiableMap(frozen);
  }

  private static BufferedReader openReader(Path source) throws IOException {
    String name = source.getFileName().toString().toLowerCase(Locale.ROOT);
    if (name.endsWith(".gz")) {
      return new BufferedReader(new InputStreamReader(
          new GZIPInputStream(Files.newInputStream(source)), StandardCharsets.UTF_8));
    }
    return Files.newBufferedReader(source, StandardCharsets.UTF_8);
  }

  private static void saveToCache() {
    try {
      Files.createDirectories(CACHE_FILE.getParent());
      try (DataOutputStream out = new DataOutputStream(
             new GZIPOutputStream(Files.newOutputStream(CACHE_FILE)))) {
        out.writeInt(0x47534554); // "GSET"
        out.writeInt(CACHE_VERSION);
        out.writeInt(setsById.size());
        for (GeneSetEntry entry : setsById.values()) {
          out.writeUTF(entry.id());
          out.writeUTF(entry.name());
          out.writeUTF(entry.type());
          out.writeUTF(entry.source());
          out.writeInt(entry.genes().size());
          for (String gene : entry.genes()) {
            out.writeUTF(gene);
          }
        }
      }
    } catch (IOException e) {
      System.err.println("Failed to save gene sets cache: " + e.getMessage());
    }
  }

  private static boolean loadFromCache() {
    try (DataInputStream in = new DataInputStream(
           new GZIPInputStream(Files.newInputStream(CACHE_FILE)))) {
      int magic = in.readInt();
      if (magic != 0x47534554) {
        return false;
      }
      int version = in.readInt();
      if (version != CACHE_VERSION) {
        return false;
      }
      int count = in.readInt();
      Map<String, GeneSetEntry> byId = new LinkedHashMap<>(count);
      Map<String, List<String>> byGene = new HashMap<>();
      for (int i = 0; i < count; i++) {
        String id = in.readUTF();
        String name = in.readUTF();
        String type = in.readUTF();
        String source = in.readUTF();
        int nGenes = in.readInt();
        List<String> genes = new ArrayList<>(nGenes);
        for (int g = 0; g < nGenes; g++) {
          genes.add(in.readUTF());
        }
        GeneSetEntry entry = new GeneSetEntry(
            id, name, type, source, Collections.unmodifiableList(genes));
        byId.put(id, entry);
        for (String gene : genes) {
          byGene.computeIfAbsent(gene, k -> new ArrayList<>()).add(id);
        }
      }
      setsById = Collections.unmodifiableMap(byId);
      Map<String, List<String>> frozen = new HashMap<>(byGene.size());
      for (Map.Entry<String, List<String>> e : byGene.entrySet()) {
        frozen.put(e.getKey(), Collections.unmodifiableList(e.getValue()));
      }
      setIdsByGene = Collections.unmodifiableMap(frozen);
      return true;
    } catch (IOException e) {
      return false;
    }
  }

  private static void appendToken(StringBuilder sb, String token) {
    if (token == null || token.isBlank()) {
      return;
    }
    if (sb.length() > 0) {
      sb.append(' ');
    }
    sb.append(token.toLowerCase(Locale.ROOT));
  }
}
