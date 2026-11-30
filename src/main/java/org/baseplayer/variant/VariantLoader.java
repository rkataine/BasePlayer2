package org.baseplayer.variant;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import org.baseplayer.io.readers.VcfReader;
import org.baseplayer.samples.Sample;
import org.baseplayer.samples.SampleTrack;
import org.baseplayer.services.SampleRegistry;
import org.baseplayer.services.ServiceRegistry;

@SuppressWarnings("this-escape")
public class VariantLoader {
    
    private VcfReader vcfReader; // non-final: released after header parse, set again for variant loading
    /** Absolute path of the VCF this loader streams (kept after the reader is closed). */
    private final Path vcfPath;
    private final List<String> vcfSampleNames;
    private final Map<String, Integer> vcfSampleToTrackIndex;
    private final List<String> unmappedSamples;
    private final int totalVcfSampleCount; // cached so reader can be released after construction
    private String detectedNormalSample = null;
    /** Notified for every variant record type seen while streaming (before load filters). */
    private Consumer<VcfVariantType> typeObserver;
    /**
     * When a type fails the load filter only because it was never allowed yet, admit it
     * if this predicate returns true (typically: not observed in the session before this load).
     */
    private Predicate<VcfVariantType> autoAdmitNewType;
    /** FORMAT keys to retain on sample calls for the current stream (from load filter). */
    private Set<String> formatKeysToPersist = Set.of();
    
    public VariantLoader(VcfReader vcfReader) {
        this.vcfReader = vcfReader;
        this.vcfPath = vcfReader != null ? vcfReader.getVcfPath() : null;
        this.vcfSampleNames = vcfReader != null
            ? List.copyOf(vcfReader.getSampleNames())
            : List.of();
        this.unmappedSamples = new ArrayList<>();
        detectSomaticVcf();
        this.vcfSampleToTrackIndex = buildSampleMapping();
        this.totalVcfSampleCount = this.vcfSampleNames.size();
    }

    /**
     * Rebuild a loader from project-saved metadata without opening the VCF.
     * Caller should {@link #bindSampleToTrack} (or pass {@code sampleToTrackIndex}).
     */
    public static VariantLoader fromMetadata(
            Path vcfPath,
            List<String> sampleNames,
            String detectedNormalSample,
            Map<String, Integer> sampleToTrackIndex) {
        VariantLoader loader = new VariantLoader(vcfPath, sampleNames, detectedNormalSample);
        if (sampleToTrackIndex != null) {
            for (Map.Entry<String, Integer> entry : sampleToTrackIndex.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    loader.bindSampleToTrack(entry.getKey(), entry.getValue());
                }
            }
        }
        for (String sample : loader.vcfSampleNames) {
            if (loader.detectedNormalSample != null && loader.detectedNormalSample.equals(sample)) {
                continue;
            }
            if (!loader.vcfSampleToTrackIndex.containsKey(sample)
                    && !loader.unmappedSamples.contains(sample)) {
                loader.unmappedSamples.add(sample);
            }
        }
        return loader;
    }

    private VariantLoader(Path vcfPath, List<String> sampleNames, String detectedNormalSample) {
        this.vcfReader = null;
        this.vcfPath = vcfPath;
        this.vcfSampleNames = sampleNames != null ? List.copyOf(sampleNames) : List.of();
        this.unmappedSamples = new ArrayList<>();
        this.detectedNormalSample = detectedNormalSample;
        this.vcfSampleToTrackIndex = new LinkedHashMap<>();
        this.totalVcfSampleCount = this.vcfSampleNames.size();
    }

    public Path getVcfPath() {
        return vcfPath;
    }

    /**
     * Bind every eligible VCF sample column to {@code trackIndex} (skips detected normals).
     * Used when the user adds a VCF onto a specific track via the track "+" menu.
     */
    public void mapAllEligibleToTrack(int trackIndex) {
        vcfSampleToTrackIndex.clear();
        unmappedSamples.clear();
        if (trackIndex < 0) {
            return;
        }
        for (String vcfSample : vcfSampleNames) {
            if (detectedNormalSample != null && detectedNormalSample.equals(vcfSample)) {
                continue;
            }
            vcfSampleToTrackIndex.put(vcfSample, trackIndex);
        }
    }

    /**
     * Drop any matches against already-open tracks; every eligible sample becomes
     * unmapped so the opener can create dedicated tracks (large multi-file opens).
     */
    public void detachFromExistingTracks() {
        vcfSampleToTrackIndex.clear();
        unmappedSamples.clear();
        for (String vcfSample : vcfSampleNames) {
            if (detectedNormalSample != null && detectedNormalSample.equals(vcfSample)) {
                continue;
            }
            unmappedSamples.add(vcfSample);
        }
    }

    /** Bind one VCF sample column to a track index without name lookup. */
    public void bindSampleToTrack(String sampleName, int trackIndex) {
        if (sampleName == null || sampleName.isBlank() || trackIndex < 0) {
            return;
        }
        vcfSampleToTrackIndex.put(sampleName, trackIndex);
        unmappedSamples.remove(sampleName);
    }

    /**
     * Remap eligible sample columns by name, but only onto {@code allowedTrackIndices}.
     * Used by project restore so a VCF only binds to tracks that listed that file.
     */
    public void remapOntoAllowedTracks(Collection<Integer> allowedTrackIndices) {
        vcfSampleToTrackIndex.clear();
        unmappedSamples.clear();
        if (allowedTrackIndices == null || allowedTrackIndices.isEmpty()) {
            for (String vcfSample : vcfSampleNames) {
                if (detectedNormalSample != null && detectedNormalSample.equals(vcfSample)) {
                    continue;
                }
                unmappedSamples.add(vcfSample);
            }
            return;
        }
        SampleRegistry registry = ServiceRegistry.getInstance().getSampleRegistry();
        Set<Integer> allowed = new HashSet<>(allowedTrackIndices);
        // Session restore lists the VCF under a track by path; name keys often differ
        // (CRC.SW.U0004.T vs CRC-SW-U0004-T). A single path-listed track is authoritative.
        Integer soleAllowed = null;
        if (allowed.size() == 1) {
            soleAllowed = allowed.iterator().next();
        }
        for (String vcfSample : vcfSampleNames) {
            if (detectedNormalSample != null && detectedNormalSample.equals(vcfSample)) {
                continue;
            }
            int trackIndex = findMatchingAllowedTrackIndex(registry, vcfSample, allowed);
            if (trackIndex < 0 && soleAllowed != null) {
                trackIndex = soleAllowed;
            }
            if (trackIndex >= 0) {
                vcfSampleToTrackIndex.put(vcfSample, trackIndex);
            } else {
                unmappedSamples.add(vcfSample);
            }
        }
    }

    private static int findMatchingAllowedTrackIndex(
        SampleRegistry registry, String candidateName, Set<Integer> allowed) {
        if (registry == null || candidateName == null || allowed == null || allowed.isEmpty()) {
            return -1;
        }
        String needle = SampleRegistry.normalizeNameKey(candidateName).toLowerCase(Locale.ROOT);
        if (needle.isEmpty()) {
            return -1;
        }
        List<SampleTrack> tracks = registry.getSampleTracks();
        for (Integer index : allowed) {
            if (index == null || index < 0 || index >= tracks.size()) {
                continue;
            }
            SampleTrack track = tracks.get(index);
            if (track == null) {
                continue;
            }
            if (needle.equals(SampleRegistry.normalizeNameKey(track.getDisplayName())
                    .toLowerCase(Locale.ROOT))
                || needle.equals(SampleRegistry.normalizeNameKey(track.getName())
                    .toLowerCase(Locale.ROOT))) {
                return index;
            }
            for (Sample sample : track.getSamples()) {
                if (sample == null) {
                    continue;
                }
                if (needle.equals(SampleRegistry.normalizeNameKey(sample.getName())
                        .toLowerCase(Locale.ROOT))) {
                    return index;
                }
            }
        }
        return -1;
    }

    public void setTypeObserver(Consumer<VcfVariantType> typeObserver) {
        this.typeObserver = typeObserver;
    }

    public void setAutoAdmitNewType(Predicate<VcfVariantType> autoAdmitNewType) {
        this.autoAdmitNewType = autoAdmitNewType;
    }

    private void observeType(VcfVariantType type) {
        if (typeObserver != null && type != null) {
            typeObserver.accept(type);
        }
    }

    public void setVcfReader(VcfReader reader) {
        this.vcfReader = reader;
    }

    private boolean passesLoadFilter(
            VariantFilter loadFilter,
            VcfVariantType type,
            double siteQual,
            VariantNode.SampleCall call,
            long svLengthBp) {
        if (loadFilter == null) {
            return true;
        }
        if (!loadFilter.allowsType(type)
                && autoAdmitNewType != null
                && autoAdmitNewType.test(type)) {
            loadFilter.admitType(type);
        }
        return svLengthBp >= 0
            ? loadFilter.passesLoadTime(type, siteQual, call, svLengthBp)
            : loadFilter.passesLoadTime(type, siteQual, call);
    }
    
    private void detectSomaticVcf() {
        if (vcfSampleNames.size() != 2) {
            return;
        }
        detectNormalFromNames();
        if (detectedNormalSample == null) {
            detectNormalFromFirstVariantGt();
        }
    }

    /** Name-only tumor/normal heuristics for exactly two sample columns. */
    private void detectNormalFromNames() {
        if (vcfSampleNames.size() != 2) {
            return;
        }
        String pattern = org.baseplayer.project.ProjectSessionState.get().getSomaticTumorNamePattern();
        String tumor = guessTumorFromNames(vcfSampleNames.get(0), vcfSampleNames.get(1), pattern);
        if (tumor != null) {
            for (String sample : vcfSampleNames) {
                if (!sample.equals(tumor)) {
                    detectedNormalSample = sample;
                    return;
                }
            }
        }
    }

    /**
     * Pick the tumor column from names alone. Prefers the project tumor-name pattern
     * (same {@code *} wildcard rules as the sample filter), then built-in cues
     * ({@code tumor}/{@code tk} vs {@code normal}/{@code nk}). Null when ambiguous.
     */
    public static String guessTumorFromNames(String sample1, String sample2, String tumorPattern) {
        if (sample1 == null || sample2 == null || sample1.isBlank() || sample2.isBlank()) {
            return null;
        }
        String fromPattern = tumorFromCustomPattern(sample1, sample2, tumorPattern);
        if (fromPattern != null) {
            return fromPattern;
        }

        String sample1Lower = sample1.toLowerCase();
        String sample2Lower = sample2.toLowerCase();

        boolean sample1IsNormal = looksNormalName(sample1Lower);
        boolean sample2IsNormal = looksNormalName(sample2Lower);
        boolean sample1IsTumor = looksTumorName(sample1Lower);
        boolean sample2IsTumor = looksTumorName(sample2Lower);
        boolean sample1Nk = hasToken(sample1Lower, "nk");
        boolean sample2Nk = hasToken(sample2Lower, "nk");
        boolean sample1Tk = hasToken(sample1Lower, "tk");
        boolean sample2Tk = hasToken(sample2Lower, "tk");

        if (sample1IsNormal && !sample2IsNormal) {
            return sample2;
        }
        if (sample2IsNormal && !sample1IsNormal) {
            return sample1;
        }
        if (sample1Nk && !sample1Tk && sample2Tk && !sample2Nk) {
            // …NK_T + …TK_T — NK is the matched normal.
            return sample2;
        }
        if (sample2Nk && !sample2Tk && sample1Tk && !sample1Nk) {
            return sample1;
        }
        if (sample1IsTumor && !sample2IsTumor) {
            return sample1;
        }
        if (sample2IsTumor && !sample1IsTumor) {
            return sample2;
        }
        return null;
    }

    /** Exactly one column matches the tumor pattern → that column is tumor. */
    public static String tumorFromCustomPattern(String sample1, String sample2, String tumorPattern) {
        if (tumorPattern == null || tumorPattern.isBlank()) {
            return null;
        }
        boolean m1 = nameMatchesTumorPattern(sample1, tumorPattern);
        boolean m2 = nameMatchesTumorPattern(sample2, tumorPattern);
        if (m1 && !m2) {
            return sample1;
        }
        if (m2 && !m1) {
            return sample2;
        }
        return null;
    }

    /** Same match rules as the sample-filter strip ({@code *} wildcards). */
    public static boolean nameMatchesTumorPattern(String sampleName, String tumorPattern) {
        if (sampleName == null || sampleName.isBlank()
                || tumorPattern == null || tumorPattern.isBlank()) {
            return false;
        }
        return !org.baseplayer.services.SampleRegistry
            .findFilterMatchSpans(sampleName, tumorPattern.trim())
            .isEmpty();
    }

    private static boolean looksNormalName(String lower) {
        return lower.contains("normal") || lower.contains("_n_")
            || lower.contains("-n-") || lower.contains("germline")
            || lower.endsWith("_n") || lower.endsWith("-n");
    }

    private static boolean looksTumorName(String lower) {
        return lower.contains("tumor") || lower.contains("_t_")
            || lower.contains("-t-") || lower.contains("somatic")
            || lower.endsWith("_t") || lower.endsWith("-t");
    }

    /** Token match for {@code nk}/{@code tk} with non-letter boundaries (avoids "unknown"). */
    static boolean hasToken(String lower, String token) {
        if (lower == null || token == null || token.isEmpty()) {
            return false;
        }
        int i = 0;
        while ((i = lower.indexOf(token, i)) >= 0) {
            char before = i == 0 ? '_' : lower.charAt(i - 1);
            int afterIdx = i + token.length();
            char after = afterIdx >= lower.length() ? '_' : lower.charAt(afterIdx);
            if (!Character.isLetter(before) && !Character.isLetter(after)) {
                return true;
            }
            i++;
        }
        return false;
    }

    /**
     * Peek GT on the first variant only. If exactly one column is hom-ref ({@code 0/0}),
     * that column is the matched normal (tumor is the other). No multi-row scan.
     */
    private void detectNormalFromFirstVariantGt() {
        String normal = normalFromFirstVariantGt();
        if (normal != null) {
            detectedNormalSample = normal;
        }
    }

    /**
     * Tumor column implied by the first variant's GTs, or {@code null} when ambiguous.
     * Hom-ref column → normal; the other → tumor.
     */
    public String guessTumorFromFirstVariantGt() {
        String normal = normalFromFirstVariantGt();
        if (normal == null || vcfSampleNames.size() != 2) {
            return null;
        }
        for (String sample : vcfSampleNames) {
            if (!sample.equals(normal)) {
                return sample;
            }
        }
        return null;
    }

    /** Matched-normal column from first-variant GT asymmetry, or null. */
    private String normalFromFirstVariantGt() {
        if (vcfReader == null || vcfSampleNames.size() != 2) {
            return null;
        }
        String sample1 = vcfSampleNames.get(0);
        String sample2 = vcfSampleNames.get(1);
        try (var iterator = vcfReader.rawIterator()) {
            if (!iterator.hasNext()) {
                return null;
            }
            var ctx = iterator.next();
            if (ctx == null || !ctx.hasGenotypes()) {
                return null;
            }
            boolean s1HomRef = isCalledHomRef(ctx.getGenotype(sample1));
            boolean s2HomRef = isCalledHomRef(ctx.getGenotype(sample2));
            // First column 0/0 and other not → first is normal (tumor is the other).
            if (s1HomRef && !s2HomRef) {
                return sample1;
            }
            if (s2HomRef && !s1HomRef) {
                return sample2;
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean isCalledHomRef(htsjdk.variant.variantcontext.Genotype gt) {
        return gt != null && !gt.isNoCall() && gt.isHomRef();
    }
    
    private Map<String, Integer> buildSampleMapping() {
        Map<String, Integer> mapping = new HashMap<>();
        SampleRegistry registry = ServiceRegistry.getInstance().getSampleRegistry();
        List<String> vcfSamples = vcfSampleNames;
        
        for (String vcfSample : vcfSamples) {
            // Skip normal sample in somatic VCF
            if (detectedNormalSample != null && vcfSample.equals(detectedNormalSample)) {
                continue;
            }
            int trackIndex = registry.findTrackIndexMatchingName(vcfSample);
            if (trackIndex >= 0) {
                mapping.put(vcfSample, trackIndex);
            } else {
                unmappedSamples.add(vcfSample);
            }
        }

        return mapping;
    }

    public VariantNode streamChromosomeVariantsToList(String chromosome, VariantList target,
            VariantNode startCursor, long chromosomeLength) throws IOException {
        return streamChromosomeVariantsToList(chromosome, target, startCursor, null, null, chromosomeLength);
    }

    public VariantNode streamChromosomeVariantsToList(String chromosome, VariantList target,
            VariantNode startCursor, java.util.function.BiConsumer<Integer, Integer> onProgress, long chromosomeLength) throws IOException {
        return streamChromosomeVariantsToList(chromosome, target, startCursor, onProgress, null, chromosomeLength);
        }

        /**
         * Stream variants for a chromosome directly into {@code target}, applying load-time filters.
         *
         * @param startCursor hint node to begin scanning from (null = scan from head)
         * @param onProgress optional callback called with (currentCount, totalSamples)
         * @param loadFilter optional load-time filter snapshot (null = no load-time filtering)
         * @return the last inserted/updated node – pass it as startCursor for the next VCF
         */
        public VariantNode streamChromosomeVariantsToList(String chromosome, VariantList target,
            VariantNode startCursor, java.util.function.BiConsumer<Integer, Integer> onProgress,
            VariantFilter loadFilter, long chromosomeLength) throws IOException {
        beginFormatPersistKeys(loadFilter);
        VariantNode[] cursor = {startCursor};
        int[] svProcessed = {0};
        java.util.Set<Integer> samplesWithVariants = new java.util.HashSet<>();
        int[] variantCount = {0};  // Count all variants processed for real-time progress feedback
        int[] lastProgressCount = {0};
        int[] maxTrackRankSeen = {0};
        // Use per-VCF mapped sample count so progress is independent of UI filter/visibility state.
        int totalSamples = Math.max(1, getMappedSampleCount());
        java.util.Map<Integer, Integer> progressRankByTrackIndex = new java.util.HashMap<>();
        int rank = 1;
        for (Integer trackIndex : new java.util.TreeSet<>(vcfSampleToTrackIndex.values())) {
            progressRankByTrackIndex.put(trackIndex, rank++);
        }

        if (onProgress != null) {
            onProgress.accept(0, totalSamples);
        }
        

        vcfReader.iterateChromosomeVariants(chromosome,
            snv -> {
                observeType(snv.getType());
                double siteQual = snv.getQuality();
                List<String> alts = snv.getAlt();
                for (int altIdx = 0; altIdx < alts.size(); altIdx++) {
                    String alt = alts.get(altIdx);
                    for (Map.Entry<String, Integer> entry : vcfSampleToTrackIndex.entrySet()) {
                        VariantNode.SampleCall call = getSampleCallForAllele(
                            snv, entry.getKey(), entry.getValue(), alt, altIdx + 1);
                        if (call != null) {
                            if (!passesLoadFilter(loadFilter, snv.getType(), siteQual, call, -1)) {
                                continue;
                            }
                            int trackIdx = entry.getValue();
                            cursor[0] = target.addVariantWithCursor(cursor[0], snv.getPosition(),
                                snv.getRef(), alt, snv.getType(), call);
                            applyRecordMeta(
                                cursor[0], snv.getId(), snv.getFilters(), snv.getInfo(), loadFilter);
                            if (siteQual >= 0 && cursor[0].siteQuality < 0) cursor[0].siteQuality = siteQual;
                            variantCount[0]++;
                            
                            // Update highest mapped track rank seen for continuous progress
                            Integer mappedRank = progressRankByTrackIndex.get(trackIdx);
                            if (mappedRank != null && mappedRank > maxTrackRankSeen[0]) {
                                maxTrackRankSeen[0] = mappedRank;
                            }
                            
                            // Track unique samples and report progress frequently for UI feedback
                            if (samplesWithVariants.add(trackIdx)) {
                                int count = samplesWithVariants.size();
                                if (onProgress != null) {
                                // Report every sample, or at least every 10 samples for large datasets
                                if (totalSamples <= 100 || count == 1 || count % 10 == 0 || count == totalSamples) {
                                    onProgress.accept(count, totalSamples);
                                    lastProgressCount[0] = count;
                                }
                                }
                            }
                            // Also report progress based on track scanning for continuous activity
                            else if (onProgress != null && variantCount[0] % 50 == 0) {
                                int progressValue = Math.min(maxTrackRankSeen[0], totalSamples);
                                if (progressValue > lastProgressCount[0]) {
                                    onProgress.accept(progressValue, totalSamples);
                                    lastProgressCount[0] = progressValue;
                                }
                            }
                        }
                    }
                }
            },
            sv -> {
                // FACETS tiles the whole genome with copy-neutral segments that share
                // SNP-bin edges across samples — skip those; keep somatic gain/loss only.
                if (VariantTypeVisuals.isCnv(sv.getType()) && !VariantTypeVisuals.isCnvEvent(sv.getType())) {
                    return;
                }
                observeType(sv.getType());
                svProcessed[0]++;
                
                List<String> alts = sv.getAlt();
                double siteQual = sv.getQuality();
                for (int altIdx = 0; altIdx < alts.size(); altIdx++) {
                    String alt = alts.get(altIdx);
                    for (Map.Entry<String, Integer> entry : vcfSampleToTrackIndex.entrySet()) {
                        VariantNode.SampleCall call = getSampleCallForAllele(
                            sv, entry.getKey(), entry.getValue(), alt, altIdx + 1);
                        if (call != null) {
                            if (!passesLoadFilter(loadFilter, sv.getType(), siteQual, call, svLengthBp(sv))) {
                                continue;
                            }
                            int trackIdx = entry.getValue();
                            cursor[0] = target.addVariantWithCursor(cursor[0], sv.getPosition(),
                                sv.getRef(), alt, sv.getType(), call);
                            applySvFields(cursor[0], sv, alt, loadFilter);
                            if (siteQual >= 0 && cursor[0].siteQuality < 0) cursor[0].siteQuality = siteQual;
                            variantCount[0]++;
                            
                            // Update highest mapped track rank seen for continuous progress
                            Integer mappedRank = progressRankByTrackIndex.get(trackIdx);
                            if (mappedRank != null && mappedRank > maxTrackRankSeen[0]) {
                                maxTrackRankSeen[0] = mappedRank;
                            }
                            
                            // Track unique samples and report progress frequently for UI feedback
                            if (samplesWithVariants.add(trackIdx)) {
                                int count = samplesWithVariants.size();
                                if (onProgress != null) {
                                // Report every sample, or at least every 10 samples for large datasets
                                if (totalSamples <= 100 || count == 1 || count % 10 == 0 || count == totalSamples) {
                                    onProgress.accept(count, totalSamples);
                                    lastProgressCount[0] = count;
                                }
                                }
                            }
                            // Also report progress based on track scanning for continuous activity
                            else if (onProgress != null && variantCount[0] % 50 == 0) {
                                int progressValue = Math.min(maxTrackRankSeen[0], totalSamples);
                                if (progressValue > lastProgressCount[0]) {
                                    onProgress.accept(progressValue, totalSamples);
                                    lastProgressCount[0] = progressValue;
                                }
                            }
                        } else {
                            // System.err.println("[VariantLoader.streamChromosomeVariantsToList]     Skipped (getSampleCallForAllele returned null)");
                        }
                    }
                }
            },
            chromosomeLength
        );
        
        if (onProgress != null && lastProgressCount[0] < totalSamples) {
            onProgress.accept(totalSamples, totalSamples);
        }
        return cursor[0];
    }

    /**
     * Probe whether inter-chrom TRA/BNDs are recorded once (mate only in INFO/ALT).
     * Requires an open {@link #vcfReader}.
     */
    public VcfReader.InterChromBreakendStyle detectInterChromBreakendStyle() throws IOException {
        if (vcfReader == null) {
            throw new IOException("No VCF reader bound for breakend probe");
        }
        return vcfReader.detectInterChromBreakendStyle();
    }

    /**
     * Full-file scan of inter-chrom TRA/BND mates into a {@link MateBreakpointIndex}.
     * Requires {@link #setVcfReader} to point at an open reader. Sample→track mapping
     * should already be resolved; when GT filtering yields no calls, a soft call is
     * still attached so mates are never dropped from the index.
     */
    public MateBreakpointIndex buildMateBreakpointIndex() throws IOException {
        if (vcfReader == null) {
            throw new IOException("No VCF reader bound for mate-index build");
        }
        beginFormatPersistKeys(null);
        List<MateBreakpointIndex.IndexedHit> hits = new ArrayList<>();
        int[] visited = { 0 };
        int[] droppedNoCalls = { 0 };
        vcfReader.visitInterChromosomalBreakends(sv -> {
            observeType(sv.getType());
            String mateChrom = sv.getChr2();
            Long matePosObj = sv.getEnd2();
            if (mateChrom == null || matePosObj == null || matePosObj < 0) {
                return;
            }
            visited[0]++;
            long matePos = matePosObj;
            List<String> alts = sv.getAlt();
            if (alts == null || alts.isEmpty()) {
                return;
            }
            for (int altIdx = 0; altIdx < alts.size(); altIdx++) {
                String alt = alts.get(altIdx);
                List<VariantNode.SampleCall> calls = new ArrayList<>();
                for (Map.Entry<String, Integer> entry : vcfSampleToTrackIndex.entrySet()) {
                    VariantNode.SampleCall call = getSampleCallForAllele(
                        sv, entry.getKey(), entry.getValue(), alt, altIdx + 1);
                    if (call != null) {
                        calls.add(call);
                    }
                }
                // Never drop a mate just because GT filtering was strict / unmapped.
                if (calls.isEmpty()) {
                    softFillMateCalls(calls);
                }
                if (calls.isEmpty()) {
                    droppedNoCalls[0]++;
                    continue;
                }
                String vcfId = sv.getId();
                if (vcfId != null && (vcfId.isBlank() || ".".equals(vcfId))) {
                    vcfId = null;
                }
                MateBreakpointIndex.Hit hit = new MateBreakpointIndex.Hit(
                    matePos,
                    sv.getChromosome(),
                    sv.getPosition(),
                    sv.getRef(),
                    alt,
                    sv.getType() == VcfVariantType.SV_BREAKEND
                        ? VcfVariantType.SV_TRANSLOCATION
                        : sv.getType(),
                    vcfId,
                    calls);
                hits.add(new MateBreakpointIndex.IndexedHit(mateChrom, hit));
            }
        });
        MateBreakpointIndex index = MateBreakpointIndex.fromHits(hits);
        if (visited[0] > 0 && index.isEmpty()) {
            System.err.printf(
                "[VariantLoader] mate index empty after %d inter-chrom BNDs "
                    + "(droppedNoCalls=%d mappedSamples=%d) — check sample mapping%n",
                visited[0],
                droppedNoCalls[0],
                getMappedSampleCount());
        }
        return index;
    }

    /** Attach a soft present-call for every mapped track so mate glyphs still draw. */
    private void softFillMateCalls(List<VariantNode.SampleCall> calls) {
        if (calls == null || vcfSampleToTrackIndex.isEmpty()) {
            return;
        }
        for (Map.Entry<String, Integer> entry : vcfSampleToTrackIndex.entrySet()) {
            int trackIndex = entry.getValue();
            calls.add(new VariantNode.SampleCall(
                trackIndex, resolveVcfSample(trackIndex), "0/1", -1, -1, -1.0));
        }
    }

    /**
     * Stream variants for a specific genomic region directly into {@code target}.
     * Uses VCF index (.tbi/.csi) for efficient region seeking instead of scanning entire chromosome.
     * Useful for loading specific regions like gene coordinates or narrowly-focused searches.
     *
     * @param chromosome chromosome name
     * @param start region start (1-based inclusive)
     * @param end region end (1-based inclusive)
     * @param target VariantList to accumulate variants into
     * @param startCursor hint node to begin scanning from (null = scan from head)
     * @return the last inserted/updated node – pass it as startCursor for the next VCF
     */
    public VariantNode streamRegionVariantsToList(String chromosome, long start, long end,
            VariantList target, VariantNode startCursor) throws IOException {
        return streamRegionVariantsToList(chromosome, start, end, target, startCursor, null, null);
    }

    /**
     * Stream region variants with progress callback.
     */
    public VariantNode streamRegionVariantsToList(String chromosome, long start, long end,
            VariantList target, VariantNode startCursor,
            java.util.function.BiConsumer<Integer, Integer> onProgress) throws IOException {
        return streamRegionVariantsToList(chromosome, start, end, target, startCursor, onProgress, null);
    }

    public VariantNode streamRegionVariantsToList(String chromosome, long start, long end,
            VariantList target, VariantNode startCursor,
            java.util.function.BiConsumer<Integer, Integer> onProgress,
            VariantFilter loadFilter) throws IOException {
        beginFormatPersistKeys(loadFilter);
        VariantNode[] cursor = {startCursor};
        int[] svProcessed = {0};
        java.util.Set<Integer> samplesWithVariants = new java.util.HashSet<>();
        int[] variantCount = {0};
        int[] lastProgressCount = {0};
        int[] maxTrackRankSeen = {0};
        int totalSamples = Math.max(1, getMappedSampleCount());
        java.util.Map<Integer, Integer> progressRankByTrackIndex = new java.util.HashMap<>();
        int rank = 1;
        for (Integer trackIndex : new java.util.TreeSet<>(vcfSampleToTrackIndex.values())) {
            progressRankByTrackIndex.put(trackIndex, rank++);
        }

        if (onProgress != null) {
            onProgress.accept(0, totalSamples);
        }
        
        // Query region using VCF index for efficient seeking
        Map<String, Object> regionVariants = vcfReader.queryAllVariants(chromosome, start, end);
        if (regionVariants == null) {
            // No variants in region
            if (onProgress != null && lastProgressCount[0] < totalSamples) {
                onProgress.accept(totalSamples, totalSamples);
            }
            return cursor[0];
        }
        
        // Process SNVs/Indels
        @SuppressWarnings("unchecked")
        List<VcfSnvIndel> snvs = (List<VcfSnvIndel>) regionVariants.get("snvs");
        if (snvs != null) {
            for (VcfSnvIndel snv : snvs) {
                observeType(snv.getType());
                double siteQual = snv.getQuality();
                List<String> alts = snv.getAlt();
                for (int altIdx = 0; altIdx < alts.size(); altIdx++) {
                    String alt = alts.get(altIdx);
                    for (Map.Entry<String, Integer> entry : vcfSampleToTrackIndex.entrySet()) {
                        VariantNode.SampleCall call = getSampleCallForAllele(
                            snv, entry.getKey(), entry.getValue(), alt, altIdx + 1);
                        if (call != null) {
                            if (!passesLoadFilter(loadFilter, snv.getType(), siteQual, call, -1)) {
                                continue;
                            }
                            int trackIdx = entry.getValue();
                            cursor[0] = target.addVariantWithCursor(cursor[0], snv.getPosition(),
                                snv.getRef(), alt, snv.getType(), call);
                            applyRecordMeta(
                                cursor[0], snv.getId(), snv.getFilters(), snv.getInfo(), loadFilter);
                            if (siteQual >= 0 && cursor[0].siteQuality < 0) cursor[0].siteQuality = siteQual;
                            variantCount[0]++;
                            
                            Integer mappedRank = progressRankByTrackIndex.get(trackIdx);
                            if (mappedRank != null && mappedRank > maxTrackRankSeen[0]) {
                                maxTrackRankSeen[0] = mappedRank;
                            }
                            
                            if (samplesWithVariants.add(trackIdx)) {
                                int count = samplesWithVariants.size();
                                if (onProgress != null) {
                                if (totalSamples <= 100 || count == 1 || count % 10 == 0 || count == totalSamples) {
                                    onProgress.accept(count, totalSamples);
                                    lastProgressCount[0] = count;
                                }
                                }
                            } else if (onProgress != null && variantCount[0] % 50 == 0) {
                                int progressValue = Math.min(maxTrackRankSeen[0], totalSamples);
                                if (progressValue > lastProgressCount[0]) {
                                    onProgress.accept(progressValue, totalSamples);
                                    lastProgressCount[0] = progressValue;
                                }
                            }
                        }
                    }
                }
            }
        }
        
        // Process structural variants
        @SuppressWarnings("unchecked")
        List<VcfStructuralVariant> svs = (List<VcfStructuralVariant>) regionVariants.get("svs");
        if (svs != null) {
            for (VcfStructuralVariant sv : svs) {
                if (VariantTypeVisuals.isCnv(sv.getType()) && !VariantTypeVisuals.isCnvEvent(sv.getType())) {
                    continue;
                }
                observeType(sv.getType());
                svProcessed[0]++;
                List<String> alts = sv.getAlt();
                double siteQual = sv.getQuality();
                for (int altIdx = 0; altIdx < alts.size(); altIdx++) {
                    String alt = alts.get(altIdx);
                    for (Map.Entry<String, Integer> entry : vcfSampleToTrackIndex.entrySet()) {
                        VariantNode.SampleCall call = getSampleCallForAllele(
                            sv, entry.getKey(), entry.getValue(), alt, altIdx + 1);
                        if (call != null) {
                            if (!passesLoadFilter(loadFilter, sv.getType(), siteQual, call, svLengthBp(sv))) {
                                continue;
                            }
                            int trackIdx = entry.getValue();
                            cursor[0] = target.addVariantWithCursor(cursor[0], sv.getPosition(),
                                sv.getRef(), alt, sv.getType(), call);
                            applySvFields(cursor[0], sv, alt, loadFilter);
                            if (siteQual >= 0 && cursor[0].siteQuality < 0) cursor[0].siteQuality = siteQual;
                            variantCount[0]++;
                            
                            Integer mappedRank = progressRankByTrackIndex.get(trackIdx);
                            if (mappedRank != null && mappedRank > maxTrackRankSeen[0]) {
                                maxTrackRankSeen[0] = mappedRank;
                            }
                            
                            if (samplesWithVariants.add(trackIdx)) {
                                int count = samplesWithVariants.size();
                                if (onProgress != null) {
                                if (totalSamples <= 100 || count == 1 || count % 10 == 0 || count == totalSamples) {
                                    onProgress.accept(count, totalSamples);
                                    lastProgressCount[0] = count;
                                }
                                }
                            } else if (onProgress != null && variantCount[0] % 50 == 0) {
                                int progressValue = Math.min(maxTrackRankSeen[0], totalSamples);
                                if (progressValue > lastProgressCount[0]) {
                                    onProgress.accept(progressValue, totalSamples);
                                    lastProgressCount[0] = progressValue;
                                }
                            }
                        }
                    }
                }
            }
        }
        
        if (onProgress != null && lastProgressCount[0] < totalSamples) {
            onProgress.accept(totalSamples, totalSamples);
        }
        return cursor[0];
    }

    /** Copy SV span, mate coordinates, and site INFO onto the just-inserted node. */
    private static void applySvFields(
            VariantNode node, VcfStructuralVariant sv, String alt, VariantFilter loadFilter) {
        if (node == null || sv == null) {
            return;
        }
        applyRecordMeta(node, sv.getId(), sv.getFilters(), sv.getInfo(), loadFilter);
        Long svEnd = sv.getEnd();
        if (svEnd != null && node.svEnd < 0) {
            node.svEnd = svEnd;
        }
        if (node.svChr2 == null || node.svChr2.isBlank()) {
            String chr2 = sv.getChr2();
            if (chr2 == null || chr2.isBlank()) {
                BreakendAlt.Mate mate = BreakendAlt.parse(alt);
                if (mate != null) {
                    chr2 = mate.chrom();
                }
            }
            if (chr2 != null && !chr2.isBlank()) {
                node.svChr2 = chr2;
            }
        }
        if (node.svEnd2 < 0) {
            Long end2 = sv.getEnd2();
            if (end2 == null) {
                BreakendAlt.Mate mate = BreakendAlt.parse(alt);
                if (mate != null) {
                    end2 = mate.pos();
                }
            }
            if (end2 != null && end2 >= 0) {
                node.svEnd2 = end2;
            }
        }
    }

    /**
     * Copy VCF ID always; FILTER / INFO values only when the load filter requested them.
     * ##INFO / ##FILTER header defs stay in {@link org.baseplayer.io.VcfManager} (session union).
     */
    private static void applyRecordMeta(
        VariantNode node,
        String id,
        List<String> filters,
        Map<String, Object> info,
        VariantFilter loadFilter) {
        if (node == null) {
            return;
        }
        if (node.vcfId == null && id != null && !id.isBlank() && !".".equals(id)) {
            node.vcfId = id;
        }
        boolean keepFilter = loadFilter != null && loadFilter.shouldPersistVcfFilter();
        if (keepFilter && node.vcfFilter == null) {
            // Always store something when FILTER rules are active so null means "not loaded".
            if (filters != null && !filters.isEmpty()) {
                node.vcfFilter = String.join(";", filters);
            } else {
                node.vcfFilter = "PASS";
            }
        }
        if (node.hasInfoFields()) {
            return;
        }
        Set<String> keys = loadFilter != null ? loadFilter.infoKeysToPersist() : Set.of();
        if (keys.isEmpty()) {
            return;
        }
        node.setInfoFieldsIfAbsent(stringifyInfoKeys(info, keys));
    }

    /** Stringify only the requested INFO keys (empty → nothing stored). */
    private static Map<String, String> stringifyInfoKeys(Map<String, Object> info, Set<String> keys) {
        if (info == null || info.isEmpty() || keys == null || keys.isEmpty()) {
            return Map.of();
        }
        LinkedHashMap<String, String> out = new LinkedHashMap<>();
        for (String key : keys) {
            if (key == null || key.isBlank()) {
                continue;
            }
            Object value = info.get(key);
            String storeKey = key;
            if (value == null) {
                for (Map.Entry<String, Object> e : info.entrySet()) {
                    if (e.getKey() != null && e.getKey().equalsIgnoreCase(key)) {
                        value = e.getValue();
                        storeKey = e.getKey();
                        break;
                    }
                }
            }
            if (value == null) {
                continue;
            }
            out.put(storeKey, formatInfoValue(value));
        }
        return out.isEmpty() ? Map.of() : out;
    }

    private static String formatInfoValue(Object value) {
        if (value == null) {
            return ".";
        }
        if (value instanceof Object[] arr) {
            return Arrays.stream(arr).map(VariantLoader::formatInfoValue).collect(Collectors.joining(","));
        }
        if (value instanceof int[] arr) {
            return Arrays.stream(arr).mapToObj(Integer::toString).collect(Collectors.joining(","));
        }
        if (value instanceof long[] arr) {
            return Arrays.stream(arr).mapToObj(Long::toString).collect(Collectors.joining(","));
        }
        if (value instanceof double[] arr) {
            return Arrays.stream(arr).mapToObj(VariantLoader::formatInfoNumber)
                .collect(Collectors.joining(","));
        }
        if (value instanceof float[] arr) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < arr.length; i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append(formatInfoNumber(arr[i]));
            }
            return sb.toString();
        }
        if (value instanceof Collection<?> coll) {
            return coll.stream().map(VariantLoader::formatInfoValue).collect(Collectors.joining(","));
        }
        if (value instanceof Number number) {
            return formatInfoNumber(number.doubleValue());
        }
        return String.valueOf(value);
    }

    private static String formatInfoNumber(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            return String.valueOf(value);
        }
        if (Math.rint(value) == value) {
            return String.format("%.0f", value);
        }
        return String.format("%.6g", value);
    }

    private static long svLengthBp(VcfStructuralVariant sv) {
        if (sv == null) {
            return -1;
        }
        if (sv.getSvLen() != null) {
            return Math.abs(sv.getSvLen());
        }
        Long end = sv.getEnd();
        if (end != null && end > sv.getPosition()) {
            return end - sv.getPosition();
        }
        return -1;
    }

    /**
     * @param altIndex1Based VCF ALT index (1 = first alt). Used when GT is numeric ({@code 1/2}).
     */
    private VariantNode.SampleCall getSampleCallForAllele(Object variant, String sampleName,
                                                           int trackIndex, String altAllele,
                                                           int altIndex1Based) {
        Map<String, Object> gtMap = null;

        if (variant instanceof VcfSnvIndel snvIndel) {
            gtMap = snvIndel.getGenotype(sampleName);
        } else if (variant instanceof VcfStructuralVariant sv) {
            gtMap = sv.getGenotype(sampleName);
        }

        if (gtMap == null) {
            return null;
        }

        Boolean isHomRef = (Boolean) gtMap.get("isHomRef");
        Boolean isNoCall = (Boolean) gtMap.get("isNoCall");

        // Skip HomRef / NoCall at load. In allele-CN mode, missing calls at marker-het
        // sites are treated as implied HomRef at compare/display time (not stored).
        if (Boolean.TRUE.equals(isNoCall) || Boolean.TRUE.equals(isHomRef)) {
            return null;
        }

        String gt = (String) gtMap.get("GT");

        // For SV breakends with GT=NA, accept them as present (NA = variant found)
        if ("NA".equalsIgnoreCase(gt)) {
            double gq = gtMap.containsKey("GQ") ? ((Number) gtMap.get("GQ")).doubleValue() : -1;
            int dp = gtMap.containsKey("DP") ? ((Number) gtMap.get("DP")).intValue() : calculateDepthFromAd(gtMap);
            double af = calculateAlleleFraction(gtMap, altAllele, altIndex1Based);
            // Only selected FORMAT keys (custom filters) — full maps dominate per-call RAM.
            return new VariantNode.SampleCall(
                trackIndex, resolveVcfSample(trackIndex), gt, gq, dp, af,
                extractFormatFields(gtMap));
        }
        
        // GT may be allele bases ("G/AT") or numeric indices ("0/1", "1/2").
        if (gt != null && !gtContainsAlt(gt, altAllele, altIndex1Based)) {
            return null;
        }

        double gq = gtMap.containsKey("GQ") ? ((Number) gtMap.get("GQ")).doubleValue() : -1;
        int dp = gtMap.containsKey("DP") ? ((Number) gtMap.get("DP")).intValue() : calculateDepthFromAd(gtMap);
        double af = calculateAlleleFraction(gtMap, altAllele, altIndex1Based);
        return new VariantNode.SampleCall(
            trackIndex, resolveVcfSample(trackIndex), gt, gq, dp, af,
            extractFormatFields(gtMap));
    }

    /**
     * Copy only FORMAT keys requested by the load filter into a compact string map.
     * Returns {@code null} when nothing should be stored.
     */
    private void beginFormatPersistKeys(VariantFilter loadFilter) {
        if (loadFilter == null) {
            formatKeysToPersist = Set.of();
            return;
        }
        Set<String> keys = loadFilter.formatKeysToPersist();
        formatKeysToPersist = keys == null || keys.isEmpty() ? Set.of() : Set.copyOf(keys);
    }

    private Map<String, String> extractFormatFields(Map<String, Object> gtMap) {
        if (gtMap == null || gtMap.isEmpty() || formatKeysToPersist.isEmpty()) {
            return null;
        }
        LinkedHashMap<String, String> out = new LinkedHashMap<>();
        for (String key : formatKeysToPersist) {
            if (key == null || key.isBlank()) {
                continue;
            }
            String storeKey = key;
            Object value = gtMap.get(key);
            if (value == null) {
                for (Map.Entry<String, Object> e : gtMap.entrySet()) {
                    if (e.getKey() != null && e.getKey().equalsIgnoreCase(key)) {
                        value = e.getValue();
                        storeKey = e.getKey();
                        break;
                    }
                }
            }
            if (value == null) {
                continue;
            }
            out.put(storeKey, formatInfoValue(value));
        }
        return out.isEmpty() ? null : out;
    }

    /**
     * Prefer the VCF {@link Sample} on the track that matches this loader's file path,
     * so visibility/transparent toggles stay per-file when multiple VCFs share a track.
     */
    private Sample resolveVcfSample(int trackIndex) {
        if (trackIndex < 0) {
            return null;
        }
        try {
            SampleRegistry registry = ServiceRegistry.getInstance().getSampleRegistry();
            if (trackIndex >= registry.getSampleTracks().size()) {
                return null;
            }
            SampleTrack track = registry.getSampleTracks().get(trackIndex);
            String pathKey = normalizePathKey(vcfPath);
            Sample fallback = null;
            for (Sample sample : track.getSamples()) {
                if (sample == null || sample.getDataType() != Sample.DataType.VCF) {
                    continue;
                }
                if (fallback == null) {
                    fallback = sample;
                }
                if (pathKey != null && sample.getPath() != null
                    && pathKey.equals(normalizePathKey(sample.getPath()))) {
                    return sample;
                }
            }
            return fallback;
        } catch (Exception ignored) {
        }
        return null;
    }

    private static String normalizePathKey(Path path) {
        if (path == null) {
            return null;
        }
        try {
            return path.toAbsolutePath().normalize().toString();
        } catch (Exception e) {
            return path.toString();
        }
    }
    
    /**
     * If DP field is missing, calculate depth from AD (Allele Depth) field.
     * AD format: [ref_count, alt1_count, alt2_count, ...]
     * Returns sum of all counts, or -1 if AD not available.
     */
    private static int calculateDepthFromAd(Map<String, Object> gtMap) {
        if (!gtMap.containsKey("AD")) {
            return -1;
        }
        
        Object adObj = gtMap.get("AD");
        if (!(adObj instanceof int[])) {
            return -1;
        }
        
        int[] ad = (int[]) adObj;
        int totalDepth = 0;
        for (int count : ad) {
            totalDepth += count;
        }
        
        return totalDepth > 0 ? totalDepth : -1;
    }
    
    /**
     * Calculate allele fraction from AD (Allele Depth) field.
     * AD format: [ref_count, alt1_count, alt2_count, ...]
     * Returns alt_count / (ref_count + alt_count), or -1 if AD not available.
     */
    private static double calculateAlleleFraction(
            Map<String, Object> gtMap, String altAllele, int altIndex1Based) {
        // Site-only FACETS CNVs stash cellular fraction as AF (from CF_EM).
        Object afObj = gtMap.get("AF");
        if (afObj instanceof Number number) {
            return number.doubleValue();
        }
        if (afObj instanceof String text) {
            try {
                return Double.parseDouble(text.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        if (!gtMap.containsKey("AD")) {
            return -1.0;
        }
        
        Object adObj = gtMap.get("AD");
        if (!(adObj instanceof int[])) {
            return -1.0;
        }
        
        int[] ad = (int[]) adObj;
        if (ad.length < 2) {
            return -1.0;  // Need at least ref and one alt
        }
        
        int refCount = ad[0];
        int adIdx = Math.max(1, altIndex1Based);
        int altCount = adIdx < ad.length ? ad[adIdx] : ad[1];
        int totalCount = refCount + altCount;
        
        if (totalCount == 0) {
            return 0.0;
        }
        
        return (double) altCount / totalCount;
    }

    /**
     * True if {@code gt} carries this ALT — allele bases ({@code G/AT}) or numeric
     * indices ({@code 0/1}, {@code 1/2}). {@code altIndex1Based} is the VCF ALT column
     * index (1 = first alt).
     */
    private static boolean gtContainsAlt(String gt, String altAllele, int altIndex1Based) {
        // Handle NA/missing GT - for SVs, assume present if NA
        if (gt == null || "NA".equalsIgnoreCase(gt) || gt.equals(".") || gt.equals("./.")) {
            boolean isSvAlt = (altAllele != null && 
                (altAllele.startsWith("<") || altAllele.contains("[") || altAllele.contains("]")));
            return isSvAlt;
        }
        
        // For symbolic alleles (e.g., <DEL>) or breakends (e.g., C[chr6:123[), GT is in numeric form (0/1, 1/1, etc.)
        if (altAllele != null && (altAllele.startsWith("<") || altAllele.contains("[") || altAllele.contains("]"))) {
            // SV/Breakend - GT should be in numeric form
            // Any non-homozygous-ref GT means variant is present
            return !gt.equals("0/0");
        }
        
        String altIndexToken = altIndex1Based > 0 ? Integer.toString(altIndex1Based) : null;
        for (String a : gt.split("[/|]")) {
            if (a.equals(altAllele) || (altIndexToken != null && a.equals(altIndexToken))) {
                return true;
            }
        }
        return false;
    }
    
    /**
     * Get the number of VCF samples successfully mapped to tracks.
     */
    public int getMappedSampleCount() {
        return vcfSampleToTrackIndex.size();
    }
    
    /**
     * Get the total number of VCF samples.
     */
    public int getTotalVcfSampleCount() {
        return totalVcfSampleCount;
    }
    
    /**
     * Get the list of VCF samples that don't have matching sample tracks.
     * These samples should have tracks created for them.
     */
    public List<String> getUnmappedSamples() {
        return new ArrayList<>(unmappedSamples);
    }
    
    /**
     * Get the detected normal sample name if this is a somatic VCF.
     * @return Normal sample name, or null if not a somatic VCF or no normal sample detected
     */
    public String getDetectedNormalSample() {
        return detectedNormalSample;
    }

    /** Header sample column names in VCF order. */
    public List<String> getVcfSampleNames() {
        return vcfSampleNames;
    }

    /** Live sample-column → track-index map (unmodifiable view). */
    public Map<String, Integer> sampleToTrackIndexView() {
        return java.util.Collections.unmodifiableMap(vcfSampleToTrackIndex);
    }

    /**
     * Treat {@code tumorSample} as the only mapped column; the other (when exactly
     * two samples) becomes the skipped normal. Rebuilds the track mapping.
     */
    public void applyTumorSample(String tumorSample) {
        if (tumorSample == null || tumorSample.isBlank() || vcfSampleNames.size() != 2) {
            return;
        }
        if (!vcfSampleNames.contains(tumorSample)) {
            return;
        }
        for (String sample : vcfSampleNames) {
            if (!sample.equals(tumorSample)) {
                detectedNormalSample = sample;
                break;
            }
        }
        rebuildSampleMapping();
    }

    /** Clear somatic normal skip so both columns map (germline / keep-both mode). */
    public void clearDetectedNormalSample() {
        detectedNormalSample = null;
        rebuildSampleMapping();
    }

    /** Set the normal column explicitly and rebuild mapping. */
    public void setDetectedNormalSample(String normalSample) {
        if (normalSample != null && !vcfSampleNames.contains(normalSample)) {
            return;
        }
        detectedNormalSample = normalSample;
        rebuildSampleMapping();
    }
    
    /**
     * Check if this is a detected somatic VCF file.
     * @return true if a normal sample was detected (indicating somatic calling)
     */
    public boolean isSomaticVcf() {
        return detectedNormalSample != null;
    }

    /** Re-run name + first-variant GT detection when still ambiguous (reader must be open). */
    public void redetectSomaticNormal() {
        if (vcfSampleNames.size() != 2 || detectedNormalSample != null) {
            return;
        }
        detectNormalFromNames();
        if (detectedNormalSample == null) {
            detectNormalFromFirstVariantGt();
        }
        if (detectedNormalSample != null) {
            rebuildSampleMapping();
        }
    }

    /** Rebuild {@link #vcfSampleToTrackIndex} / {@link #unmappedSamples} from current normal skip. */
    public void rebuildSampleMapping() {
        vcfSampleToTrackIndex.clear();
        unmappedSamples.clear();
        vcfSampleToTrackIndex.putAll(buildSampleMapping());
    }
    
    /**
     * Update the mapping after new sample tracks have been created.
     * Call this after creating tracks for unmapped samples.
     */
    public void updateMapping() {
        SampleRegistry registry = ServiceRegistry.getInstance().getSampleRegistry();
        
        // Re-map previously unmapped samples
        List<String> stillUnmapped = new ArrayList<>();
        for (String vcfSample : unmappedSamples) {
            int trackIndex = registry.findTrackIndexMatchingName(vcfSample);
            if (trackIndex >= 0) {
                vcfSampleToTrackIndex.put(vcfSample, trackIndex);
            } else {
                stillUnmapped.add(vcfSample);
            }
        }
        
        unmappedSamples.clear();
        unmappedSamples.addAll(stillUnmapped);
    }
    
    /**
     * Get the VCF sample to track index mapping (for debugging).
     */
    public Map<String, Integer> getSampleMapping() {
        return Map.copyOf(vcfSampleToTrackIndex);
    }

    /** Returns the track indices this VCF maps to (no copy — read-only view). */
    public Collection<Integer> getTrackIndices() {
        return vcfSampleToTrackIndex.values();
    }
}
