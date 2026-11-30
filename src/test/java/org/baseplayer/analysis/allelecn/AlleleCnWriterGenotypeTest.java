package org.baseplayer.analysis.allelecn;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.List;

import org.baseplayer.io.table.MappedTableColumnMapping;
import org.baseplayer.io.table.MappedTableColumnRole;
import org.baseplayer.io.table.MappedTableData;
import org.baseplayer.io.table.MappedTableReader;
import org.baseplayer.io.table.MappedTableRow;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AlleleCnWriterGenotypeTest {

  @TempDir
  Path tempDir;

  @Test
  void writeAndReadRoundTripWithGenotype() throws Exception {
    Path out = tempDir.resolve("child.allelecn.tsv");
    AlleleCnWriter.writeTsv(out, List.of(
        new AlleleCnInterval(0, "1", 100, 200, AlleleCnInterval.GT_AA),
        new AlleleCnInterval(0, "1", 300, 400, AlleleCnInterval.GT_BB),
        new AlleleCnInterval(0, "2", 50, 60, AlleleCnInterval.GT_UNKNOWN)));

    String text = Files.readString(out);
    assertTrue(text.startsWith("chr\tstartpos\tendpos\tnMinor\tnMajor\tgenotype\n"));
    assertTrue(text.contains("\t0\t2\tAA\n"));
    assertTrue(text.contains("\t0\t2\tBB\n"));
    assertTrue(text.contains("\t0\t2\t?\n"));

    MappedTableData data = MappedTableReader.read(out, AlleleCnWriter.fixedMapping(), "child");
    assertTrue(data.hasAlleleCn());
    assertEquals(3, data.getRows().size());
    MappedTableRow first = data.getRows().get(0);
    assertEquals(0.0, first.minorCn());
    assertEquals(2.0, first.majorCn());
    assertEquals("AA", first.genotype());
    assertEquals("BB", data.getRows().get(1).genotype());
    assertEquals("?", data.getRows().get(2).genotype());
  }

  @Test
  void ascatWithoutGenotypeStillMaps() throws Exception {
    Path ascat = tempDir.resolve("plain.ascat.tsv");
    Files.writeString(ascat, """
        chr\tstartpos\tendpos\tnMinor\tnMajor
        1\t10\t20\t0\t2
        1\t30\t40\t1\t1
        """);

    MappedTableColumnMapping mapping = MappedTableColumnMapping.autoDetect(
        new String[] {"chr", "startpos", "endpos", "nMinor", "nMajor"});
    assertTrue(mapping.hasAlleleCn());
    assertNull(mapping.indexOf(MappedTableColumnRole.GENOTYPE));

    MappedTableData data = MappedTableReader.read(ascat, mapping, "s1");
    assertEquals(2, data.getRows().size());
    assertNull(data.getRows().get(0).genotype());
    assertEquals(0.0, data.getRows().get(0).minorCn());
    assertEquals(2.0, data.getRows().get(0).majorCn());
  }

  @Test
  void autoDetectGuessesGenotypeHeader() {
    MappedTableColumnMapping mapping = MappedTableColumnMapping.autoDetect(
        new String[] {"chr", "startpos", "endpos", "nMinor", "nMajor", "genotype"});
    assertEquals(5, mapping.indexOf(MappedTableColumnRole.GENOTYPE));
    assertTrue(mapping.hasAlleleCn());
  }

  @Test
  void genotypeAloneIsNotPayload() {
    EnumMap<MappedTableColumnRole, Integer> idx = new EnumMap<>(MappedTableColumnRole.class);
    idx.put(MappedTableColumnRole.CHROM, 0);
    idx.put(MappedTableColumnRole.START, 1);
    idx.put(MappedTableColumnRole.END, 2);
    idx.put(MappedTableColumnRole.GENOTYPE, 3);
    MappedTableColumnMapping mapping = new MappedTableColumnMapping(idx, false, true);
    assertTrue(mapping.hasRequired());
    assertTrue(!mapping.hasPayload());
  }
}
