package org.baseplayer.io;

import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.baseplayer.MainApp;
import org.baseplayer.components.AppDialog;
import org.baseplayer.samples.SampleTrack;
import org.baseplayer.services.SampleRegistry;
import org.baseplayer.services.ServiceRegistry;

import javafx.stage.FileChooser;
import javafx.stage.FileChooser.ExtensionFilter;
import javafx.stage.Window;

/**
 * Export numeric sample metadata as a TSV that {@link SampleMetadataImporter}
 * can re-import.
 */
public final class SampleMetadataExporter {

  private SampleMetadataExporter() {}

  public static boolean chooseAndExport(Window owner) {
    Window resolved = owner != null ? owner : MainApp.stage;
    SampleRegistry registry = ServiceRegistry.getInstance().getSampleRegistry();
    List<String> fields = registry.getMetadataFieldNames();
    if (fields.isEmpty()) {
      AppDialog.info(
          resolved,
          "No metadata to export",
          "Add or import numeric metadata first, then export.",
          null);
      return false;
    }

    FileChooser chooser = new FileChooser();
    chooser.setTitle("Export Sample Metadata");
    chooser.getExtensionFilters().addAll(
        new ExtensionFilter("TSV (tab-separated)", "*.tsv", "*.txt"),
        new ExtensionFilter("CSV", "*.csv"),
        new ExtensionFilter("All Files", "*.*"));
    chooser.setInitialFileName("sample_metadata.tsv");
    File lastDir = UserPreferences.getLastDirectory("SAMPLE_METADATA");
    if (lastDir != null) {
      try {
        chooser.setInitialDirectory(lastDir);
      } catch (IllegalArgumentException ignored) {
        // Directory unavailable.
      }
    }
    File file = chooser.showSaveDialog(resolved);
    if (file == null) {
      return false;
    }
    UserPreferences.setLastDirectory("SAMPLE_METADATA", file.getParentFile());

    boolean csv = file.getName().toLowerCase(Locale.ROOT).endsWith(".csv");
    try {
      int rows = writeMetadataFile(file, registry, fields, csv);
      AppDialog.info(
          resolved,
          "Sample metadata exported",
          "Wrote " + rows + " sample row(s) (" + fields.size() + " field(s)) to:\n"
              + file.getName(),
          "Re-import with File → Import Sample Metadata…");
      return true;
    } catch (IOException e) {
      AppDialog.info(
          resolved,
          "Export failed",
          "Could not write:\n" + file.getName(),
          e.getMessage());
      return false;
    }
  }

  static int writeMetadataFile(
      File file, SampleRegistry registry, List<String> fields, boolean csv) throws IOException {
    String sep = csv ? "," : "\t";
    try (BufferedWriter writer = Files.newBufferedWriter(file.toPath(), StandardCharsets.UTF_8)) {
      writer.write("sample_name");
      for (String field : fields) {
        writer.write(sep);
        writer.write(field);
      }
      writer.newLine();
      int rows = 0;
      for (SampleTrack track : registry.getSampleTracks()) {
        if (track == null) {
          continue;
        }
        writer.write(track.getDisplayName());
        for (String field : fields) {
          writer.write(sep);
          Double value = track.getMetadataValue(field);
          if (value != null) {
            writer.write(Double.toString(value));
          }
        }
        writer.newLine();
        rows++;
      }
      return rows;
    }
  }

  /** Collect field names currently present (for tests). */
  static List<String> fieldNamesOrEmpty(SampleRegistry registry) {
    return registry == null ? List.of() : new ArrayList<>(registry.getMetadataFieldNames());
  }
}
