package org.baseplayer.io;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.StringReader;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class SampleMetadataImporterTest {

  @Test
  void parseTsvHeaderAndNumericRows() throws Exception {
    String text = """
        sample_name\tpurity\tploidy
        ALE8_S18\t0.72\t2.1
        BG_ALE4_4\t0.95\t2.0
        # comment
        """;
    var table = SampleMetadataImporter.parseMetadata(new BufferedReader(new StringReader(text)));
    assertEquals(List.of("purity", "ploidy"), table.fieldNames());
    assertEquals(2, table.rows().size());
    assertEquals("ALE8_S18", table.rows().get(0).sampleName());
    assertEquals(0.72, table.rows().get(0).values().get("purity"), 1e-9);
    assertEquals(2.1, table.rows().get(0).values().get("ploidy"), 1e-9);
  }

  @Test
  void parseSkipsBlankAndNaCells() throws Exception {
    String text = """
        sample,purity,depth
        S1,0.5,NA
        S2,,30
        """;
    var table = SampleMetadataImporter.parseMetadata(new BufferedReader(new StringReader(text)));
    assertEquals(Map.of("purity", 0.5), table.rows().get(0).values());
    assertEquals(Map.of("depth", 30.0), table.rows().get(1).values());
  }

  @Test
  void parseRejectsNonNumeric() {
    String text = """
        sample\tpurity
        S1\thigh
        """;
    assertThrows(IllegalArgumentException.class, () ->
        SampleMetadataImporter.parseMetadata(new BufferedReader(new StringReader(text))));
  }

  @Test
  void splitColumnsPrefersTabsThenCommas() {
    assertEquals(List.of("a", "b", "c"), SampleMetadataImporter.splitColumns("a\tb\tc"));
    assertEquals(List.of("a", "b", "c"), SampleMetadataImporter.splitColumns("a,b,c"));
    assertTrue(SampleMetadataImporter.splitColumns("a b c").size() == 3);
  }
}
