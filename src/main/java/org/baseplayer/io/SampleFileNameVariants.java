package org.baseplayer.io;

import java.io.File;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.baseplayer.services.SampleRegistry;

/**
 * Splits same-kind sample filenames into {@code sampleBase + sharedSuffix}.
 *
 * <p>Shared role suffixes ({@code _somatic_PASS}, {@code _hc}, …) drive directory-open
 * variant toggles. The sample/track name keeps the study/disease prefix and only drops
 * that shared suffix. Per-file unique remainders (Uppsala-style CNVs) are not treated
 * as variants — the full stem becomes the sample name.
 */
public final class SampleFileNameVariants {

  /** Max distinct role suffixes offered in the directory dialog. */
  static final int MAX_SHARED_ROLE_VARIANTS = 20;

  private SampleFileNameVariants() {}

  /**
   * @param sampleBase stem with shared role suffix removed (prefix kept); cleaned
   * @param sharedSuffix repeated file-role tail, or empty when none
   */
  public record FileNameParts(String sampleBase, String sharedSuffix) {
    public FileNameParts {
      sampleBase = sampleBase != null ? sampleBase : "";
      sharedSuffix = sharedSuffix != null ? sharedSuffix : "";
    }
  }

  /**
   * One selectable name variant for a {@link SampleFileKind}.
   *
   * @param discriminator shared role suffix (empty = primary / no suffix)
   * @param label short UI label such as {@code *_somatic_PASS}
   * @param exampleFileName one real filename that matched
   */
  public record VariantOption(String discriminator, String label, String exampleFileName) {
    public VariantOption {
      discriminator = discriminator != null ? discriminator : "";
      label = label != null && !label.isBlank() ? label : labelFor(discriminator);
      exampleFileName = exampleFileName != null ? exampleFileName : "";
    }
  }

  /** UI label for a discriminator ({@code primary} or {@code *_suffix}). */
  public static String labelFor(String discriminator) {
    if (discriminator == null || discriminator.isEmpty()) {
      return "primary";
    }
    return "*" + discriminator;
  }

  /**
   * Analyze a same-kind stem cohort. When remainders after BAM/LCP form a small
   * shared role set, each stem maps to {@code sampleBase + sharedSuffix}; otherwise
   * every stem keeps {@code sampleBase = stem} and an empty suffix.
   */
  public static Map<String, FileNameParts> analyzeKindCohort(
      List<String> stems, String preferredBamStem, List<String> allBamStems) {
    Map<String, FileNameParts> result = new LinkedHashMap<>();
    if (stems == null || stems.isEmpty()) {
      return result;
    }
    List<String> bamStems = allBamStems != null ? allBamStems : List.of();
    String kindLcp = longestCommonDelimitedPrefix(stems);
    boolean bamDetector = false;
    List<String> remainders = new ArrayList<>(stems.size());
    for (String stem : stems) {
      if (stem == null || stem.isEmpty()) {
        remainders.add("");
        continue;
      }
      if (!preferredBamStemEmpty(preferredBamStem) && isDelimitedPrefix(stem, preferredBamStem)) {
        bamDetector = true;
      } else if (matchedBamStem(stem, bamStems) != null) {
        bamDetector = true;
      }
      remainders.add(remainderAfterDetector(stem, preferredBamStem, bamStems, kindLcp));
    }

    boolean sharedRoles = isSharedRoleSet(remainders, bamDetector);
    for (int i = 0; i < stems.size(); i++) {
      String stem = stems.get(i);
      if (stem == null || stem.isEmpty()) {
        continue;
      }
      String rem = remainders.get(i);
      if (sharedRoles) {
        result.put(stem, partsForStem(stem, rem));
      } else {
        result.put(stem, new FileNameParts(stem, ""));
      }
    }
    return result;
  }

  /** {@link #analyzeKindCohort(List, String, List)} with no preferred BAM stem. */
  public static Map<String, FileNameParts> analyzeKindCohort(
      List<String> stems, List<String> allBamStems) {
    return analyzeKindCohort(stems, "", allBamStems);
  }

  /**
   * Discover distinct <em>shared role</em> variants per kind. Kinds whose remainders
   * are unique per file (sample IDs, not roles) are omitted.
   */
  public static Map<SampleFileKind, List<VariantOption>> discoverMultiVariants(
      Map<File, List<File>> filesByDir) {
    Map<SampleFileKind, Map<String, String>> examplesByKind = new EnumMap<>(SampleFileKind.class);
    Map<SampleFileKind, List<String>> discsByKind = new EnumMap<>(SampleFileKind.class);
    if (filesByDir == null || filesByDir.isEmpty()) {
      return Map.of();
    }

    Map<File, String> bamStemByDir = new LinkedHashMap<>();
    List<String> allBamStems = new ArrayList<>();
    for (Map.Entry<File, List<File>> entry : filesByDir.entrySet()) {
      String bamStem = firstBamStem(entry.getValue());
      if (bamStem.isEmpty()) {
        continue;
      }
      bamStemByDir.put(entry.getKey(), bamStem);
      allBamStems.add(bamStem);
    }
    allBamStems.sort(Comparator.comparingInt(String::length).reversed());
    boolean anyBam = !allBamStems.isEmpty();

    for (Map.Entry<File, List<File>> entry : filesByDir.entrySet()) {
      File dir = entry.getKey();
      List<File> files = entry.getValue();
      if (files == null || files.isEmpty()) {
        continue;
      }
      String dirBamStem = bamStemByDir.getOrDefault(dir, "");
      Map<SampleFileKind, List<String>> stemsByKind = new EnumMap<>(SampleFileKind.class);
      Map<SampleFileKind, List<File>> filesOfKind = new EnumMap<>(SampleFileKind.class);
      for (File file : files) {
        SampleFileKind kind = SampleFileKind.fromFile(file);
        if (kind == null) {
          continue;
        }
        stemsByKind.computeIfAbsent(kind, key -> new ArrayList<>()).add(stemOf(file));
        filesOfKind.computeIfAbsent(kind, key -> new ArrayList<>()).add(file);
      }
      for (Map.Entry<SampleFileKind, List<File>> kindEntry : filesOfKind.entrySet()) {
        SampleFileKind kind = kindEntry.getKey();
        String kindLcp = longestCommonDelimitedPrefix(stemsByKind.get(kind));
        for (File file : kindEntry.getValue()) {
          String disc = discriminatorFor(file, kind, dirBamStem, allBamStems, kindLcp);
          examplesByKind
              .computeIfAbsent(kind, key -> new LinkedHashMap<>())
              .putIfAbsent(disc, file.getName());
          discsByKind.computeIfAbsent(kind, key -> new ArrayList<>()).add(disc);
        }
      }
    }

    Map<SampleFileKind, List<VariantOption>> result = new EnumMap<>(SampleFileKind.class);
    for (Map.Entry<SampleFileKind, Map<String, String>> entry : examplesByKind.entrySet()) {
      SampleFileKind kind = entry.getKey();
      List<String> discs = discsByKind.getOrDefault(kind, List.of());
      if (!isSharedRoleSet(discs, anyBam)) {
        continue;
      }
      List<VariantOption> options = new ArrayList<>();
      for (Map.Entry<String, String> variant : entry.getValue().entrySet()) {
        options.add(new VariantOption(
            variant.getKey(), labelFor(variant.getKey()), variant.getValue()));
      }
      options.sort(Comparator
          .comparing((VariantOption o) -> o.discriminator().isEmpty() ? 0 : 1)
          .thenComparing(o -> o.discriminator().toLowerCase(Locale.ROOT)));
      result.put(kind, options);
    }
    return result;
  }

  /**
   * Discriminator for {@code file}: remainder after BAM stem or kind LCP.
   * Same string used as {@link FileNameParts#sharedSuffix} when roles are shared.
   */
  public static String discriminatorFor(
      File file,
      SampleFileKind kind,
      String dirBamStem,
      List<String> allBamStems,
      String kindDirLcp) {
    String stem = stemOf(file);
    if (stem.isEmpty()) {
      return "";
    }
    return remainderAfterDetector(stem, dirBamStem, allBamStems, kindDirLcp);
  }

  /** Whether {@code file} matches a selected discriminator set for its kind. */
  public static boolean matchesSelectedVariant(
      File file,
      SampleFileKind kind,
      Set<String> selectedDiscriminators,
      String dirBamStem,
      List<String> allBamStems,
      String kindDirLcp) {
    if (selectedDiscriminators == null) {
      return true;
    }
    if (selectedDiscriminators.isEmpty()) {
      return false;
    }
    String disc = discriminatorFor(file, kind, dirBamStem, allBamStems, kindDirLcp);
    return selectedDiscriminators.contains(disc);
  }

  static String stemOf(File file) {
    if (file == null) {
      return "";
    }
    return SampleRegistry.normalizeNameKey(file.getName());
  }

  static String firstBamStem(List<File> files) {
    if (files == null) {
      return "";
    }
    for (File file : files) {
      if (SampleFileKind.fromFile(file) == SampleFileKind.BAM) {
        return stemOf(file);
      }
    }
    return "";
  }

  static String longestCommonDelimitedPrefix(List<String> stems) {
    if (stems == null || stems.isEmpty()) {
      return "";
    }
    String prefix = stems.get(0);
    for (int i = 1; i < stems.size(); i++) {
      prefix = commonDelimitedPrefix(prefix, stems.get(i));
      if (prefix.isEmpty()) {
        return "";
      }
    }
    return prefix;
  }

  static String commonDelimitedPrefix(String a, String b) {
    if (a == null || b == null || a.isEmpty() || b.isEmpty()) {
      return "";
    }
    int n = Math.min(a.length(), b.length());
    int i = 0;
    while (i < n && Character.toLowerCase(a.charAt(i)) == Character.toLowerCase(b.charAt(i))) {
      i++;
    }
    while (i > 0 && !isNameBoundary(a, i)) {
      i--;
    }
    return a.substring(0, i);
  }

  static boolean isDelimitedPrefix(String full, String prefix) {
    if (full == null || prefix == null || prefix.isEmpty()) {
      return false;
    }
    if (full.length() < prefix.length()) {
      return false;
    }
    if (!full.regionMatches(true, 0, prefix, 0, prefix.length())) {
      return false;
    }
    return full.length() == prefix.length() || isNameBoundary(full, prefix.length());
  }

  /** {@code index} is end-of-string or sits on {@code .} / {@code _} / {@code -}. */
  static boolean isNameBoundary(String name, int index) {
    if (name == null || index <= 0) {
      return false;
    }
    if (index >= name.length()) {
      return true;
    }
    char c = name.charAt(index);
    return c == '.' || c == '_' || c == '-';
  }

  static String cleanTrailingDelimiters(String name) {
    if (name == null || name.isEmpty()) {
      return "";
    }
    int end = name.length();
    while (end > 0) {
      char c = name.charAt(end - 1);
      if (c == '.' || c == '_' || c == '-') {
        end--;
      } else {
        break;
      }
    }
    return name.substring(0, end);
  }

  static FileNameParts partsForStem(String stem, String sharedSuffix) {
    if (stem == null || stem.isEmpty()) {
      return new FileNameParts("", sharedSuffix != null ? sharedSuffix : "");
    }
    if (sharedSuffix == null || sharedSuffix.isEmpty()) {
      return new FileNameParts(stem, "");
    }
    if (stem.length() > sharedSuffix.length()
        && stem.regionMatches(
            true, stem.length() - sharedSuffix.length(), sharedSuffix, 0, sharedSuffix.length())) {
      String base = cleanTrailingDelimiters(
          stem.substring(0, stem.length() - sharedSuffix.length()));
      if (base.isEmpty()) {
        return new FileNameParts(stem, sharedSuffix);
      }
      return new FileNameParts(base, sharedSuffix);
    }
    return new FileNameParts(stem, "");
  }

  /**
   * Remainders are shared role suffixes when there are 2–20 distinct values and either
   * BAM-relative detection was used, or roles repeat on average (distinct×2 ≤ n).
   */
  static boolean isSharedRoleSet(Collection<String> remainders, boolean bamDetector) {
    if (remainders == null || remainders.isEmpty()) {
      return false;
    }
    int n = remainders.size();
    Set<String> distinct = new LinkedHashSet<>(remainders);
    int d = distinct.size();
    if (d < 2 || d > MAX_SHARED_ROLE_VARIANTS) {
      return false;
    }
    if (bamDetector) {
      return true;
    }
    // Unique-per-file remainders are sample IDs (Uppsala), not pipeline roles.
    return d * 2 <= n;
  }

  private static String remainderAfterDetector(
      String stem, String preferredBamStem, List<String> allBamStems, String kindDirLcp) {
    if (stem == null || stem.isEmpty()) {
      return "";
    }
    if (!preferredBamStemEmpty(preferredBamStem) && isDelimitedPrefix(stem, preferredBamStem)) {
      return stem.substring(preferredBamStem.length());
    }
    String bam = matchedBamStem(stem, allBamStems);
    if (bam != null) {
      return stem.substring(bam.length());
    }
    if (kindDirLcp != null && !kindDirLcp.isEmpty() && isDelimitedPrefix(stem, kindDirLcp)) {
      return stem.substring(kindDirLcp.length());
    }
    return "";
  }

  private static String matchedBamStem(String stem, List<String> allBamStems) {
    if (allBamStems == null) {
      return null;
    }
    for (String bamStem : allBamStems) {
      if (bamStem != null && !bamStem.isEmpty() && isDelimitedPrefix(stem, bamStem)) {
        return bamStem;
      }
    }
    return null;
  }

  private static boolean preferredBamStemEmpty(String preferredBamStem) {
    return preferredBamStem == null || preferredBamStem.isEmpty();
  }

  /** Build files-by-dir map from a flat directory list (lists sample files). */
  public static Map<File, List<File>> listSampleFilesByDir(List<File> dirs) {
    Map<File, List<File>> byDir = new LinkedHashMap<>();
    if (dirs == null) {
      return byDir;
    }
    for (File dir : dirs) {
      if (dir == null || !dir.isDirectory()) {
        continue;
      }
      List<File> files = SampleDataManager.listSampleFiles(dir);
      if (!files.isEmpty()) {
        byDir.put(dir, files);
      }
    }
    return byDir;
  }

  /** Selected discriminators for kinds that expose multi-variant choices. */
  public static Set<String> selectedOrAll(
      Map<SampleFileKind, Set<String>> selectedByKind, SampleFileKind kind) {
    if (selectedByKind == null || !selectedByKind.containsKey(kind)) {
      return null; // null = no filtering for this kind
    }
    return selectedByKind.get(kind);
  }

  public static List<String> bamStemsFrom(Map<File, List<File>> filesByDir) {
    List<String> stems = new ArrayList<>();
    if (filesByDir == null) {
      return stems;
    }
    for (List<File> files : filesByDir.values()) {
      String stem = firstBamStem(files);
      if (!stem.isEmpty()) {
        stems.add(stem);
      }
    }
    stems.sort(Comparator.comparingInt(String::length).reversed());
    return stems;
  }

  public static Map<File, String> bamStemByDir(Map<File, List<File>> filesByDir) {
    Map<File, String> map = new LinkedHashMap<>();
    if (filesByDir == null) {
      return map;
    }
    for (Map.Entry<File, List<File>> entry : filesByDir.entrySet()) {
      String stem = firstBamStem(entry.getValue());
      if (!stem.isEmpty()) {
        map.put(entry.getKey(), stem);
      }
    }
    return map;
  }

  public static Map<File, Map<SampleFileKind, String>> kindLcpByDir(
      Map<File, List<File>> filesByDir) {
    Map<File, Map<SampleFileKind, String>> result = new LinkedHashMap<>();
    if (filesByDir == null) {
      return result;
    }
    for (Map.Entry<File, List<File>> entry : filesByDir.entrySet()) {
      Map<SampleFileKind, List<String>> stemsByKind = new EnumMap<>(SampleFileKind.class);
      for (File file : entry.getValue()) {
        SampleFileKind kind = SampleFileKind.fromFile(file);
        if (kind != null) {
          stemsByKind.computeIfAbsent(kind, key -> new ArrayList<>()).add(stemOf(file));
        }
      }
      Map<SampleFileKind, String> lcpByKind = new EnumMap<>(SampleFileKind.class);
      for (Map.Entry<SampleFileKind, List<String>> kindEntry : stemsByKind.entrySet()) {
        lcpByKind.put(kindEntry.getKey(), longestCommonDelimitedPrefix(kindEntry.getValue()));
      }
      result.put(entry.getKey(), lcpByKind);
    }
    return result;
  }

  /** Convenience: unique discriminator keys only. */
  public static Set<String> discriminatorKeys(List<VariantOption> options) {
    LinkedHashSet<String> keys = new LinkedHashSet<>();
    if (options == null) {
      return keys;
    }
    for (VariantOption option : options) {
      if (option != null) {
        keys.add(option.discriminator());
      }
    }
    return keys;
  }

  /** Lookup helpers for batch VCF open track naming. */
  public static Map<String, FileNameParts> analyzeVcfFiles(List<File> vcfFiles) {
    if (vcfFiles == null || vcfFiles.isEmpty()) {
      return Map.of();
    }
    List<String> stems = new ArrayList<>();
    Map<String, File> byStem = new HashMap<>();
    for (File file : vcfFiles) {
      if (file == null) {
        continue;
      }
      String stem = stemOf(file);
      if (stem.isEmpty()) {
        continue;
      }
      stems.add(stem);
      byStem.putIfAbsent(stem, file);
    }
    // Sibling BAMs beside the first VCF help BAM-relative role detection.
    List<String> bamStems = new ArrayList<>();
    File first = vcfFiles.get(0);
    if (first != null && first.getParentFile() != null) {
      String bam = firstBamStem(SampleDataManager.listSampleFiles(first.getParentFile()));
      if (!bam.isEmpty()) {
        bamStems.add(bam);
      }
    }
    return analyzeKindCohort(stems, bamStems);
  }
}
