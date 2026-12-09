package org.baseplayer.io;

import java.io.File;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.baseplayer.samples.Sample;
import org.baseplayer.samples.SampleTrack;
import org.baseplayer.services.SampleRegistry;

/**
 * Audits included sample tracks for missing file-type variants (same
 * discriminators as directory open) and missing numeric metadata.
 *
 * <p>Fast path compares per-kind file counts first. Discriminator labels
 * (e.g. {@code *_somatic_raw}) are computed only for tracks whose counts
 * differ from the majority profile.
 */
public final class SampleIntegrityChecker {

  public record Issue(String sampleName, String detail) {}

  public record IntegrityReport(
      int trackCount,
      int tracksWithIssues,
      List<Issue> issues) {
    public IntegrityReport {
      issues = issues == null ? List.of() : List.copyOf(issues);
    }

    public boolean isClean() {
      return issues.isEmpty();
    }
  }

  private SampleIntegrityChecker() {}

  public static IntegrityReport checkIncluded(SampleRegistry registry) {
    if (registry == null) {
      return new IntegrityReport(0, 0, List.of());
    }
    return check(registry.getIncludedSampleTracks());
  }

  public static IntegrityReport check(List<SampleTrack> tracks) {
    if (tracks == null || tracks.isEmpty()) {
      return new IntegrityReport(0, 0, List.of());
    }
    List<SampleTrack> included = new ArrayList<>();
    for (SampleTrack track : tracks) {
      if (track != null) {
        included.add(track);
      }
    }
    if (included.isEmpty()) {
      return new IntegrityReport(0, 0, List.of());
    }

    // ── Pass 1: cheap per-kind file counts ──
    Map<SampleTrack, Map<SampleFileKind, Integer>> countsByTrack = new LinkedHashMap<>();
    Map<SampleFileKind, Integer> kindPresentCounts = new EnumMap<>(SampleFileKind.class);
    Map<SampleFileKind, Map<Integer, Integer>> countFrequency = new EnumMap<>(SampleFileKind.class);

    for (SampleTrack track : included) {
      Map<SampleFileKind, Integer> counts = countsOnTrack(track);
      countsByTrack.put(track, counts);
      for (Map.Entry<SampleFileKind, Integer> entry : counts.entrySet()) {
        SampleFileKind kind = entry.getKey();
        int count = entry.getValue();
        if (count <= 0) {
          continue;
        }
        kindPresentCounts.merge(kind, 1, Integer::sum);
        countFrequency
            .computeIfAbsent(kind, key -> new LinkedHashMap<>())
            .merge(count, 1, Integer::sum);
      }
    }

    int n = included.size();
    int kindMajority = majorityThreshold(n);
    Set<SampleFileKind> expectedKinds = EnumSet.noneOf(SampleFileKind.class);
    Map<SampleFileKind, Integer> expectedCounts = new EnumMap<>(SampleFileKind.class);
    for (Map.Entry<SampleFileKind, Integer> entry : kindPresentCounts.entrySet()) {
      SampleFileKind kind = entry.getKey();
      if (entry.getValue() < kindMajority) {
        continue;
      }
      expectedKinds.add(kind);
      expectedCounts.put(kind, modeCount(countFrequency.get(kind)));
    }

    LinkedHashSet<String> metadataFields = new LinkedHashSet<>();
    for (SampleTrack track : included) {
      metadataFields.addAll(track.getMetadata().keySet());
    }

    List<SampleTrack> countMismatches = new ArrayList<>();
    for (SampleTrack track : included) {
      Map<SampleFileKind, Integer> counts = countsByTrack.get(track);
      if (countsMismatch(counts, expectedKinds, expectedCounts)) {
        countMismatches.add(track);
      }
    }

    List<Issue> issues = new ArrayList<>();
    Set<String> tracksWithIssues = new LinkedHashSet<>();

    // Metadata is a cheap map lookup — always check every track.
    if (!metadataFields.isEmpty()) {
      for (SampleTrack track : included) {
        String name = displayName(track);
        for (String field : metadataFields) {
          if (track.getMetadataValue(field) == null) {
            issues.add(new Issue(name, "Missing metadata: " + field));
            tracksWithIssues.add(name);
          }
        }
      }
    }

    // ── Pass 2: only mismatched tracks get discriminator labels ──
    if (!countMismatches.isEmpty() && !expectedKinds.isEmpty()) {
      Map<SampleFileKind, Set<String>> expectedDiscs =
          expectedDiscriminatorsFromMatchingTracks(
              included, countsByTrack, expectedKinds, expectedCounts);

      for (SampleTrack track : countMismatches) {
        String name = displayName(track);
        Map<SampleFileKind, Integer> counts = countsByTrack.get(track);
        Map<SampleFileKind, Set<String>> discs = null;

        for (SampleFileKind kind : expectedKinds) {
          int have = counts.getOrDefault(kind, 0);
          int want = expectedCounts.getOrDefault(kind, 0);
          if (have == want) {
            continue;
          }
          if (have == 0) {
            issues.add(new Issue(name, "Missing " + kind.label()));
            tracksWithIssues.add(name);
            continue;
          }
          if (discs == null) {
            discs = discriminatorsOnTrack(track);
          }
          Set<String> haveDiscs = discs.getOrDefault(kind, Set.of());
          Set<String> wantDiscs = expectedDiscs.getOrDefault(kind, Set.of());
          if (wantDiscs.isEmpty()) {
            issues.add(new Issue(
                name,
                kind.label() + " file count " + have + " (expected " + want + ")"));
            tracksWithIssues.add(name);
            continue;
          }
          for (String disc : wantDiscs) {
            if (!haveDiscs.contains(disc)) {
              issues.add(new Issue(
                  name,
                  "Missing " + kind.label() + " " + SampleFileNameVariants.labelFor(disc)));
              tracksWithIssues.add(name);
            }
          }
          for (String disc : haveDiscs) {
            if (!wantDiscs.contains(disc)) {
              issues.add(new Issue(
                  name,
                  "Extra " + kind.label() + " " + SampleFileNameVariants.labelFor(disc)));
              tracksWithIssues.add(name);
            }
          }
        }
      }
    }

    return new IntegrityReport(n, tracksWithIssues.size(), issues);
  }

  private static boolean countsMismatch(
      Map<SampleFileKind, Integer> counts,
      Set<SampleFileKind> expectedKinds,
      Map<SampleFileKind, Integer> expectedCounts) {
    for (SampleFileKind kind : expectedKinds) {
      int have = counts.getOrDefault(kind, 0);
      int want = expectedCounts.getOrDefault(kind, 0);
      if (have != want) {
        return true;
      }
    }
    return false;
  }

  /**
   * Build expected discriminators from tracks that already match the majority
   * counts (cheap reference set).
   */
  private static Map<SampleFileKind, Set<String>> expectedDiscriminatorsFromMatchingTracks(
      List<SampleTrack> included,
      Map<SampleTrack, Map<SampleFileKind, Integer>> countsByTrack,
      Set<SampleFileKind> expectedKinds,
      Map<SampleFileKind, Integer> expectedCounts) {
    Map<SampleFileKind, Map<String, Integer>> discTrackCounts = new EnumMap<>(SampleFileKind.class);
    Map<SampleFileKind, Integer> tracksWithKind = new EnumMap<>(SampleFileKind.class);

    for (SampleTrack track : included) {
      Map<SampleFileKind, Integer> counts = countsByTrack.get(track);
      if (countsMismatch(counts, expectedKinds, expectedCounts)) {
        continue;
      }
      Map<SampleFileKind, Set<String>> discs = discriminatorsOnTrack(track);
      for (SampleFileKind kind : expectedKinds) {
        Set<String> have = discs.get(kind);
        if (have == null || have.isEmpty()) {
          continue;
        }
        tracksWithKind.merge(kind, 1, Integer::sum);
        Map<String, Integer> perDisc =
            discTrackCounts.computeIfAbsent(kind, key -> new LinkedHashMap<>());
        for (String disc : have) {
          perDisc.merge(disc, 1, Integer::sum);
        }
      }
    }

    // Fallback: if nobody matched the mode (all mismatched), sample discriminators
    // from any track that has the kind so we can still name what's missing.
    if (discTrackCounts.isEmpty()) {
      for (SampleTrack track : included) {
        Map<SampleFileKind, Set<String>> discs = discriminatorsOnTrack(track);
        for (SampleFileKind kind : expectedKinds) {
          Set<String> have = discs.get(kind);
          if (have == null || have.isEmpty()) {
            continue;
          }
          tracksWithKind.merge(kind, 1, Integer::sum);
          Map<String, Integer> perDisc =
              discTrackCounts.computeIfAbsent(kind, key -> new LinkedHashMap<>());
          for (String disc : have) {
            perDisc.merge(disc, 1, Integer::sum);
          }
        }
      }
    }

    Map<SampleFileKind, Set<String>> expectedDiscs = new EnumMap<>(SampleFileKind.class);
    for (Map.Entry<SampleFileKind, Map<String, Integer>> entry : discTrackCounts.entrySet()) {
      SampleFileKind kind = entry.getKey();
      int withKind = tracksWithKind.getOrDefault(kind, 0);
      int threshold = majorityThreshold(Math.max(1, withKind));
      LinkedHashSet<String> expected = new LinkedHashSet<>();
      for (Map.Entry<String, Integer> discEntry : entry.getValue().entrySet()) {
        if (discEntry.getValue() >= threshold) {
          expected.add(discEntry.getKey());
        }
      }
      if (!expected.isEmpty()) {
        expectedDiscs.put(kind, expected);
      }
    }
    return expectedDiscs;
  }

  static Map<SampleFileKind, Integer> countsOnTrack(SampleTrack track) {
    Map<SampleFileKind, Integer> counts = new EnumMap<>(SampleFileKind.class);
    if (track == null) {
      return counts;
    }
    for (Sample sample : track.getSamples()) {
      SampleFileKind kind = kindOf(sample);
      if (kind == null) {
        continue;
      }
      counts.merge(kind, 1, Integer::sum);
    }
    return counts;
  }

  /** Discriminators present on a track, keyed by file kind. */
  static Map<SampleFileKind, Set<String>> discriminatorsOnTrack(SampleTrack track) {
    Map<SampleFileKind, List<File>> filesByKind = new EnumMap<>(SampleFileKind.class);
    if (track == null) {
      return Map.of();
    }
    for (Sample sample : track.getSamples()) {
      SampleFileKind kind = kindOf(sample);
      if (kind == null || sample.getPath() == null) {
        continue;
      }
      filesByKind.computeIfAbsent(kind, key -> new ArrayList<>()).add(sample.getPath().toFile());
    }
    if (filesByKind.isEmpty()) {
      return Map.of();
    }

    String bamStem = "";
    List<File> bams = filesByKind.get(SampleFileKind.BAM);
    if (bams != null && !bams.isEmpty()) {
      bamStem = SampleFileNameVariants.stemOf(bams.get(0));
    }
    if (bamStem.isEmpty() && track.getDisplayName() != null) {
      bamStem = SampleRegistry.normalizeNameKey(track.getDisplayName());
    }
    List<String> bamStems = bamStem.isEmpty() ? List.of() : List.of(bamStem);

    Map<SampleFileKind, Set<String>> result = new EnumMap<>(SampleFileKind.class);
    for (Map.Entry<SampleFileKind, List<File>> entry : filesByKind.entrySet()) {
      SampleFileKind kind = entry.getKey();
      List<String> stems = new ArrayList<>();
      for (File file : entry.getValue()) {
        stems.add(SampleFileNameVariants.stemOf(file));
      }
      String kindLcp = SampleFileNameVariants.longestCommonDelimitedPrefix(stems);
      LinkedHashSet<String> discs = new LinkedHashSet<>();
      for (File file : entry.getValue()) {
        discs.add(SampleFileNameVariants.discriminatorFor(
            file, kind, bamStem, bamStems, kindLcp));
      }
      result.put(kind, discs);
    }
    return result;
  }

  static SampleFileKind kindOf(Sample sample) {
    if (sample == null) {
      return null;
    }
    if (sample.getPath() != null) {
      SampleFileKind fromPath = SampleFileKind.fromFile(sample.getPath().toFile());
      if (fromPath != null) {
        return fromPath;
      }
    }
    return switch (sample.getDataType()) {
      case BAM -> SampleFileKind.BAM;
      case VCF -> SampleFileKind.VCF;
      case BED -> SampleFileKind.BED;
      case BIGWIG -> SampleFileKind.BIGWIG;
      case AB1 -> SampleFileKind.AB1;
      case TABLE -> null;
    };
  }

  /** Most frequent count value; ties prefer the larger count. */
  static int modeCount(Map<Integer, Integer> frequency) {
    if (frequency == null || frequency.isEmpty()) {
      return 0;
    }
    int bestCount = 0;
    int bestFreq = -1;
    for (Map.Entry<Integer, Integer> entry : frequency.entrySet()) {
      int count = entry.getKey();
      int freq = entry.getValue();
      if (freq > bestFreq || (freq == bestFreq && count > bestCount)) {
        bestFreq = freq;
        bestCount = count;
      }
    }
    return bestCount;
  }

  /** Ceiling of half: for n=3 → 2, n=2 → 1, n=1 → 1. */
  static int majorityThreshold(int n) {
    if (n <= 0) {
      return 1;
    }
    return (n + 1) / 2;
  }

  private static String displayName(SampleTrack track) {
    return track.getDisplayName() != null ? track.getDisplayName() : "(unnamed)";
  }

  /** Format a plain-text copy of the report. */
  public static String formatPlainText(IntegrityReport report) {
    if (report == null || report.isClean()) {
      return "All included samples look consistent.";
    }
    StringBuilder sb = new StringBuilder();
    sb.append(report.tracksWithIssues())
        .append(" of ")
        .append(report.trackCount())
        .append(" track(s) have issues:\n");
    for (Issue issue : report.issues()) {
      sb.append(issue.sampleName()).append('\t').append(issue.detail()).append('\n');
    }
    return sb.toString();
  }
}
