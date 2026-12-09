package org.baseplayer.io;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.baseplayer.MainApp;
import org.baseplayer.components.AppDialog;
import org.baseplayer.samples.SampleTrack;
import org.baseplayer.services.SampleRegistry;
import org.baseplayer.services.ServiceRegistry;

import javafx.stage.FileChooser;
import javafx.stage.FileChooser.ExtensionFilter;
import javafx.stage.Window;

/**
 * Import numeric sample metadata from a TSV/CSV with a header row.
 *
 * <pre>
 * sample_name	purity	ploidy
 * ALE8_S18	0.72	2.1
 * BG_ALE4_4	0.95	2.0
 * </pre>
 */
public final class SampleMetadataImporter {

  public record ParsedTable(List<String> fieldNames, List<Row> rows) {}

  public record Row(String sampleName, Map<String, Double> values) {}

  public record ApplyResult(
      int tracksUpdated,
      int fieldsApplied,
      List<String> unmatchedSamples,
      List<String> fieldNames) {}

  private SampleMetadataImporter() {}

  public static ApplyResult chooseAndImport(Window owner) {
    Window resolved = owner != null ? owner : MainApp.stage;
    FileChooser chooser = new FileChooser();
    chooser.setTitle("Import Sample Metadata");
    chooser.getExtensionFilters().addAll(
        new ExtensionFilter("Text / TSV / CSV", "*.txt", "*.tsv", "*.csv"),
        new ExtensionFilter("All Files", "*.*"));
    File lastDir = UserPreferences.getLastDirectory("SAMPLE_METADATA");
    if (lastDir != null) {
      try {
        chooser.setInitialDirectory(lastDir);
      } catch (IllegalArgumentException ignored) {
        // Directory unavailable.
      }
    }
    File file = chooser.showOpenDialog(resolved);
    if (file == null) {
      return null;
    }
    UserPreferences.setLastDirectory("SAMPLE_METADATA", file.getParentFile());

    SampleRegistry registry = ServiceRegistry.getInstance().getSampleRegistry();
    if (registry.getSampleTracks().isEmpty()) {
      AppDialog.info(
          resolved,
          "No samples loaded",
          "Open sample files first, then import a sample metadata table.",
          null);
      return null;
    }

    try {
      ParsedTable table = parseMetadataFile(file.toPath());
      if (table.fieldNames().isEmpty() || table.rows().isEmpty()) {
        AppDialog.info(
            resolved,
            "Empty metadata",
            "No sample/metadata rows found in:\n" + file.getName(),
            "Use a header row: sample_name then numeric columns (tab, comma, or space separated).");
        return null;
      }
      ApplyResult result = applyParsedTable(registry, table);
      AppDialog.info(
          resolved,
          "Sample metadata imported",
          summarize(result, file.getName()),
          unmatchedHint(result));
      return result;
    } catch (IOException e) {
      AppDialog.info(
          resolved,
          "Import failed",
          "Could not read:\n" + file.getName(),
          e.getMessage());
      return null;
    } catch (IllegalArgumentException e) {
      AppDialog.info(
          resolved,
          "Import failed",
          e.getMessage(),
          "First column must be the sample name; remaining columns must be numeric.");
      return null;
    }
  }

  public static ApplyResult applyParsedTable(SampleRegistry registry, ParsedTable table) {
    List<String> unmatched = new ArrayList<>();
    int tracksUpdated = 0;
    int fieldsApplied = 0;
    if (registry == null || table == null) {
      return new ApplyResult(0, 0, List.of(), List.of());
    }
    for (Row row : table.rows()) {
      if (row == null || row.sampleName() == null || row.sampleName().isBlank()) {
        continue;
      }
      SampleTrack track = registry.findTrackMatchingName(row.sampleName());
      if (track == null) {
        unmatched.add(row.sampleName());
        continue;
      }
      if (registry.mergeTrackMetadata(track, row.values())) {
        tracksUpdated++;
        fieldsApplied += row.values().size();
      } else if (!row.values().isEmpty()) {
        // Values already matched — still count as applied for summary clarity.
        tracksUpdated++;
        fieldsApplied += row.values().size();
      }
    }
    return new ApplyResult(
        tracksUpdated, fieldsApplied, List.copyOf(unmatched), List.copyOf(table.fieldNames()));
  }

  public static ParsedTable parseMetadataFile(Path path) throws IOException {
    try (BufferedReader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
      return parseMetadata(reader);
    }
  }

  static ParsedTable parseMetadata(BufferedReader reader) throws IOException {
    List<String> fieldNames = new ArrayList<>();
    List<Row> rows = new ArrayList<>();
    String line;
    boolean headerSeen = false;
    while ((line = reader.readLine()) != null) {
      String trimmed = line.trim();
      if (trimmed.isEmpty() || trimmed.startsWith("#")) {
        continue;
      }
      List<String> cols = splitColumns(trimmed);
      if (cols.isEmpty()) {
        continue;
      }
      if (!headerSeen) {
        headerSeen = true;
        if (cols.size() < 2) {
          throw new IllegalArgumentException(
              "Header needs sample name plus at least one numeric column.");
        }
        for (int i = 1; i < cols.size(); i++) {
          String name = cols.get(i).trim();
          if (name.isEmpty()) {
            throw new IllegalArgumentException("Empty metadata column name in header.");
          }
          fieldNames.add(name);
        }
        continue;
      }
      String sampleName = cols.get(0).trim();
      if (sampleName.isEmpty()) {
        continue;
      }
      Map<String, Double> values = new LinkedHashMap<>();
      for (int i = 0; i < fieldNames.size(); i++) {
        int col = i + 1;
        if (col >= cols.size()) {
          continue;
        }
        String raw = cols.get(col).trim();
        if (raw.isEmpty() || raw.equalsIgnoreCase("NA") || raw.equalsIgnoreCase("null")) {
          continue;
        }
        try {
          values.put(fieldNames.get(i), Double.parseDouble(raw));
        } catch (NumberFormatException e) {
          throw new IllegalArgumentException(
              "Non-numeric value \"" + raw + "\" for sample \"" + sampleName
                  + "\" column \"" + fieldNames.get(i) + "\".");
        }
      }
      if (!values.isEmpty()) {
        rows.add(new Row(sampleName, values));
      }
    }
    if (!headerSeen) {
      throw new IllegalArgumentException("Missing header row.");
    }
    return new ParsedTable(List.copyOf(fieldNames), List.copyOf(rows));
  }

  static List<String> splitColumns(String line) {
    if (line.indexOf('\t') >= 0) {
      return splitOn(line, '\t');
    }
    if (line.indexOf(',') >= 0) {
      return splitOn(line, ',');
    }
    String[] parts = line.trim().split("\\s+");
    List<String> cols = new ArrayList<>(parts.length);
    for (String part : parts) {
      if (!part.isBlank()) {
        cols.add(part);
      }
    }
    return cols;
  }

  private static List<String> splitOn(String line, char sep) {
    List<String> cols = new ArrayList<>();
    int start = 0;
    for (int i = 0; i < line.length(); i++) {
      if (line.charAt(i) == sep) {
        cols.add(line.substring(start, i));
        start = i + 1;
      }
    }
    cols.add(line.substring(start));
    return cols;
  }

  private static String summarize(ApplyResult result, String fileName) {
    return "Updated " + result.tracksUpdated() + " sample(s) ("
        + result.fieldsApplied() + " field value(s)) from:\n" + fileName
        + "\nFields: " + String.join(", ", result.fieldNames());
  }

  private static String unmatchedHint(ApplyResult result) {
    if (result.unmatchedSamples().isEmpty()) {
      return null;
    }
    int n = result.unmatchedSamples().size();
    String preview = String.join(", ",
        result.unmatchedSamples().subList(0, Math.min(8, n)));
    if (n > 8) {
      preview += ", …";
    }
    return n + " unmatched sample name(s): " + preview;
  }
}
