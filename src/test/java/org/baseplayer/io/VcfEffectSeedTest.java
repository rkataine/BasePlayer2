package org.baseplayer.io;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.util.List;

import org.baseplayer.variant.VcfHeaderFieldDef;
import org.baseplayer.variant.annotation.VariantEffect;
import org.junit.jupiter.api.Test;

class VcfEffectSeedTest {

  @Test
  void snvVcfSeedsPointEffectPalette() {
    VcfManager.VcfData data = new VcfManager.VcfData(
        null,
        new File("/tmp/sample.vcf.gz"),
        "chr",
        List.of(),
        List.of(),
        List.of());
    assertFalse(data.looksStructural());
    assertTrue(data.getObservedEffects().contains(VariantEffect.CODING_MISSENSE));
    assertTrue(data.getObservedEffects().contains(VariantEffect.SPLICE_SITE));
    assertTrue(data.getObservedEffects().contains(VariantEffect.INTERGENIC));
    assertTrue(data.getObservedEffects().contains(VariantEffect.NONCODING_GENE));
  }

  @Test
  void svHeaderSeedsGeneAndIntergenicOnly() {
    VcfHeaderFieldDef svtype = new VcfHeaderFieldDef(
        VcfHeaderFieldDef.Kind.INFO, "SVTYPE", "1", "String", "Type of structural variant");
    VcfManager.VcfData data = new VcfManager.VcfData(
        null,
        new File("/tmp/sample.vcf.gz"),
        "chr",
        List.of(svtype),
        List.of(),
        List.of());
    assertTrue(data.looksStructural());
    assertTrue(data.getObservedEffects().contains(VariantEffect.NONCODING_GENE));
    assertTrue(data.getObservedEffects().contains(VariantEffect.INTERGENIC));
    assertFalse(data.getObservedEffects().contains(VariantEffect.CODING_MISSENSE));
  }

  @Test
  void svFilenameSeedsGeneAndIntergenic() {
    VcfManager.VcfData data = new VcfManager.VcfData(
        null,
        new File("/tmp/tumor.manta.sv.vcf.gz"),
        "chr",
        List.of(),
        List.of(),
        List.of());
    assertTrue(data.looksStructural());
    assertTrue(data.getObservedEffects().contains(VariantEffect.NONCODING_GENE));
    assertTrue(data.getObservedEffects().contains(VariantEffect.INTERGENIC));
    assertFalse(data.getObservedEffects().contains(VariantEffect.INTRONIC));
  }
}
