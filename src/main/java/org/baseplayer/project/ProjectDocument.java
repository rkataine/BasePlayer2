package org.baseplayer.project;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Live session document (SSOT) and project JSON schema.
 *
 * <p>The app mutates one instance held by {@link ProjectSessionState}. Save deep-copies
 * and serializes it; load replaces it and rebuilds ephemeral runtime (handles, caches, FX)
 * via {@link SessionRuntime}.
 *
 * <h2>Adding a new durable setting</h2>
 * <ol>
 *   <li>Add a public field on this class or a nested spec (Gson persists it automatically).</li>
 *   <li>Bind the UI control to write that field and call {@link ProjectSessionState#markDirty()}.</li>
 *   <li>If a runtime service needs the value, read it from the live document (or derive a working
 *       object from it on apply) — do not keep a divergent second copy.</li>
 *   <li>No new save/load scrape code is required unless you introduce a non-Gson type.</li>
 * </ol>
 *
 * <p>Ephemeral state (open BAM/VCF handles, {@code VariantList} caches, FX canvases) must not
 * be stored here.
 */
public class ProjectDocument {

  public int schemaVersion = 4;
  public String name;

  /**
   * How to treat 2-sample VCFs (tumor+normal vs keep both columns).
   * Values: {@code UNSET}, {@code SOMATIC}, {@code NOT_SOMATIC}.
   */
  public String somaticSampleMode = "UNSET";
  /**
   * Optional tumor-name pattern for somatic 2-column VCFs. Same {@code *} wildcard
   * rules as the sample filter (literal substring when no {@code *}). Empty = use
   * built-in name cues only.
   */
  public String somaticTumorNamePattern = "";
  /**
   * Optional normal/parental-name pattern for somatic 2-column VCFs (e.g. {@code BG}
   * when parentals are named {@code BG_…}). Same {@code *} wildcard rules as the
   * sample filter. Empty = use tumor pattern / built-in cues only.
   */
  public String somaticNormalNamePattern = "";

  public GenomeSpec genome = new GenomeSpec();
  /**
   * Legacy field; draw settings (read height, coverage, …) are user-global via
   * {@link org.baseplayer.io.Settings} and are no longer restored from project JSON.
   * New saves keep this empty.
   */
  public Map<String, Object> settings = new LinkedHashMap<>();
  public UiSpec ui = new UiSpec();
  public VariantFilterSpec variantFilter = new VariantFilterSpec();
  /**
   * Local population-frequency control VCF (e.g. gnomAD sites). AF values live on
   * chromosome caches; this path is reopened so the Control Files tab can re-filter
   * without re-annotating when the cache already has matching AFs.
   */
  public ControlFilesSpec controlFiles = new ControlFilesSpec();
  public ViewportSpec sampleViewport = new ViewportSpec();
  public ViewportSpec featureViewport = new ViewportSpec();
  public SampleFilterSpec sampleFilter = new SampleFilterSpec();
  public List<StackSpec> stacks = new ArrayList<>();
  /** Named sample groups (sidebar colors); membership is on {@link SampleTrackSpec#groupIds}. */
  public List<SampleGroupSpec> sampleGroups = new ArrayList<>();
  /** Analysis Manager Signal settings (+ mirror of included sample groups). */
  public AnalysisComparisonSpec analysisComparison = new AnalysisComparisonSpec();
  public List<SampleTrackSpec> sampleTracks = new ArrayList<>();
  /**
   * Per-VCF registry metadata so project restore can rebuild {@code VcfData}/
   * {@code VariantLoader} without HTSJDK open or mate rescans. Mate payloads live
   * in {@code .bpcache}; this block holds header samples, mapping, and flags.
   */
  public List<VcfMetaSpec> vcfMetas = new ArrayList<>();
  /**
   * Wide matrix files (gene/region keys + sample columns) reopened after sample tracks.
   * Values are not stored — the file is re-parsed with the saved open options.
   */
  public List<MatrixSpec> matrices = new ArrayList<>();
  /** Legacy top-level VCF list; new saves omit this and nest VCFs under samples. */
  @Deprecated
  public List<PathSpec> vcfs;
  public List<FeatureTrackSpec> featureTracks = new ArrayList<>();

  public static class GenomeSpec {
    public String id;
    public String annotation;
  }

  public static class UiSpec {
    public boolean darkMode = true;
    public boolean maneOnly = true;
    /** Vertical main split (gene / feature / sample) divider positions. */
    public List<Double> mainSplitDividers;
    /** Shared horizontal sidebar width ratio (gene, feature, sample sidebars). */
    public Double sidebarDivider;
    /** Horizontal multi-column content divider positions. */
    public List<Double> columnDividers;
  }

  /** Shared session-available types (observed in VCF/cache) + nested point/SV filter slices. */
  public static class VariantFilterSpec {
    public List<String> availableTypes = new ArrayList<>();
    public List<String> availableEffects = new ArrayList<>();

    public ClassFilterSpec point = new ClassFilterSpec();
    public ClassFilterSpec sv = new ClassFilterSpec();

    // Legacy flat fields (schema v1). Read on restore when point/sv are empty.
    public double minQuality;
    public int minDepth;
    public double minAlleleFraction;
    public double maxAlleleFraction = 1.0;
    public boolean cancerGenesOnly;
    public int minSharedSamples = 1;
    public int maxSharedSamples = Integer.MAX_VALUE;
    public boolean geneLevel;
    public int comparisonWindowBp;
    public List<String> allowedTypes = new ArrayList<>();
    public List<String> allowedEffects = new ArrayList<>();
    public Map<String, String> infoFieldFilters = new LinkedHashMap<>();
    public Map<String, String> formatFieldFilters = new LinkedHashMap<>();
    public List<String> allowedFilterValues = new ArrayList<>();
    public List<String> excludedFilterValues = new ArrayList<>();
  }

  /** Per-class (point vs structural) filter + sample-comparison settings. */
  public static class ClassFilterSpec {
    public double minQuality;
    public int minDepth;
    public double minAlleleFraction;
    public double maxAlleleFraction = 1.0;
    public boolean cancerGenesOnly;
    public long minSvLengthBp;
    public long maxSvLengthBp = Long.MAX_VALUE;
    public int minSharedSamples = 1;
    public int maxSharedSamples = Integer.MAX_VALUE;
    public boolean geneLevel;
    public int comparisonWindowBp;
    /** {@code ALL} or {@code ANY} for multi-group present/genotype roles. */
    public String presentMatchMode;
    /** Active group roles ({@link GroupRoleSpec}); IGNORE roles are omitted. */
    public List<GroupRoleSpec> groupRoles = new ArrayList<>();
    public List<String> allowedTypes = new ArrayList<>();
    public List<String> allowedEffects = new ArrayList<>();
    public Map<String, String> infoFieldFilters = new LinkedHashMap<>();
    public Map<String, String> formatFieldFilters = new LinkedHashMap<>();
    public List<String> allowedFilterValues = new ArrayList<>();
    public List<String> excludedFilterValues = new ArrayList<>();
    /** Display-time population AF filter (does not affect VCF load cache keys). */
    public boolean filterByControlAf;
    public double maxControlAf = 0.01;
    /** Optional display-time ClinVar significance filter. */
    public boolean filterByClinVarSignificance;
    /**
     * Allowed ClinVar significance buckets when filtering
     * (comma-separated: {@code PATHOGENIC,VUS,BENIGN,OTHER}).
     */
    public String clinVarSignificanceClasses;
    /** @deprecated prefer {@link #filterByClinVarSignificance} */
    @Deprecated
    public boolean filterRequireClinVar;
    /** @deprecated prefer {@link #clinVarSignificanceClasses} */
    @Deprecated
    public boolean filterPathogenicClinVar;
  }

  /** Control Files tab: local gnomAD/control VCF path + pop-freq filter toggles. */
  public static class ControlFilesSpec {
    /** Absolute path to bgzipped+tabix point-allele control VCF, or null/blank when unused. */
    public String controlVcfPath;
    public boolean filterByControlAf;
    public double maxControlAf = 0.01;
    /**
     * Selected control populations as a comma-separated list of INFO suffixes
     * (e.g. {@code global,fin,nfe}). {@code global} = {@code AF}/{@code AC}/{@code AN}.
     * Legacy single values such as {@code fin} are still accepted.
     */
    public String controlPopulation;
    /**
     * Absolute path to bgzipped+tabix SV control VCF (symbolic {@code <DEL>}/{@code <DUP>}…),
     * or null/blank when unused. Independent of {@link #controlVcfPath}.
     */
    public String svControlVcfPath;
    public boolean svFilterByControlAf;
    public double svMaxControlAf = 0.01;
    /** Selected SV-control populations (same encoding as {@link #controlPopulation}). */
    public String svControlPopulation;
    /** Breakpoint match window in bp for SV control matching (default 50). */
    public int svBreakpointWindowBp = 50;
    /** When true, SV control hits must share a compatible SVTYPE (default true). */
    public boolean svRequireSameType = true;
    /** Absolute path to bgzipped+tabix ClinVar VCF, or null/blank when unused. */
    public String clinVarVcfPath;
    /** Optional display-time ClinVar significance filter (annotation always runs on Apply). */
    public boolean filterByClinVarSignificance;
    /**
     * Allowed ClinVar significance buckets when filtering
     * (comma-separated: {@code PATHOGENIC,VUS,BENIGN,OTHER}).
     */
    public String clinVarSignificanceClasses;
    /** @deprecated prefer {@link #filterByClinVarSignificance} */
    @Deprecated
    public boolean filterRequireClinVar;
    /** @deprecated prefer {@link #clinVarSignificanceClasses} */
    @Deprecated
    public boolean filterPathogenicClinVar;
  }

  /**
   * Comparison role keyed by fixed {@link org.baseplayer.samples.SampleTag} name.
   * Legacy docs may still use {@link #groupId}; loaders map those away.
   */
  public static class GroupRoleSpec {
    /** Legacy: sample-group id. Prefer {@link #tag}. */
    public int groupId = Integer.MIN_VALUE;
    /** Fixed tag name ({@code MOTHER}, {@code CHILD}, …). */
    public String tag;
    public String role;
  }

  /** One named Signal dataset (Analysis tab) for project save/load. */
  public static class SignalDatasetSpec {
    public String id;
    public String displayName;
    public String signalValueKind;
    public List<String> trackNames = new ArrayList<>();
    /** Nested settings for this dataset (same fields as legacy flat block). */
    public AnalysisComparisonSpec settings = new AnalysisComparisonSpec();
  }

  /** Analysis Manager Signal settings. Group ids mirror included sample groups. */
  public static class AnalysisComparisonSpec {
    public List<Integer> participatingGroupIds = new ArrayList<>();
    public Integer baselineGroupId;

    /** Named Signal datasets (multi-tab). Empty → use legacy flat fields below. */
    public List<SignalDatasetSpec> signalDatasets = new ArrayList<>();
    /** Active dataset id when {@link #signalDatasets} is non-empty. */
    public String activeSignalDatasetId;

    public String signalValueKind;
    public String comparisonUnit;
    public String genomicScope;
    public String valueAggregation;
    public String bigWigCompanionRule;
    public String bigWigNameContains;
    public Integer windowBp;
    public Boolean requireBedScores;

    public Boolean thresholdsEnabled;
    /** When null on load, inferred: minAbsLog2Fc &gt; 0 → on (legacy projects). */
    public Boolean useMinAbsLog2Fc;
    /** When null on load, defaults to true (q filter is the default cutoff). */
    public Boolean useMaxQ;
    /** When null on load, inferred: minNPerGroup &gt; 1 → on (legacy projects). */
    public Boolean useMinNPerGroup;
    public Double minAbsLog2Fc;
    public Double maxQ;
    public Integer minNPerGroup;
    public Integer maxRows;
    public Boolean showUpDifferences;
    public Boolean showDownDifferences;
    public Boolean showSimilarDifferences;
    public Boolean showOnAggregate;
    /** {@link org.baseplayer.analysis.groupstat.GroupStatTest} name; null = AUTO. */
    public String groupStatTest;
    /** {@link org.baseplayer.analysis.EffectMode} name; null = AUTO. */
    public String effectMode;
    /** Drop features with mean below this before testing; 0 = off. */
    public Double minMeanPrefilter;

    // --- Signal value thresholds (annotation Filters) ---
    public Boolean valueThresholdsEnabled;
    public Double valueMin;
    public Double valueMax;
    public Double valueMiddle;
    public Double valueMinAbsFromMiddle;
    public Integer valueMaxRows;

    // --- Signal Sample Comparison ---
    public Integer signalMinSharedSamples;
    /** Null or omitted = unlimited. */
    public Integer signalMaxSharedSamples;
    public Boolean signalGeneLevel;
    public Integer signalComparisonWindowBp;
    /** {@link org.baseplayer.variant.VariantFilter.PresentMatchMode} name. */
    public String signalPresentMatchMode;
    public List<GroupRoleSpec> signalTagRoles = new ArrayList<>();
    /**
     * Allele-CN event types kept in annotation / Sample Comparison
     * ({@code GAIN}, {@code LOSS}, {@code LOH}). Null/empty on load → all three.
     */
    public List<String> signalAllowedEventDirections = new ArrayList<>();
  }

  public static class SampleGroupSpec {
    public int id;
    public String name;
    public String color;
    /**
     * When false, the group is defined but omitted from drawing/analysis.
     * Null on load means included (legacy projects).
     */
    public Boolean includedInProject;
    /**
     * Legacy parental track name; ignored on write. Kept for load migration only.
     */
    public String parentalTrackName;
    /**
     * Legacy parent sample-group id; {@code -1} = flat. Used only to merge subgroups on load.
     */
    public int parentGroupId = -1;
  }

  public static class ViewportSpec {
    public int first = -1;
    public int last = -1;
    public double rowHeight;
    public double scroll;
    public double masterBandHeight;
    /**
     * Master aggregate band (density + visible-range slider). Null = legacy default
     * (samples on, features off).
     */
    public Boolean masterAggregatesEnabled;
  }

  public static class SampleFilterSpec {
    public String query = "";
    public String focusedGene;
  }

  public static class StackSpec {
    public String chromosome;
    public double viewStart;
    public double viewEnd;
  }

  public static class PathSpec {
    public String path;
    public String pathRelative;
  }

  public static class SampleTrackSpec {
    public String displayName;
    /** Membership in {@link ProjectDocument#sampleGroups} (ordered); empty / null = ungrouped. */
    public List<Integer> groupIds = new ArrayList<>();
    /** Fixed sample tags ({@code MOTHER}, {@code FATHER}, …). */
    public List<String> tags = new ArrayList<>();
    /** How companion BigWigs share the row: {@code OVERLAY} or {@code STACK}. */
    public String signalLayout;
    /**
     * When false, track is loaded but omitted from drawing/analysis.
     * Null on load means included (legacy projects).
     */
    public Boolean includedInProject;
    /** Numeric sample annotations (e.g. purity); empty / null = none. */
    public Map<String, Double> metadata = new LinkedHashMap<>();
    public List<SampleFileSpec> samples = new ArrayList<>();
  }

  public static class SampleFileSpec {
    public String type; // BAM, BED, VCF, BIGWIG, AB1
    public String path;
    public String pathRelative;
    public boolean visible = true;
    public boolean overlay;
  }

  /**
   * Durable VCF registry state for one file path. Enough to register without opening
   * the VCF; allele lists stay in {@code .bpcache}.
   */
  public static class VcfMetaSpec {
    public String path;
    public String pathRelative;
    public long size;
    public long mtime;
    /** Header sample column names in VCF order (site-only stem when header empty). */
    public List<String> sampleNames = new ArrayList<>();
    /** Skipped normal column for somatic 2-sample VCFs; null when none. */
    public String detectedNormalSample;
    /** VCF sample name → track displayName at save time. */
    public Map<String, String> sampleToTrack = new LinkedHashMap<>();
    public String chromPrefix = "";
    public boolean hasTbiOrCsiIndex = true;
    public boolean canTabixQuery = true;
    /** {@link org.baseplayer.io.readers.VcfReader.InterChromBreakendStyle} name, or null. */
    public String breakendStyle;
    /** True when a mate-index sidecar was written under {@code .bpcache}. */
    public boolean mateIndexSaved;
    /** Sidecar file name under the cache dir (e.g. {@code mates-….bpm.zst}). */
    public String mateIndexFile;
    public List<VcfHeaderFieldSpec> infoFields = new ArrayList<>();
    public List<VcfHeaderFieldSpec> filterFields = new ArrayList<>();
    public List<VcfHeaderFieldSpec> formatFields = new ArrayList<>();
  }

  /** Serializable {@link org.baseplayer.variant.VcfHeaderFieldDef}. */
  public static class VcfHeaderFieldSpec {
    public String kind;
    public String id;
    public String number;
    public String type;
    public String description;
  }

  /**
   * One opened matrix file (path + open options only). Compact values live in
   * {@code <stem>.bpcache/matrix-*.bpmx.zst} when present; otherwise the source
   * file is re-parsed via {@code MatrixTableOpen.load}.
   */
  public static class MatrixSpec {
    public String path;
    public String pathRelative;
    /** {@link org.baseplayer.io.table.MatrixKeyMode} name. */
    public String mode;
    public boolean headerRow = true;
    public boolean startZeroBased;
    public int keyColumnStart;
    public int firstSampleColumn;
    /** {@code MAP_EXISTING} or {@code MERGE}; null treated as MERGE. */
    public String sampleMappingPolicy;
  }

  public static class FeatureTrackSpec {
    public String kind; // bed, bigwig, ucsc, gnomad, jaspar
    public String path;
    public String pathRelative;
    public String ucscTrackId;
    public String displayName;
    public boolean visible = true;
    public String color;
    public Double min;
    public Double max;
    /** BED only: {@code annotate}, {@code intersect}, {@code subtract}, or null when off. */
    public String variantAnnotationMode;
    /** JASPAR / PFM only: selected motif matrix IDs. */
    public List<String> motifIds;
    /** JASPAR / PFM only: scan p-value threshold. */
    public Double motifPvalue;
  }
}
