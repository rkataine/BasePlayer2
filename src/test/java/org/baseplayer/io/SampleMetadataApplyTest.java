package org.baseplayer.io;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.baseplayer.samples.Sample;
import org.baseplayer.samples.SampleTrack;
import org.baseplayer.services.SampleRegistry;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javafx.application.Platform;

class SampleMetadataApplyTest {

  @BeforeAll
  static void initJavaFx() {
    try {
      Platform.startup(() -> {});
    } catch (IllegalStateException ignored) {
      // toolkit already started
    }
  }

  @Test
  void applyMatchesByNameMergesAndReportsUnmatched() {
    SampleRegistry registry = new SampleRegistry();
    SampleTrack matched = track(registry, "ALE8_S18");
    matched.setMetadataValue("depth", 40.0);
    track(registry, "Other");

    var table = new SampleMetadataImporter.ParsedTable(
        List.of("purity", "ploidy"),
        List.of(
            new SampleMetadataImporter.Row("ALE8_S18", Map.of("purity", 0.72, "ploidy", 2.1)),
            new SampleMetadataImporter.Row("MISSING", Map.of("purity", 0.1))));

    SampleMetadataImporter.ApplyResult result =
        SampleMetadataImporter.applyParsedTable(registry, table);

    assertEquals(1, result.tracksUpdated());
    assertEquals(List.of("MISSING"), result.unmatchedSamples());
    assertEquals(0.72, matched.getMetadataValue("purity"), 1e-9);
    assertEquals(2.1, matched.getMetadataValue("ploidy"), 1e-9);
    assertEquals(40.0, matched.getMetadataValue("depth"), 1e-9);
  }

  @Test
  void applyOverwritesExistingFieldKeepsOthers() {
    SampleRegistry registry = new SampleRegistry();
    SampleTrack track = track(registry, "S1");
    track.setMetadataValue("purity", 0.5);
    track.setMetadataValue("depth", 20.0);

    var table = new SampleMetadataImporter.ParsedTable(
        List.of("purity"),
        List.of(new SampleMetadataImporter.Row("S1", Map.of("purity", 0.9))));

    SampleMetadataImporter.applyParsedTable(registry, table);

    assertEquals(0.9, track.getMetadataValue("purity"), 1e-9);
    assertEquals(20.0, track.getMetadataValue("depth"), 1e-9);
  }

  @Test
  void exportRoundTripsThroughImporter(@TempDir Path dir) throws Exception {
    SampleRegistry registry = new SampleRegistry();
    SampleTrack a = track(registry, "A");
    a.setMetadataValue("purity", 0.72);
    SampleTrack b = track(registry, "B");
    b.setMetadataValue("purity", 0.95);
    b.setMetadataValue("ploidy", 2.0);

    Path out = dir.resolve("meta.tsv");
    int rows = SampleMetadataExporter.writeMetadataFile(
        out.toFile(), registry, registry.getMetadataFieldNames(), false);
    assertEquals(2, rows);

    String text = Files.readString(out);
    assertTrue(text.startsWith("sample_name\t"));
    assertTrue(text.contains("purity"));
    assertTrue(text.contains("ploidy"));

    var parsed = SampleMetadataImporter.parseMetadataFile(out);
    assertEquals(List.of("purity", "ploidy"), parsed.fieldNames());
    assertEquals(2, parsed.rows().size());
  }

  @Test
  void getMetadataFieldNamesIsOrderedUnion() {
    SampleRegistry registry = new SampleRegistry();
    SampleTrack a = track(registry, "A");
    a.setMetadataValue("purity", 0.1);
    SampleTrack b = track(registry, "B");
    b.setMetadataValue("ploidy", 2.0);
    b.setMetadataValue("purity", 0.2);

    assertEquals(List.of("purity", "ploidy"), registry.getMetadataFieldNames());
    assertNull(a.getMetadataValue("ploidy"));
  }

  private static SampleTrack track(SampleRegistry registry, String name) {
    SampleTrack track = new SampleTrack(new Sample(Path.of(name + ".bam")));
    track.setName(name);
    registry.getSampleTracks().add(track);
    registry.getSampleList().add(name);
    return track;
  }
}
