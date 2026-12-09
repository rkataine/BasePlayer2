package org.baseplayer.io;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.baseplayer.samples.Sample;
import org.baseplayer.samples.SampleTrack;
import org.baseplayer.services.SampleRegistry;

/**
 * Maps newly opened (or remapped) sample files onto existing tracks.
 *
 * <p>Order: same path → exact name/`sampleBase` → strong delimiter-bounded prefix
 * extension → unique open-{@code sampleBase} containment. Never weak cohort LCP.
 */
public final class SampleMapper {

  /** Minimum length for open-base containment matches. */
  static final int MIN_CONTAINMENT_BASE_LENGTH = 8;

  public record RemapResult(int merged, int unresolved, int removedEmptyTracks) {}

  private SampleMapper() {}

  /**
   * Best existing track for {@code candidateName} / optional parts, or null.
   */
  public static SampleTrack findTrack(
      SampleRegistry registry,
      String candidateName,
      SampleFileNameVariants.FileNameParts parts) {
    return findTrack(registry, candidateName, parts, null);
  }

  /**
   * Like {@link #findTrack(SampleRegistry, String, SampleFileNameVariants.FileNameParts)}
   * but never returns {@code skipTrack} (used by remap to find a different home).
   */
  public static SampleTrack findTrack(
      SampleRegistry registry,
      String candidateName,
      SampleFileNameVariants.FileNameParts parts,
      SampleTrack skipTrack) {
    if (registry == null) {
      return null;
    }
    String primary = parts != null && !parts.sampleBase().isBlank()
        ? parts.sampleBase()
        : candidateName;
    String stem = SampleRegistry.normalizeNameKey(
        primary != null && !primary.isBlank() ? primary : candidateName);
    if (stem.isEmpty()) {
      return null;
    }

    SampleTrack exact = findExactTrack(registry, stem, skipTrack);
    if (exact != null) {
      return exact;
    }
    if (candidateName != null && !candidateName.isBlank()) {
      String alt = SampleRegistry.normalizeNameKey(candidateName);
      if (!alt.isEmpty() && !alt.equalsIgnoreCase(stem)) {
        exact = findExactTrack(registry, alt, skipTrack);
        if (exact != null) {
          return exact;
        }
      }
    }

    SampleTrack prefix = findUniqueStrongFuzzyTrack(registry, stem, skipTrack);
    if (prefix != null) {
      return prefix;
    }
    return findUniqueOpenBaseContainment(registry, stem, skipTrack);
  }

  /**
   * Attach {@code sample} to a matching track or create a new one.
   *
   * @return true if a <em>new</em> track was created
   */
  public static boolean attachSample(SampleRegistry registry, Sample sample) {
    if (registry == null || sample == null) {
      return false;
    }
    if (sample.getPath() != null) {
      SampleTrack pathOwner = findTrackOwningPath(registry, sample.getPath(), sample.getDataType());
      if (pathOwner != null) {
        SampleDataManager.preferShorterTrackName(pathOwner, sample.getSampleBase());
        SampleDataManager.sortTrackSamples(pathOwner);
        return false;
      }
    }
    SampleFileNameVariants.FileNameParts parts = partsOf(sample);
    SampleTrack existing = findTrack(registry, sample.getSampleBase(), parts);
    if (existing != null) {
      if (!trackHasPath(existing, sample.getPath())) {
        existing.addSample(sample);
      }
      SampleDataManager.preferShorterTrackName(existing, sample.getSampleBase());
      SampleDataManager.sortTrackSamples(existing);
      return false;
    }
    String trackName = sample.getSampleBase();
    SampleTrack track = new SampleTrack(sample);
    if (trackName != null && !trackName.isBlank()) {
      track.setName(trackName);
      track.setCustomName(null);
    }
    registry.getSampleTracks().add(track);
    registry.getSampleList().add(track.getDisplayName());
    SampleDataManager.sortTrackSamples(track);
    return true;
  }

  /**
   * Re-run mapping across all open samples: move files onto better-matching
   * tracks after the user has renamed individuals. Collapses empty tracks.
   */
  public static RemapResult remapAll(SampleRegistry registry) {
    if (registry == null) {
      return new RemapResult(0, 0, 0);
    }
    int merged = 0;
    registry.beginBatchTrackMutation();
    try {
      // Union tracks that want to merge so A↔B exact renames collapse to one survivor
      // instead of ping-ponging samples in opposite directions.
      Map<SampleTrack, SampleTrack> parent = new java.util.IdentityHashMap<>();
      List<SampleTrack> tracks = new ArrayList<>(registry.getSampleTracks());
      for (SampleTrack track : tracks) {
        if (track == null) {
          continue;
        }
        parent.putIfAbsent(track, track);
        for (Sample sample : track.getSamples()) {
          if (sample == null) {
            continue;
          }
          SampleTrack better = findTrack(
              registry, sample.getSampleBase(), partsOf(sample), track);
          if (better == null || better == track) {
            continue;
          }
          parent.putIfAbsent(better, better);
          union(parent, track, better);
        }
      }
      Set<SampleTrack> emptied = new HashSet<>();
      for (SampleTrack track : tracks) {
        if (track == null) {
          continue;
        }
        SampleTrack root = findRoot(parent, track);
        if (root == null || root == track) {
          continue;
        }
        for (Sample sample : new ArrayList<>(track.getSamples())) {
          if (sample == null) {
            continue;
          }
          track.getSamples().remove(sample);
          if (!trackHasPath(root, sample.getPath())) {
            root.addSample(sample);
          }
          SampleDataManager.preferShorterTrackName(root, sample.getSampleBase());
          merged++;
        }
        emptied.add(track);
        SampleDataManager.sortTrackSamples(root);
      }
      int removed = 0;
      for (SampleTrack track : emptied) {
        if (track.getSamples().isEmpty()) {
          int idx = registry.getTrackIndex(track);
          if (idx >= 0) {
            registry.getSampleTracks().remove(idx);
            if (idx < registry.getSampleList().size()) {
              registry.getSampleList().remove(idx);
            }
            removed++;
          }
        } else {
          SampleDataManager.sortTrackSamples(track);
        }
      }
      int unresolved = countUnresolvedPeers(registry);
      return new RemapResult(merged, unresolved, removed);
    } finally {
      registry.endBatchTrackMutation();
    }
  }

  private static SampleTrack findRoot(Map<SampleTrack, SampleTrack> parent, SampleTrack track) {
    if (track == null || parent == null || !parent.containsKey(track)) {
      return track;
    }
    SampleTrack root = track;
    while (parent.get(root) != null && parent.get(root) != root) {
      root = parent.get(root);
    }
    SampleTrack walk = track;
    while (walk != root) {
      SampleTrack next = parent.get(walk);
      parent.put(walk, root);
      walk = next;
    }
    return root;
  }

  private static void union(Map<SampleTrack, SampleTrack> parent, SampleTrack a, SampleTrack b) {
    SampleTrack ra = findRoot(parent, a);
    SampleTrack rb = findRoot(parent, b);
    if (ra == null || rb == null || ra == rb) {
      return;
    }
    // Prefer the earlier registry track as survivor (stable, avoids ping-pong).
    parent.put(rb, ra);
  }

  private static SampleTrack findExactTrack(
      SampleRegistry registry, String normalizedNeedle, SampleTrack skipTrack) {
    if (normalizedNeedle == null || normalizedNeedle.isEmpty()) {
      return null;
    }
    String needle = normalizedNeedle.toLowerCase(Locale.ROOT);
    for (SampleTrack track : registry.getSampleTracks()) {
      if (track == null || track == skipTrack) {
        continue;
      }
      if (needle.equals(SampleRegistry.normalizeNameKey(track.getDisplayName()).toLowerCase(Locale.ROOT))
          || needle.equals(SampleRegistry.normalizeNameKey(track.getName()).toLowerCase(Locale.ROOT))) {
        return track;
      }
      for (Sample sample : track.getSamples()) {
        if (sample == null) {
          continue;
        }
        if (needle.equals(SampleRegistry.normalizeNameKey(sample.getName()).toLowerCase(Locale.ROOT))
            || needle.equals(
                SampleRegistry.normalizeNameKey(sample.getSampleBase()).toLowerCase(Locale.ROOT))) {
          return track;
        }
      }
    }
    return null;
  }

  /**
   * New stem contains exactly one open {@code sampleBase} as a delimiter-bounded
   * token (or the reverse). Ties → null.
   */
  static SampleTrack findUniqueOpenBaseContainment(
      SampleRegistry registry, String candidateStem, SampleTrack skipTrack) {
    if (registry == null || candidateStem == null || candidateStem.isBlank()) {
      return null;
    }
    String hay = SampleRegistry.normalizeNameKey(candidateStem).toLowerCase(Locale.ROOT);
    if (hay.isEmpty()) {
      return null;
    }
    SampleTrack best = null;
    boolean tied = false;
    Set<String> seenBases = new HashSet<>();
    for (SampleTrack track : registry.getSampleTracks()) {
      if (track == null || track == skipTrack) {
        continue;
      }
      for (String base : openBasesForTrack(track)) {
        String b = base.toLowerCase(Locale.ROOT);
        if (b.length() < MIN_CONTAINMENT_BASE_LENGTH || !seenBases.add(track.getName() + "|" + b)) {
          continue;
        }
        if (hay.equals(b)) {
          continue; // exact handled earlier
        }
        // Full-base nest, or delimiter-bounded suffix of the shorter name inside the
        // longer (study-/run-prefix drift). Same-length peers sharing a mid-id must
        // not merge — that case is a tie only once a third longer stem appears.
        boolean match = containsDelimited(hay, b)
            || containsDelimited(b, hay)
            || (hay.length() > b.length() && delimitedSuffixContainedIn(hay, b))
            || (b.length() > hay.length() && delimitedSuffixContainedIn(b, hay));
        if (!match) {
          continue;
        }
        if (best == null) {
          best = track;
        } else if (best != track) {
          tied = true;
        }
      }
    }
    return tied ? null : best;
  }

  /** Delimiter-bounded containment of {@code needle} inside {@code haystack} (both lowercased). */
  static boolean containsDelimited(String haystack, String needle) {
    if (haystack == null || needle == null || needle.isEmpty() || haystack.length() < needle.length()) {
      return false;
    }
    int from = 0;
    while (from <= haystack.length() - needle.length()) {
      int idx = haystack.indexOf(needle, from);
      if (idx < 0) {
        return false;
      }
      boolean leftOk = idx == 0 || isDelimiter(haystack.charAt(idx - 1));
      int end = idx + needle.length();
      boolean rightOk = end == haystack.length() || isDelimiter(haystack.charAt(end));
      if (leftOk && rightOk) {
        return true;
      }
      from = idx + 1;
    }
    return false;
  }

  /**
   * True if some delimiter-bounded suffix of {@code source} (length ≥
   * {@link #MIN_CONTAINMENT_BASE_LENGTH}) is delimiter-contained in {@code haystack}.
   */
  static boolean delimitedSuffixContainedIn(String haystack, String source) {
    if (haystack == null || source == null || source.length() < MIN_CONTAINMENT_BASE_LENGTH) {
      return false;
    }
    for (int i = 0; i < source.length(); i++) {
      if (i > 0 && !isDelimiter(source.charAt(i - 1))) {
        continue;
      }
      String suffix = source.substring(i);
      if (suffix.length() < MIN_CONTAINMENT_BASE_LENGTH) {
        break;
      }
      if (suffix.equals(source)) {
        continue; // full-string case handled by containsDelimited
      }
      if (containsDelimited(haystack, suffix)) {
        return true;
      }
    }
    return false;
  }

  private static boolean isDelimiter(char c) {
    return c == '.' || c == '_' || c == '-';
  }

  private static Set<String> openBasesForTrack(SampleTrack track) {
    LinkedHashSet<String> bases = new LinkedHashSet<>();
    if (track == null) {
      return bases;
    }
    addBase(bases, track.getDisplayName());
    addBase(bases, track.getName());
    for (Sample sample : track.getSamples()) {
      if (sample == null) {
        continue;
      }
      addBase(bases, sample.getSampleBase());
      addBase(bases, sample.getName());
    }
    return bases;
  }

  private static void addBase(Set<String> bases, String raw) {
    String key = SampleRegistry.normalizeNameKey(raw);
    if (!key.isEmpty()) {
      bases.add(key);
    }
  }

  private static int countUnresolvedPeers(SampleRegistry registry) {
    int count = 0;
    List<SampleTrack> tracks = registry.getSampleTracks();
    for (SampleTrack a : tracks) {
      if (a == null) {
        continue;
      }
      String name = a.getDisplayName();
      SampleTrack other = findTrack(registry, name, null, a);
      if (other != null) {
        count++;
      }
    }
    return count;
  }

  private static SampleTrack findUniqueStrongFuzzyTrack(
      SampleRegistry registry, String candidate, SampleTrack skipTrack) {
    if (candidate == null || candidate.isBlank()) {
      return null;
    }
    String stem = SampleRegistry.normalizeNameKey(candidate);
    if (stem.isEmpty()) {
      return null;
    }
    SampleTrack best = null;
    int bestScore = -1;
    boolean tied = false;
    for (SampleTrack track : registry.getSampleTracks()) {
      if (track == null || track == skipTrack) {
        continue;
      }
      int score = SampleDataManager.scoreTrackAgainstStem(track, stem);
      if (score < SampleDataManager.MIN_FUZZY_TRACK_BIND_SCORE) {
        continue;
      }
      if (score > bestScore) {
        bestScore = score;
        best = track;
        tied = false;
      } else if (score == bestScore && track != best) {
        tied = true;
      }
    }
    return tied ? null : best;
  }

  private static SampleFileNameVariants.FileNameParts partsOf(Sample sample) {
    if (sample == null) {
      return new SampleFileNameVariants.FileNameParts("", "");
    }
    return new SampleFileNameVariants.FileNameParts(
        sample.getSampleBase(), sample.getSharedSuffix());
  }

  private static boolean trackHasPath(SampleTrack track, Path path) {
    if (track == null || path == null) {
      return false;
    }
    String key = path.toAbsolutePath().normalize().toString();
    for (Sample sample : track.getSamples()) {
      if (sample != null && sample.getPath() != null
          && key.equals(sample.getPath().toAbsolutePath().normalize().toString())) {
        return true;
      }
    }
    return false;
  }

  private static SampleTrack findTrackOwningPath(
      SampleRegistry registry, Path path, Sample.DataType type) {
    if (registry == null || path == null) {
      return null;
    }
    String key = path.toAbsolutePath().normalize().toString();
    for (SampleTrack track : registry.getSampleTracks()) {
      if (track == null) {
        continue;
      }
      for (Sample sample : track.getSamples()) {
        if (sample == null || sample.getPath() == null) {
          continue;
        }
        if (type != null && sample.getDataType() != type) {
          continue;
        }
        if (key.equals(sample.getPath().toAbsolutePath().normalize().toString())) {
          return track;
        }
      }
    }
    return null;
  }

}
