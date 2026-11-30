package org.baseplayer.analysis.allelecn;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.baseplayer.draw.GenomicCanvas;
import org.baseplayer.io.table.MappedTableColumnMapping;
import org.baseplayer.io.table.MappedTableColumnRole;
import org.baseplayer.io.table.MappedTableData;
import org.baseplayer.io.table.MappedTableReader;
import org.baseplayer.project.ProjectPaths;
import org.baseplayer.project.ProjectSessionState;
import org.baseplayer.samples.Sample;
import org.baseplayer.samples.SampleTrack;

/**
 * Writes allele-CN intervals as ASCAT-compatible allele-CN tables and attaches them to
 * child tracks (same TABLE path as hand-opened ASCAT).
 */
public final class AlleleCnWriter {

  public static final String FILE_SUFFIX = ".allelecn.tsv";

  private AlleleCnWriter() {}

  /** Write allele-CN TSV under the project dir (no track attach). Safe off the FX thread. */
  public static Path writeToProject(SampleTrack track, List<AlleleCnInterval> intervals)
      throws IOException {
    if (track == null) {
      throw new IllegalArgumentException("track required");
    }
    Path dir = ProjectPaths.ensureProjectDirectory();
    String stem = sanitizeFileStem(track.getDisplayName());
    Path out = dir.resolve(stem + FILE_SUFFIX);
    writeTsv(out, intervals != null ? intervals : List.of());
    return out;
  }

  /** Write then attach. Prefer {@link #writeToProject} + {@link #attachQuiet} when attaching on FX. */
  public static Path writeAndAttach(SampleTrack track, List<AlleleCnInterval> intervals)
      throws IOException {
    Path out = writeToProject(track, intervals);
    attachQuiet(track, out);
    return out;
  }

  public static void writeTsv(Path path, List<AlleleCnInterval> intervals) throws IOException {
    List<AlleleCnInterval> sorted = new ArrayList<>(intervals != null ? intervals : List.of());
    sorted.sort(Comparator
        .comparing(AlleleCnInterval::chromosome, String.CASE_INSENSITIVE_ORDER)
        .thenComparingLong(AlleleCnInterval::start1Based)
        .thenComparingLong(AlleleCnInterval::end1Based));
    Files.createDirectories(path.getParent());
    try (BufferedWriter w = Files.newBufferedWriter(path, StandardCharsets.UTF_8)) {
      w.write("chr\tstartpos\tendpos\tnMinor\tnMajor\tgenotype");
      w.newLine();
      for (AlleleCnInterval iv : sorted) {
        if (iv == null) {
          continue;
        }
        w.write(iv.chromosome());
        w.write('\t');
        w.write(Long.toString(iv.start1Based()));
        w.write('\t');
        w.write(Long.toString(iv.end1Based()));
        w.write("\t0\t2\t");
        w.write(iv.genotype());
        w.newLine();
      }
    }
  }

  /** Fixed mapping for files written by {@link #writeTsv}. */
  public static MappedTableColumnMapping fixedMapping() {
    EnumMap<MappedTableColumnRole, Integer> idx = new EnumMap<>(MappedTableColumnRole.class);
    idx.put(MappedTableColumnRole.CHROM, 0);
    idx.put(MappedTableColumnRole.START, 1);
    idx.put(MappedTableColumnRole.END, 2);
    idx.put(MappedTableColumnRole.MINOR_CN, 3);
    idx.put(MappedTableColumnRole.MAJOR_CN, 4);
    idx.put(MappedTableColumnRole.GENOTYPE, 5);
    return new MappedTableColumnMapping(idx, false, true);
  }

  public static void attachQuiet(SampleTrack track, Path tablePath) throws IOException {
    MappedTableData data = MappedTableReader.read(
        tablePath, fixedMapping(), track.getDisplayName());
    removePriorGeneratedTables(track);
    track.addSample(new Sample(tablePath, data));
    ProjectSessionState.get().markDirty();
    GenomicCanvas.update.set(!GenomicCanvas.update.get());
  }

  private static void removePriorGeneratedTables(SampleTrack track) {
    List<Sample> toRemove = new ArrayList<>();
    for (Sample sample : track.getSamples()) {
      if (sample == null || sample.getDataType() != Sample.DataType.TABLE) {
        continue;
      }
      Path path = sample.getPath();
      if (path == null) {
        continue;
      }
      String name = path.getFileName() != null
          ? path.getFileName().toString().toLowerCase(Locale.ROOT)
          : "";
      if (name.endsWith(FILE_SUFFIX)) {
        toRemove.add(sample);
      }
    }
    for (Sample sample : toRemove) {
      track.getSamples().remove(sample);
    }
  }

  private static String sanitizeFileStem(String displayName) {
    String raw = displayName != null && !displayName.isBlank() ? displayName.trim() : "sample";
    String cleaned = raw.replaceAll("[^A-Za-z0-9._-]+", "_");
    if (cleaned.isBlank()) {
      cleaned = "sample";
    }
    return cleaned;
  }

  /** Group intervals by track index. */
  public static Map<Integer, List<AlleleCnInterval>> byTrack(List<AlleleCnInterval> intervals) {
    Map<Integer, List<AlleleCnInterval>> map = new HashMap<>();
    if (intervals == null) {
      return map;
    }
    for (AlleleCnInterval iv : intervals) {
      if (iv == null) {
        continue;
      }
      map.computeIfAbsent(iv.trackIndex(), k -> new ArrayList<>()).add(iv);
    }
    return map;
  }
}
