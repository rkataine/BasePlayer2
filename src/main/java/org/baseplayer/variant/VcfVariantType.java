package org.baseplayer.variant;

/**
 * VCF variant type classification.
 */
public enum VcfVariantType {
    /** Single nucleotide variant */
    SNV,
    
    /** Insertion */
    INSERTION,
    
    /** Deletion */
    DELETION,
    
    /** Multiple nucleotide variant (MNV) */
    MNV,
    
    /** Structural variant - deletion */
    SV_DELETION,
    
    /** Structural variant - insertion */
    SV_INSERTION,
    
    /** Structural variant - duplication */
    SV_DUPLICATION,
    
    /** Structural variant - inversion */
    SV_INVERSION,
    
    /** Structural variant - translocation */
    SV_TRANSLOCATION,
    
    /** Structural variant - breakend */
    SV_BREAKEND,
    
    /** Complex or unknown variant type */
    COMPLEX,

    /**
     * Copy-number segment ({@code <CNV>} / {@code SVTYPE=CNV}) when gain/loss/neutral
     * cannot be determined.
     */
    SV_CNV,

    /** Copy-number gain / amplification ({@code TCN_EM > 2} or positive logR). */
    SV_CNV_GAIN,

    /** Copy-number loss ({@code TCN_EM < 2} or negative logR). */
    SV_CNV_LOSS,

    /** Copy-neutral segment ({@code TCN_EM == 2} or near-zero logR). */
    SV_CNV_NEUTRAL
}
