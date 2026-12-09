package org.baseplayer.samples;

import java.io.Closeable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.baseplayer.samples.alignment.AlignmentFile;

/**
 * Represents an individual (person/sample) in the sample tracks panel.
 * Contains a name/ID and a flat list of {@link Sample} data files
 * (BAM, BED, VCF, etc.) — all treated equally under this individual.
 * The individual's name is what is visible in the track header.
 */
@SuppressWarnings("this-escape")
public class SampleTrack implements Closeable {

  /** How companion BigWig signals share the sample row. */
  public enum SignalLayout {
    /** All BigWigs paint the full row with transparency (BAM stays behind). */
    OVERLAY,
    /** BigWigs get equal-height vertical lanes. */
    STACK
  }

  private String name;
  private String customName;
  private final List<Sample> samples = new ArrayList<>();
  private SignalLayout signalLayout = SignalLayout.OVERLAY;
  /**
   * When false, the track is loaded but omitted from drawing/analysis
   * (independent of sample-group inclusion).
   */
  private boolean includedInProject = true;
  /** Numeric sample annotations (e.g. purity); insertion order preserved. */
  private final LinkedHashMap<String, Double> metadata = new LinkedHashMap<>();
  /**
   * Index in {@link org.baseplayer.services.SampleRegistry#getSampleTracks()}, or -1.
   * Maintained by the registry for O(1) lookups (avoids {@code indexOf} on hot paths).
   */
  private volatile int registryIndex = -1;

  /**
   * Create a track for an individual with an initial data file.
   * The track name defaults to the first sample's name.
   */
  public SampleTrack(Sample initialSample) {
    this.name = initialSample.getName();
    addSample(initialSample);
  }

  /**
   * Create a track for an individual with an explicit name.
   */
  public SampleTrack(String name) {
    this.name = name;
  }

  // ── Name ──

  /** Get the display name (custom name if set, otherwise individual name). */
  public String getDisplayName() {
    return customName != null ? customName : name;
  }

  /** Set a custom display name for this individual. */
  public void setCustomName(String name) { this.customName = name; }

  /** Get the raw name. */
  public String getName() { return name; }

  /** Set the raw name. */
  public void setName(String name) { this.name = name; }

  /** Live index in the sample-track list, or {@code -1} when not registered. */
  public int getRegistryIndex() {
    return registryIndex;
  }

  /** Called by {@link org.baseplayer.services.SampleRegistry} when the track list changes. */
  public void setRegistryIndex(int index) {
    this.registryIndex = index;
  }

  // ── Sample groups (a track may belong to several) ──

  /** Ordered group ids for sidebar accent bars; empty = ungrouped. */
  private final LinkedHashSet<Integer> groupIds = new LinkedHashSet<>();

  /** First group id, or {@code -1} if ungrouped. */
  public int getGroupId() {
    return groupIds.isEmpty() ? -1 : groupIds.iterator().next();
  }

  /** All group memberships in sidebar bar order. */
  public List<Integer> getGroupIds() {
    return List.copyOf(groupIds);
  }

  public boolean isInGroup(int groupId) {
    return groupId >= 0 && groupIds.contains(groupId);
  }

  /** Replace membership with a single group ({@code groupId < 0} clears). */
  public void setGroupId(int groupId) {
    groupIds.clear();
    if (groupId >= 0) {
      groupIds.add(groupId);
    }
  }

  /** Replace membership with the given group ids (order preserved; negatives ignored). */
  public void setGroupIds(Iterable<Integer> ids) {
    groupIds.clear();
    if (ids == null) {
      return;
    }
    for (Integer id : ids) {
      if (id != null && id >= 0) {
        groupIds.add(id);
      }
    }
  }

  public void addGroupId(int groupId) {
    if (groupId >= 0) {
      groupIds.add(groupId);
    }
  }

  public void removeGroupId(int groupId) {
    groupIds.remove(groupId);
  }

  public boolean hasGroup() {
    return !groupIds.isEmpty();
  }

  public void clearGroup() {
    groupIds.clear();
  }

  // ── Fixed tags (trio / marker roles; multi-tag allowed) ──

  private final EnumSet<SampleTag> tags = EnumSet.noneOf(SampleTag.class);

  public Set<SampleTag> getTags() {
    return tags.isEmpty() ? Set.of() : EnumSet.copyOf(tags);
  }

  public boolean hasTag(SampleTag tag) {
    return tag != null && tags.contains(tag);
  }

  public boolean hasAnyTag() {
    return !tags.isEmpty();
  }

  public void setTags(Set<SampleTag> next) {
    tags.clear();
    if (next != null) {
      for (SampleTag tag : next) {
        if (tag != null) {
          tags.add(tag);
        }
      }
    }
  }

  public void addTag(SampleTag tag) {
    if (tag != null) {
      tags.add(tag);
    }
  }

  public void removeTag(SampleTag tag) {
    if (tag != null) {
      tags.remove(tag);
    }
  }

  public void toggleTag(SampleTag tag) {
    if (tag == null) {
      return;
    }
    if (tags.contains(tag)) {
      tags.remove(tag);
    } else {
      tags.add(tag);
    }
  }

  public void clearTags() {
    tags.clear();
  }

  // ── Signal layout (BigWig companions) ──

  public SignalLayout getSignalLayout() {
    return signalLayout;
  }

  public void setSignalLayout(SignalLayout layout) {
    this.signalLayout = layout != null ? layout : SignalLayout.OVERLAY;
  }

  // ── Project inclusion (hide without removing) ──

  /** When false, omitted from drawing/analysis; track stays loaded. */
  public boolean isIncludedInProject() {
    return includedInProject;
  }

  public void setIncludedInProject(boolean included) {
    this.includedInProject = included;
  }

  // ── Numeric metadata ──

  /** Unmodifiable view of numeric annotations (field → value). */
  public Map<String, Double> getMetadata() {
    return Collections.unmodifiableMap(metadata);
  }

  public Double getMetadataValue(String field) {
    if (field == null || field.isBlank()) {
      return null;
    }
    return metadata.get(field.trim());
  }

  /** Set or clear ({@code null}) a numeric field. Blank field names are ignored. */
  public void setMetadataValue(String field, Double value) {
    if (field == null || field.isBlank()) {
      return;
    }
    String key = field.trim();
    if (value == null) {
      metadata.remove(key);
    } else {
      metadata.put(key, value);
    }
  }

  /** Replace all metadata (null clears). */
  public void setMetadata(Map<String, Double> values) {
    metadata.clear();
    if (values == null) {
      return;
    }
    for (Map.Entry<String, Double> entry : values.entrySet()) {
      if (entry.getKey() == null || entry.getKey().isBlank() || entry.getValue() == null) {
        continue;
      }
      metadata.put(entry.getKey().trim(), entry.getValue());
    }
  }

  public void clearMetadata() {
    metadata.clear();
  }

  // ── Samples (data files) ──

  /** Get all data files under this individual. */
  public List<Sample> getSamples() { return samples; }

  /** Add a data file to this individual. */
  public void addSample(Sample sample) {
    sample.setTrack(this);
    samples.add(sample);
  }

  /** Remove and close a data file by index. */
  public void removeSample(int index) {
    if (index < 0 || index >= samples.size()) return;
    Sample sample = samples.get(index);
    try {
      sample.close();
    } catch (IOException e) {
      System.err.println("Error closing sample: " + e.getMessage());
    }
    samples.remove(index);
    sample.setTrack(null);
  }

  /** Get the number of data files. */
  public int getSampleCount() { return samples.size(); }

  // ── Convenience accessors ──

  /** Already-open BAM only — never opens an index (use {@link Sample#ensureOpen()} explicitly). */
  public AlignmentFile getFirstBam() {
    for (Sample s : samples) {
      if (s.getDataType() == Sample.DataType.BAM && s.getBamFile() != null) {
        return s.getBamFile();
      }
    }
    return null;
  }

  public boolean hasBamSample() {
    for (Sample s : samples) {
      if (s.getDataType() == Sample.DataType.BAM) {
        return true;
      }
    }
    return false;
  }

  /** Whether any sample in this track has methylation data. */
  public boolean hasMethylationData() {
    for (Sample s : samples) {
      if (s.isMethylationData()) return true;
    }
    return false;
  }

  /** Whether any sample in this track has haplotype data. */
  public boolean hasHaplotypeData() {
    for (Sample s : samples) {
      if (s.isHaplotypeData()) return true;
    }
    return false;
  }

  /** Whether any sample in this track is visible. */
  public boolean isVisible() {
    for (Sample s : samples) {
      if (s.visible) return true;
    }
    return !samples.isEmpty(); // default visible if has samples
  }

  @Override
  public void close() throws IOException {
    for (Sample sample : samples) {
      sample.close();
      sample.setTrack(null);
    }
    samples.clear();
  }
}
