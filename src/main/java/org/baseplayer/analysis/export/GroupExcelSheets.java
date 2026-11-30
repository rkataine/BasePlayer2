package org.baseplayer.analysis.export;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Predicate;

import org.baseplayer.io.VariantTableExcelWriter.SheetSource;
import org.baseplayer.samples.SampleGroup;
import org.baseplayer.services.SampleRegistry;
import org.baseplayer.services.ServiceRegistry;

/**
 * Shared “one Excel tab per {@link SampleGroup}” helper for Point/SV and Signal exports.
 */
public final class GroupExcelSheets {

  private GroupExcelSheets() {}

  /**
   * @param usedNamesLower lower-case sheet names already taken (mutated)
   * @param buildSheet     (uniqueSheetName, group) → sheet, or null to skip
   */
  public static List<SheetSource> forEachSampleGroup(
      Set<String> usedNamesLower,
      BiFunction<String, SampleGroup, SheetSource> buildSheet) {
    List<SheetSource> out = new ArrayList<>();
    if (buildSheet == null) {
      return out;
    }
    Set<String> used = usedNamesLower != null ? usedNamesLower : new HashSet<>();
    SampleRegistry registry = ServiceRegistry.getInstance().getSampleRegistry();
    List<SampleGroup> groups = registry != null ? registry.getSampleGroups() : List.of();
    if (groups == null || groups.isEmpty()) {
      return out;
    }
    for (SampleGroup group : groups) {
      if (group == null || !group.isIncludedInProject()) {
        continue;
      }
      String sheetName = uniqueGroupSheetName(group.getName(), used);
      used.add(sheetName.toLowerCase(Locale.ROOT));
      SheetSource sheet = buildSheet.apply(sheetName, group);
      if (sheet != null) {
        out.add(sheet);
      }
    }
    return out;
  }

  public static String uniqueGroupSheetName(String groupName, Set<String> usedLower) {
    String base = (groupName != null && !groupName.isBlank()) ? groupName.trim() : "Group";
    if (usedLower != null && usedLower.contains(base.toLowerCase(Locale.ROOT))) {
      base = "Group - " + base;
    }
    String candidate = base;
    int n = 2;
    while (usedLower != null && usedLower.contains(candidate.toLowerCase(Locale.ROOT))) {
      candidate = base + " (" + n++ + ")";
    }
    // Excel sheet name limit
    if (candidate.length() > 31) {
      candidate = candidate.substring(0, 31);
    }
    return candidate;
  }

  /** Sample display names belonging to {@code group}. */
  public static Set<String> sampleNamesInGroup(SampleGroup group) {
    Set<String> names = new HashSet<>();
    if (group == null) {
      return names;
    }
    SampleRegistry registry = ServiceRegistry.getInstance().getSampleRegistry();
    for (var track : registry.getTracksInGroup(group.getId())) {
      if (track == null) {
        continue;
      }
      String name = track.getDisplayName();
      if (name != null && !name.isBlank()) {
        names.add(name);
      }
    }
    return names;
  }

  public static Predicate<String> sampleNameInGroup(SampleGroup group) {
    Set<String> names = sampleNamesInGroup(group);
    return name -> name != null && names.contains(name);
  }
}
