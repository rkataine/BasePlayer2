package org.baseplayer.io;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import org.baseplayer.draw.DrawStack;
import org.baseplayer.draw.GenomicCanvas;
import org.baseplayer.genome.ReferenceGenomeService;
import org.baseplayer.io.readers.VcfReader;
import org.baseplayer.project.ProjectSessionState;
import org.baseplayer.project.SessionDocumentSync;
import org.baseplayer.samples.Sample;
import org.baseplayer.samples.SampleTrack;
import org.baseplayer.services.DrawStackManager;
import org.baseplayer.services.RegionFetchCache;
import org.baseplayer.services.SampleRegistry;
import org.baseplayer.services.ServiceRegistry;
import org.baseplayer.services.ThreadRunner;
import org.baseplayer.variant.MateBreakpointIndex;
import org.baseplayer.variant.SomaticSampleResolver;
import org.baseplayer.variant.VariantFilter;
import org.baseplayer.variant.VariantList;
import org.baseplayer.variant.VariantLoader;
import org.baseplayer.variant.VariantNode;
import org.baseplayer.variant.VariantTypeVisuals;
import org.baseplayer.variant.VcfHeaderFieldDef;
import org.baseplayer.variant.VcfVariantType;
import org.baseplayer.variant.annotation.VariantEffect;
import org.baseplayer.variant.annotation.VariantAnnotator;
import org.baseplayer.variant.annotation.TranscriptCdsCache;
import org.baseplayer.analysis.manager.AnalysisManagerFacade;
import org.baseplayer.analysis.manager.PostLoadTablePort;
import org.baseplayer.utils.ChromosomeNames;

import javafx.application.Platform;

/**
 * Singleton manager for VCF variant files.
 * Handles loading multiple VCF files and updating variants when genomic region changes.
 * Supports merging variants from multiple VCFs into a single view.
 * 
 * Strategy:
 * - Keep a list of all loaded VCF files (VcfData objects)
 * - Populate {@link VariantList} by streaming VCFs (append-only when new files open)
 * - Annotate gene effects once after the populate pass (skip nodes already annotated)
 * - Cache merged variant lists to avoid redundant loads
 */
public class VcfManager {
    
    private static final VcfManager INSTANCE = new VcfManager();
    
    // Track all loaded VCF files (supports multiple concurrent VCFs)
    private final List<VcfData> loadedVcfs = new ArrayList<>();
    
    private final Map<String, VariantList> variantCache = new HashMap<>();
    
    // Last loaded chromosome (used to optimize quick access to "current" chromosome)
    private String lastLoadedChromosome;
    
    // Current active filter (pass-all by default)
    private VariantFilter currentFilter = new VariantFilter();

    /**
     * Types hidden by aggregate density legends only — does not change Variant Manager
     * filter checkboxes or load-time filtering.
     */
    private final Set<VcfVariantType> canvasHiddenTypes =
        EnumSet.noneOf(VcfVariantType.class);

    // Whether a background load is in progress
    private boolean loading = false;

    // Track currently running chromosome load task so we can preempt on chromosome switch
    private ThreadRunner.RunnerTask activeChromosomeLoadTask;
    /** Chromosome currently being streamed; null when idle. */
    private String loadingChromosome;
    private long loadingRegionStart;
    private long loadingRegionEnd;
    /** Other visible regions waiting while {@link #activeChromosomeLoadTask} runs. */
    private final LinkedHashMap<String, PendingLoad> pendingChromosomeLoads = new LinkedHashMap<>();

    // Increments on each chromosome load request; stale workers/results are discarded
    private final AtomicLong chromosomeLoadGeneration = new AtomicLong(0);

    // Incremented on every filter change; stale threads discard results when generation has advanced
    private final AtomicLong filterGeneration = new AtomicLong(0);

    // Monotonic revision for visible variant data. Controllers use this to detect
    // in-place list growth during progressive loading.
    private final AtomicLong variantsRevision = new AtomicLong(0);

    // One-shot callback fired on the FX thread after chromosome variants are cached
    private Runnable onChromosomeVariantsReady;

    // Callback fired when new VCF is added (for dialog refresh)
    private Runnable onVcfAdded;

    // One-shot marker set by manual chromosome dropdown navigation.
    private String pendingManualChromosomeScrollTarget;

    // Tracks the source of the latest loadRegionVariants request.
    private boolean lastLoadManualChromosomeSelection;

    // Track whether we've set up the update listener
    private boolean updateListenerInitialized = false;

    private VcfManager() {
        // Singleton
    }
    
    public static VcfManager getInstance() {
        return INSTANCE;
    }

    private static String normalizeVcfPath(File file) {
        if (file == null) return "";
        return file.toPath().toAbsolutePath().normalize().toString();
    }

    private boolean isVcfPathLoadedLocked(String normalizedPath) {
        for (VcfData vcfData : loadedVcfs) {
            if (normalizeVcfPath(vcfData.file).equals(normalizedPath)) {
                return true;
            }
        }
        return false;
    }

    public synchronized boolean isVcfFileLoaded(File file) {
        String normalizedPath = normalizeVcfPath(file);
        return !normalizedPath.isEmpty() && isVcfPathLoadedLocked(normalizedPath);
    }
    
    /**
     * Register a loaded VCF (used by batch loading to add VcfData to the registry).
     * The reader should already have been opened and parsed.
     * Returns the VcfData so the caller can manage reader lifecycle (close + null).
     * Does <strong>not</strong> build the mate index — callers must invoke
     * {@link #prepareMateSupportInline} after sample→track mapping is ready and
     * while the reader is still open (or use {@link #finishOpenAfterMateIndex}).
     */
    public synchronized VcfData registerLoadedVcf(VcfReader reader, VariantLoader loader, File file) {
        String normalizedPath = normalizeVcfPath(file);
        if (!normalizedPath.isEmpty() && isVcfPathLoadedLocked(normalizedPath)) {
            return null;
        }
        VcfData vcfData = new VcfData(reader, loader, file);
        loadedVcfs.add(vcfData);
        initializeUpdateListener();
        return vcfData;
    }

    /**
     * Register a VCF rebuilt from project metadata (no HTSJDK open). Returns null if
     * the path is already registered.
     */
    public synchronized VcfData registerMetadataVcf(VcfData vcfData) {
        if (vcfData == null || vcfData.file == null) {
            return null;
        }
        String normalizedPath = normalizeVcfPath(vcfData.file);
        if (!normalizedPath.isEmpty() && isVcfPathLoadedLocked(normalizedPath)) {
            return null;
        }
        loadedVcfs.add(vcfData);
        initializeUpdateListener();
        return vcfData;
    }

    /**
     * Register a path-only VCF (filename track already created). Header bind happens
     * on first stream via {@link #ensureVcfHeaderBound}.
     */
    public synchronized VcfData registerUnboundVcf(File file, VariantLoader placeholderLoader) {
        if (file == null || placeholderLoader == null) {
            return null;
        }
        String normalizedPath = normalizeVcfPath(file);
        if (!normalizedPath.isEmpty() && isVcfPathLoadedLocked(normalizedPath)) {
            return null;
        }
        VcfData vcfData = new VcfData(
            placeholderLoader, file, org.baseplayer.utils.ChromosomeNames.NONE,
            List.of(), List.of(), List.of());
        vcfData.headerBound = false;
        loadedVcfs.add(vcfData);
        initializeUpdateListener();
        return vcfData;
    }

    /**
     * Open the VCF header once, replace the placeholder loader, and map real sample
     * columns (splitting multi-sample placeholders into per-column tracks).
     */
    public void ensureVcfHeaderBound(
            VcfData vcfData, SomaticSampleResolver.BatchContext somaticBatch) throws IOException {
        if (vcfData == null || vcfData.file == null) {
            return;
        }
        synchronized (vcfData) {
            if (vcfData.headerBound) {
                return;
            }
            Path path = vcfData.file.toPath();
            try (VcfReader reader = new VcfReader(path)) {
                if (!reader.hasTbiOrCsiIndex()) {
                    throw new IOException("Tabix/CSI index (.tbi/.csi) not found for: " + path);
                }
                VariantLoader loader = new VariantLoader(reader);
                SomaticSampleResolver.resolve(
                    loader,
                    true,
                    somaticBatch != null ? somaticBatch : new SomaticSampleResolver.BatchContext());

                SampleRegistry registry = ServiceRegistry.getInstance().getSampleRegistry();
                String placeholderName = vcfData.loader != null
                        && !vcfData.loader.getVcfSampleNames().isEmpty()
                    ? vcfData.loader.getVcfSampleNames().get(0)
                    : SampleFileNameVariants.stemOf(vcfData.file);
                SampleTrack placeholder = registry.findTrackMatchingName(placeholderName);

                List<String> realNames = loader.getVcfSampleNames();
                boolean siteOnly = reader.isSiteOnlySamples();
                if (siteOnly || realNames.size() <= 1) {
                    // Keep one track; bind the real (or synthetic) column onto it.
                    SampleTrack track = placeholder;
                    if (track == null) {
                        String name = realNames.isEmpty() ? placeholderName : realNames.get(0);
                        track = SampleMapper.findTrack(registry, name, null);
                    }
                    if (track == null) {
                        String name = !realNames.isEmpty() ? realNames.get(0) : placeholderName;
                        track = new SampleTrack(name);
                        registry.getSampleTracks().add(track);
                        registry.getSampleList().add(name);
                    }
                    int idx = registry.getTrackIndex(track);
                    loader.detachFromExistingTracks();
                    if (!realNames.isEmpty()) {
                        loader.bindSampleToTrack(realNames.get(0), idx);
                    } else if (!placeholderName.isBlank()) {
                        loader.bindSampleToTrack(placeholderName, idx);
                    }
                } else {
                    // Multi-sample: split placeholder into per-eligible-column tracks.
                    SampleDataManager.fuzzyBindUnmappedSamples(loader);
                    for (String sampleName : new ArrayList<>(loader.getUnmappedSamples())) {
                        SampleTrack existing = SampleMapper.findTrack(registry, sampleName, null);
                        if (existing != null) {
                            int idx = registry.getTrackIndex(existing);
                            if (idx >= 0) {
                                loader.bindSampleToTrack(sampleName, idx);
                            }
                            continue;
                        }
                        // Prefer renaming placeholder to the first/tumor column.
                        if (placeholder != null
                                && placeholder.getSamples().stream().filter(
                                    s -> s != null && s.getDataType() == Sample.DataType.VCF).count() <= 1
                                && registry.findTrackMatchingName(sampleName) == null) {
                            placeholder.setName(sampleName);
                            placeholder.setCustomName(null);
                            int pIdx = registry.getTrackIndex(placeholder);
                            if (pIdx >= 0 && pIdx < registry.getSampleList().size()) {
                                registry.getSampleList().set(pIdx, sampleName);
                            }
                            loader.bindSampleToTrack(sampleName, pIdx);
                            placeholder = null; // consumed
                            continue;
                        }
                        SampleTrack track = new SampleTrack(sampleName);
                        registry.getSampleTracks().add(track);
                        registry.getSampleList().add(sampleName);
                        loader.bindSampleToTrack(sampleName, registry.getSampleTracks().size() - 1);
                    }
                    loader.updateMapping();
                }

                vcfData.loader = loader;
                vcfData.chromPrefix = reader.getChromPrefix();
                vcfData.infoHeaderFields = reader.getInfoHeaderDefs();
                vcfData.filterHeaderFields = reader.getFilterHeaderDefs();
                vcfData.formatHeaderFields = reader.getFormatHeaderDefs();
                vcfData.seedExpectedEffectsFromKind();
                SampleDataManager.attachVcfSamplesToMappedTracks(loader, path);
                loader.setVcfReader(reader);
                try {
                    prepareMateSupportInline(vcfData);
                } finally {
                    loader.setVcfReader(null);
                }
                vcfData.headerBound = true;
            }
        }
    }

    /**
     * Remove a previously registered VCF from the session (tests / failed open cleanup).
     * Does not close the reader — caller owns that.
     */
    public synchronized boolean unregisterLoadedVcf(VcfData vcfData) {
        return vcfData != null && loadedVcfs.remove(vcfData);
    }
    
    /**
     * Initialize the update listener to automatically reload variants on navigation.
     * Called once during application startup or first VCF load.
     */
    private void initializeUpdateListener() {
        if (updateListenerInitialized) return;
        updateListenerInitialized = true;
    }
    
    /**
     * Load a VCF file and initialize variant loading.
     * Multiple VCF files can be loaded concurrently; variants are merged.
     * 
     * @param file VCF file (.vcf.gz with index)
     */
    public void loadVcfFile(File file) {
        loadVcfFileWithCallback(file, null);
    }
    
    /**
     * Load a VCF file with a completion callback.
     * Phase 1: Opens VCF and creates sample tracks (fast)
     * Phase 2: Loads variants for current chromosome (slow, separate thread)
     * 
     * @param file VCF file (.vcf.gz with index)
     * @param onComplete Callback invoked when sample tracks are created (before variants load)
     */
    public void loadVcfFileWithCallback(File file, Runnable onComplete) {
        loadVcfFileWithCallback(file, onComplete, false);
    }

    /**
     * @param suppressUiUpdates when true, skips canvas update and variant manager open;
     *                          caller is responsible for triggering those once all files are loaded.
     */
    public void loadVcfFileWithCallback(File file, Runnable onComplete, boolean suppressUiUpdates) {
        if (file == null || !file.exists()) {
            System.err.println("VCF file not found: " + file);
            if (onComplete != null) onComplete.run();
            return;
        }

        if (isVcfFileLoaded(file)) {
            if (onComplete != null) {
                Platform.runLater(onComplete);
            }
            return;
        }
        
        ThreadRunner.get().submit("Opening VCF: " + file.getName() + "\u2026",
            () -> {
                try {
                    Path vcfPath = file.toPath();
                    VcfReader reader = new VcfReader(vcfPath);
                    VariantLoader loader = new VariantLoader(reader);
                    // Resolve tumor/normal before the FX callback creates tracks.
                    SomaticSampleResolver.resolve(
                        loader, true, new SomaticSampleResolver.BatchContext());
                    return new VcfData(reader, loader, file);
                } catch (IOException e) {
                    System.err.println("Failed to open VCF: " + file + " - " + e.getMessage());
                    e.printStackTrace();
                    return null;
                }
            },
            vcfData -> {
                if (vcfData == null) {
                    if (onComplete != null) onComplete.run();
                    return;
                }

                String normalizedPath = normalizeVcfPath(vcfData.file);
                synchronized (this) {
                    if (!normalizedPath.isEmpty() && isVcfPathLoadedLocked(normalizedPath)) {
                        try { vcfData.reader.close(); } catch (IOException ignored) {}
                        vcfData.reader = null;
                        vcfData.loader.setVcfReader(null);
                        if (onComplete != null) {
                            Platform.runLater(onComplete);
                        }
                        return;
                    }
                    loadedVcfs.add(vcfData);
                    initializeUpdateListener();
                    // Fire callback for dialogs listening to new VCF additions
                    if (onVcfAdded != null) {
                        Runnable cb = onVcfAdded;
                        onVcfAdded = null;  // one-shot callback
                        Platform.runLater(cb);
                    }
                }
                
                List<String> unmappedSamples = vcfData.loader.getUnmappedSamples();
                if (!unmappedSamples.isEmpty()) {
                    SampleRegistry registry = ServiceRegistry.getInstance().getSampleRegistry();
                    boolean addedTracks = false;
                    for (String sampleName : unmappedSamples) {
                        if (registry.findTrackMatchingName(sampleName) != null) {
                            continue;
                        }
                        SampleTrack track = new SampleTrack(sampleName);
                        registry.getSampleTracks().add(track);
                        registry.getSampleList().add(sampleName);
                        addedTracks = true;
                    }
                    vcfData.loader.updateMapping();
                    if (addedTracks) {
                        registry.includeNewTracksAtEndResetHeight();
                        if (!suppressUiUpdates) {
                            GenomicCanvas.update.set(!GenomicCanvas.update.get());
                        }
                    }
                }

                Path attachedVcfPath = vcfData.file.toPath();
                SampleDataManager.attachVcfSamplesToMappedTracks(
                    vcfData.loader, attachedVcfPath);
                SampleDataManager.attachMatchingBamsForMappedTracks(
                    vcfData.loader, attachedVcfPath);
                
                if (vcfData.loader.getMappedSampleCount() == 0) {
                    System.err.println("Warning: Could not create or map any VCF samples.");
                }

                // Header fully parsed; close reader and release from loader to free VCFHeader and tabix index
                try { vcfData.reader.close(); } catch (IOException ignored) {}
                vcfData.reader = null;
                vcfData.loader.setVcfReader(null);

                UserPreferences.addRecentFile("VCF", file);
                ProjectSessionState.get().markDirty();

                // Quiet mate-index prep, then fire onComplete so the first chrom load
                // already has TRA mates — avoids a second loading flash afterward.
                finishOpenAfterMateIndex(vcfData, onComplete);
            });
    }

    /** Trigger variant load for every visible stack: cached chromosome, else the on-screen window. */
    public void loadVariantsForCurrentView() {
        // Visible-but-never-opened project VCFs register here (not on checkbox) so the
        // track settings menu stays open for “Apply settings to all”.
        org.baseplayer.io.SampleDataManager.ensureVisibleVcfsRegistered(() -> {
            syncCurrentFilterFromOpenAnalysisManager();
            DrawStackManager stackManager = ServiceRegistry.getInstance().getDrawStackManager();
            if (stackManager.isEmpty() || loadedVcfs.isEmpty()) {
                return;
            }
            for (DrawStack stack : stackManager.getStacks()) {
                loadVariantsForStack(stack);
            }
        });
    }

    /**
     * Attach or load variants for one stack. Reuses a chromosome cache when present;
     * otherwise streams only the current view (same as gene-search region loads).
     */
    public void loadVariantsForStack(DrawStack stack) {
        if (stack == null || loadedVcfs.isEmpty()) {
            return;
        }
        String chrom = stack.getChromosome();
        if (chrom == null || chrom.isBlank()) {
            return;
        }
        long[] range = variantLoadRangeForStack(stack);
        loadRegionVariants(chrom, range[0], range[1]);
    }

    /**
     * Visibility toggles: stream only the on-screen window. Never escalate to a
     * full-chromosome scan (projects often restore at chrom scale; one checkbox
     * must not materialize every VCF across the contig).
     */
    public void loadVariantsForVisibleWindowOnly() {
        org.baseplayer.io.SampleDataManager.ensureVisibleVcfsRegistered(() -> {
            syncCurrentFilterFromOpenAnalysisManager();
            DrawStackManager stackManager = ServiceRegistry.getInstance().getDrawStackManager();
            if (stackManager.isEmpty() || loadedVcfs.isEmpty() || !hasVisibleVcfSample()) {
                return;
            }
            for (DrawStack stack : stackManager.getStacks()) {
                if (stack == null) {
                    continue;
                }
                String chrom = stack.getChromosome();
                if (chrom == null || chrom.isBlank()) {
                    continue;
                }
                if (isFullChromosomeView(stack)) {
                    continue;
                }
                long[] range = visibleWindowRange(stack);
                loadRegionVariants(chrom, range[0], range[1]);
            }
        });
    }

    /** Non-empty cached alleles already cover each visible stack's current window. */
    public boolean currentViewHasCachedAlleles() {
        DrawStackManager stackManager = ServiceRegistry.getInstance().getDrawStackManager();
        if (stackManager.isEmpty()) {
            return false;
        }
        boolean any = false;
        for (DrawStack stack : stackManager.getStacks()) {
            if (stack == null) {
                continue;
            }
            String chrom = stack.getChromosome();
            if (chrom == null || chrom.isBlank()) {
                return false;
            }
            VariantList list = findCachedVariantList(chrom);
            if (list == null || list.isEmpty()) {
                return false;
            }
            long[] range = isFullChromosomeView(stack)
                ? variantLoadRangeForStack(stack)
                : visibleWindowRange(stack);
            if (!list.isRegionLoaded(range[0], range[1])) {
                return false;
            }
            any = true;
        }
        return any;
    }

    /** True when any stack is showing the whole contig (chrom overview). */
    public boolean isAnyStackAtFullChromosomeView() {
        DrawStackManager stackManager = ServiceRegistry.getInstance().getDrawStackManager();
        for (DrawStack stack : stackManager.getStacks()) {
            if (isFullChromosomeView(stack)) {
                return true;
            }
        }
        return false;
    }

    /** Full chromosome when the stack is at chrom scale; otherwise the visible window. */
    private static long[] variantLoadRangeForStack(DrawStack stack) {
        if (isFullChromosomeView(stack)) {
            return new long[] { 1L, Math.max(2L, (long) (stack.chromSize + 1)) };
        }
        return visibleWindowRange(stack);
    }

    private static long[] visibleWindowRange(DrawStack stack) {
        long viewStart = Math.max(1L, (long) stack.getViewStart());
        long viewEnd = (long) stack.getViewEnd();
        if (viewEnd <= viewStart) {
            viewEnd = viewStart + 1;
        }
        return new long[] { viewStart, viewEnd };
    }

    private static boolean isFullChromosomeView(DrawStack stack) {
        if (stack == null) {
            return false;
        }
        long viewStart = Math.max(1L, (long) stack.getViewStart());
        long viewEnd = (long) stack.getViewEnd();
        return viewStart <= 1 && viewEnd >= (long) stack.chromSize;
    }

    
    /**
     * Load variants for a specific genomic region using VCF index for efficient seeking.
     * Useful for gene searches or narrowly-focused region navigation.
     * Uses the same filtering and caching as chromosome loads but only queries the specified region.
     * 
     * @param chromosome chromosome name
     * @param start region start (1-based inclusive)
     * @param end region end (1-based inclusive)
     */
    public synchronized void loadRegionVariants(String chromosome, long start, long end) {
        loadRegionVariants(chromosome, start, end, false);
    }

    public synchronized void loadRegionVariants(
        String chromosome,
        long start,
        long end,
        boolean manualChromosomeSelection) {
        loadRegionVariants(chromosome, start, end, manualChromosomeSelection, -1L, -1L);
    }

    /**
     * Load variants for a region. When {@code coreStart}/{@code coreEnd} are valid
     * (gene body), cache reuse succeeds if that core is already loaded even when
     * the padded {@code start}/{@code end} view overhangs the cache.
     */
    public void loadRegionVariants(
        String chromosome,
        long start,
        long end,
        boolean manualChromosomeSelection,
        long coreStart,
        long coreEnd) {
        // Defer open of newly enabled project VCFs until load — not on checkbox.
        if (org.baseplayer.io.SampleDataManager.hasUnregisteredVisibleVcfs()) {
            final String chrom = chromosome;
            org.baseplayer.io.SampleDataManager.ensureVisibleVcfsRegistered(() ->
                loadRegionVariantsAfterRegister(
                    chrom, start, end, manualChromosomeSelection, coreStart, coreEnd));
            return;
        }
        loadRegionVariantsAfterRegister(
            chromosome, start, end, manualChromosomeSelection, coreStart, coreEnd);
    }

    private synchronized void loadRegionVariantsAfterRegister(
        String chromosome,
        long start,
        long end,
        boolean manualChromosomeSelection,
        long coreStart,
        long coreEnd) {
        syncCurrentFilterFromOpenAnalysisManager();
        if (!manualChromosomeSelection) {
            pendingManualChromosomeScrollTarget = null;
        }
        lastLoadManualChromosomeSelection = false;

        chromosome = ChromosomeNames.strip(chromosome);
        if (chromosome == null || chromosome.isBlank() || loadedVcfs.isEmpty()) {
            return;
        }
        // Sidebar unchecked VCFs stay registered but must not trigger chrom/gene streams.
        if (!hasVisibleVcfSample()) {
            return;
        }

        if (manualChromosomeSelection) {
            pendingManualChromosomeScrollTarget = chromosome;
            lastLoadManualChromosomeSelection = true;
        }

        VariantFilter requestFilterSnapshot = loadTimeFilterSnapshot();
        VariantList cachedVariants = findCachedVariantList(chromosome);
        
        if (shouldReuseCachedVariants(chromosome, start, end, cachedVariants, requestFilterSnapshot)
            || shouldReuseCachedVariants(chromosome, coreStart, coreEnd, cachedVariants, requestFilterSnapshot)) {
            putVariantList(chromosome, cachedVariants);
            // Mate index may have finished after this chrom was first cached — project now.
            projectMateBreakpoints(chromosome, cachedVariants, start, end);
            // Only mark the requested view as fetched when fully covered; core-only
            // hits leave Load Region visible for padded overhang.
            if (cachedVariants != null && cachedVariants.isRegionLoaded(start, end)) {
                markVcfRegionFetched(chromosome, start, end, cachedVariants);
            }
            displayCachedVariants(chromosome, cachedVariants);
            return;
        }

        // Another visible stack's chromosome waits; preempt loads no stack still needs
        // (e.g. gene search switched the only stack to a different chromosome).
        if (loading && activeChromosomeLoadTask != null && !activeChromosomeLoadTask.isCompleted()) {
            if (!sameChromosomeName(loadingChromosome, chromosome)) {
                if (isChromosomeVisibleOnAnyStack(loadingChromosome)) {
                    enqueuePendingLoad(chromosome, start, end);
                    return;
                }
                cancelActiveChromosomeLoad();
            } else if (loadingRegionStart <= start && loadingRegionEnd >= end) {
                return;
            } else if (shouldResetVariantListBeforeLoad(cachedVariants, requestFilterSnapshot)) {
                cancelActiveChromosomeLoad();
            } else {
                enqueuePendingLoad(chromosome, start, end);
                return;
            }
        }

        // Prefer the existing aliased list; never create a parallel empty list under chr/non-chr.
        VariantList variantList = cachedVariants;
        if (variantList == null) {
            variantList = new VariantList(chromosome);
        }
        putVariantList(chromosome, variantList);

        boolean fullChromCached = isFullChromosomeCached(variantList);
        boolean partialRequest = !isFullChromosomeRequest(chromosome, start, end);
        boolean vcfCountMatches = variantList.getVcfCountWhenLoaded() == loadedVcfs.size();

        if (fullChromCached
            && partialRequest
            && variantList.isAnnotated()
            && vcfCountMatches
            && !variantList.isEmpty()) {
            projectMateBreakpoints(chromosome, variantList, start, end);
            markVcfRegionFetched(chromosome, start, end, variantList);
            displayCachedVariants(chromosome, variantList);
            return;
        }

        final int previouslyLoadedVcfCount = variantList.getVcfCountWhenLoaded();
        final boolean filterCompatible = isFilterCompatible(variantList, requestFilterSnapshot);
        final boolean incrementalAppend = !variantList.isEmpty()
            && previouslyLoadedVcfCount > 0
            && previouslyLoadedVcfCount < loadedVcfs.size()
            && filterCompatible;

        if (shouldResetVariantListBeforeLoad(variantList, requestFilterSnapshot)) {
            // Filter change or VCF removal — rematerialize the requested window only.
            // Expanding partial → full chrom turned gene re-nav into a whole-chrom stream.
            System.err.printf(
                "[VcfManager] RESET chrom=%s listSize=%d loadedVcfs=%d->%d filterCompatible=%s%n",
                chromosome,
                variantList.size(),
                previouslyLoadedVcfCount,
                loadedVcfs.size(),
                filterCompatible);
            clearOverlapScanFlags(chromosome);
            variantList.clear();
        } else if (incrementalAppend) {
            // New VCFs only: cover whatever the list already claims so cache stays consistent.
            System.err.printf(
                "[VcfManager] APPEND chrom=%s listSize=%d streamVcfs=%d..%d%n",
                chromosome,
                variantList.size(),
                previouslyLoadedVcfCount,
                loadedVcfs.size());
            long[] cover = regionToStreamForIncrementalAppend(chromosome, variantList, start, end);
            start = cover[0];
            end = cover[1];
        } else {
            System.err.printf(
                "[VcfManager] LOAD chrom=%s listSize=%d loadedCount=%d vcfCount=%d filterCompatible=%s empty=%s%n",
                chromosome,
                variantList.size(),
                previouslyLoadedVcfCount,
                loadedVcfs.size(),
                filterCompatible,
                variantList.isEmpty());
        }

        // Clear canvases only for stacks showing this chromosome; other stacks keep theirs.
        clearVariantListsForChromosome(chromosome);
        lastLoadedChromosome = chromosome;
        loadingChromosome = chromosome;
        loadingRegionStart = start;
        loadingRegionEnd = end;
        variantsRevision.incrementAndGet();
        Platform.runLater(() -> GenomicCanvas.update.set(!GenomicCanvas.update.get()));

        final long regionLoadGeneration = chromosomeLoadGeneration.incrementAndGet();
        final String targetChromosome = chromosome;
        final long regionStart = start;
        final long regionEnd = end;
        final VariantFilter loadFilterSnapshot = loadTimeFilterSnapshot();
        final Set<VcfVariantType> knownTypesBeforeLoad = getSessionAvailableTypes();
        final Set<VcfVariantType> autoAdmittedTypes = EnumSet.noneOf(VcfVariantType.class);
        loading = true;
        final int vcfCountBefore = loadedVcfs.size();
        final VariantList mergedList = variantList;
        // Populate first; annotation runs once after all selected VCFs are streamed.
        mergedList.setAnnotated(false);

        // Append path: only newly registered VCFs. Region fill / rematerialize: all open VCFs.
        final int streamFromIndex = incrementalAppend
            ? Math.min(previouslyLoadedVcfCount, loadedVcfs.size())
            : 0;
        final List<VcfData> vcfsToStream = new ArrayList<>(
            loadedVcfs.subList(streamFromIndex, loadedVcfs.size()));

        String loadLabel = incrementalAppend
            ? "Appending variants for " + chromosome + ":" + start + "-" + end + "…"
            : "Loading variants for " + chromosome + ":" + start + "-" + end + "…";

        activeChromosomeLoadTask = ThreadRunner.get().submit(loadLabel,
            () -> {
                try {
                    final int totalMappedSamples = Math.max(1,
                        vcfsToStream.stream()
                            .mapToInt(vcf -> Math.max(1, vcf.loader.getMappedSampleCount()))
                            .sum());

                    org.baseplayer.services.LoadingManager.get().setProgress(0, totalMappedSamples);

                    long phaseStartNs = System.nanoTime();
                    // Phase 1: same populate path as annotate-all (shared cursor + merge).
                    streamVcfsIntoList(
                        targetChromosome,
                        regionStart,
                        regionEnd,
                        mergedList,
                        vcfsToStream,
                        loadFilterSnapshot,
                        knownTypesBeforeLoad,
                        autoAdmittedTypes,
                        (done, total) -> org.baseplayer.services.LoadingManager.get()
                            .setProgress(done, totalMappedSamples),
                        () -> regionLoadGeneration != chromosomeLoadGeneration.get()
                            || Thread.currentThread().isInterrupted(),
                        null);
                    // TRA/BND records live on their primary contig; project mate breakpoints
                    // from already-cached chromosomes so the mate stack can draw them.
                    projectMateBreakpoints(targetChromosome, mergedList, regionStart, regionEnd);

                    VariantList result = mergedList;
                    long streamNs = System.nanoTime() - phaseStartNs;

                    // Phase 2+: gene annotate → optional control AF → table rows on this
                    // same ThreadRunner task (one overlay / one spinner for the whole tail).
                    phaseStartNs = System.nanoTime();
                    updateVariantLoadPhase(activeChromosomeLoadTask, "Annotating");
                    VariantAnnotator annotator = new VariantAnnotator(
                        ServiceRegistry.getInstance().getReferenceGenomeService());
                    annotator.annotate(result, targetChromosome);
                    noteObservedEffectsFromList(result);
                    long annotateNs = System.nanoTime() - phaseStartNs;

                    phaseStartNs = System.nanoTime();
                    result.retainVariants(loadFilterSnapshot::passesCacheRetention);
                    result.rebuildVisibleChain(loadFilterSnapshot);
                    result.setAnnotated(true);
                    long rebuildNs = System.nanoTime() - phaseStartNs;

                    VariantFilter tableFilter = currentFilter != null
                        ? currentFilter.copy()
                        : loadFilterSnapshot.copy();
                    Object tablePayload = null;
                    PostLoadTablePort tables = AnalysisManagerFacade.getPostLoadTables();
                    if (tables != null) {
                        tablePayload = tables.buildPostLoadTablesOnWorker(
                            result, targetChromosome, tableFilter, activeChromosomeLoadTask);
                    }

                    System.err.printf(
                        "[VcfManager] timing chrom=%s vcfsStreamed=%d listSize=%d stream=%.2fs annotate=%.2fs rebuild=%.2fs%n",
                        targetChromosome,
                        vcfsToStream.size(),
                        result.size(),
                        streamNs / 1e9,
                        annotateNs / 1e9,
                        rebuildNs / 1e9);

                    return new RegionLoadOutcome(result, tablePayload);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            },
            outcome -> {
                if (regionLoadGeneration != chromosomeLoadGeneration.get()) {
                    return;
                }

                loading = false;
                loadingChromosome = null;
                activeChromosomeLoadTask = null;
                if (outcome == null || outcome.variants() == null) {
                    ServiceRegistry.getInstance().getRegionFetchCache().notifyChanged();
                    // Interrupted / empty outcome: still refresh AM so seeded effect
                    // categories appear without waiting for a successful annotate.
                    GenomicCanvas.update.set(!GenomicCanvas.update.get());
                    startNextPendingChromosomeLoad();
                    return;
                }
                VariantList result = outcome.variants();

                // More VCFs arrived during populate — append only the new ones (no full rematerialize).
                if (loadedVcfs.size() > vcfCountBefore) {
                    result.setVcfCountWhenLoaded(vcfCountBefore);
                    // Record coverage from this populate pass so the append covers the same span.
                    long fullLoadEnd = resolveChromosomeLoadEnd(targetChromosome);
                    if (regionStart <= 1 && regionEnd >= (fullLoadEnd - 1)) {
                        result.addLoadedRegion(1, Long.MAX_VALUE);
                    } else {
                        result.addLoadedRegion(regionStart, regionEnd);
                    }
                    result.setLoadedFilterKey(loadFilterSnapshot.toLoadIdentityKey());
                    result.setLoadedFilter(loadFilterSnapshot.copy());
                    Platform.runLater(() -> loadRegionVariants(targetChromosome, regionStart, regionEnd));
                    return;
                }

                markVcfRegionFetched(targetChromosome, regionStart, regionEnd, result);
                long fullLoadEnd = resolveChromosomeLoadEnd(targetChromosome);
                if (regionStart <= 1 && regionEnd >= (fullLoadEnd - 1)) {
                    // Mark as full-chromosome coverage to maximize future cache reuse checks.
                    result.addLoadedRegion(1, Long.MAX_VALUE);
                } else {
                    result.addLoadedRegion(regionStart, regionEnd);
                }
                // Persist any first-seen types admitted during this load into the
                // session filter so later visibility rebuilds do not hide them.
                final Set<VcfVariantType> admittedCopy;
                synchronized (autoAdmittedTypes) {
                    admittedCopy = autoAdmittedTypes.isEmpty()
                        ? Set.of()
                        : EnumSet.copyOf(autoAdmittedTypes);
                    if (!admittedCopy.isEmpty() && currentFilter != null) {
                        for (VcfVariantType type : admittedCopy) {
                            currentFilter.admitType(type);
                        }
                    }
                }
                // Cache identity must match the next loadTimeFilterSnapshot() after admits
                // (and VM UI sync). Storing the pre-admit stream snapshot made gene re-nav
                // look like a filter change → rematerialize.
                VariantFilter identityFilter = loadTimeFilterSnapshot();
                result.setLoadedFilterKey(identityFilter.toLoadIdentityKey());
                result.setLoadedFilter(identityFilter.copy());
                result.setAnnotated(true);
                result.setVcfCountWhenLoaded(loadedVcfs.size());

                updateCanvasesWithVariants(result);
                calculateDensityOnAllCanvases();
                variantsRevision.incrementAndGet();

                if (!admittedCopy.isEmpty() && currentFilter != null) {
                    AnalysisManagerFacade.loadFilterState(currentFilter);
                }
                // Apply prebuilt tables before the global update so loadData does not
                // start a second annotate/table ThreadRunner task.
                PostLoadTablePort tables = AnalysisManagerFacade.getPostLoadTables();
                if (tables != null && outcome.tablePayload() != null) {
                    tables.applyPostLoadTables(outcome.tablePayload(), result);
                }

                GenomicCanvas.update.set(!GenomicCanvas.update.get());

                fireAndClearChromosomeReadyCallback();
                startNextPendingChromosomeLoad();
            });
        if (activeChromosomeLoadTask != null) {
            activeChromosomeLoadTask.onCancel(() -> finishCancelledChromosomeLoad(true));
        }
    }

    /** Outcome of a region load: variants plus optional prebuilt Analysis tables. */
    private record RegionLoadOutcome(VariantList variants, Object tablePayload) {}

    private void markVcfRegionFetched(
        String chromosome, long start, long end, VariantList loadedList) {
        RegionFetchCache cache = ServiceRegistry.getInstance().getRegionFetchCache();
        if (isFullChromosomeCached(loadedList) || isFullChromosomeRequest(chromosome, start, end)) {
            cache.markFetched("VCF", chromosome, 1, Long.MAX_VALUE);
        } else {
            cache.markFetched("VCF", chromosome, start, end);
        }
    }

    private void syncCurrentFilterFromOpenAnalysisManager() {
        VariantFilter fromUi = AnalysisManagerFacade.snapshotUiFilter();
        if (fromUi != null) {
            this.currentFilter = fromUi;
        }
    }

    /**
     * Copy of {@link #currentFilter} with empty class slices expanded for load only.
     * Does not mutate the UI / session filter (so pass-all does not feed legends or saves).
     */
    private VariantFilter loadTimeFilterSnapshot() {
        return loadTimeFilterSnapshot(currentFilter);
    }

    private static VariantFilter loadTimeFilterSnapshot(VariantFilter filter) {
        VariantFilter snap = filter == null ? new VariantFilter() : filter.copy();
        snap.ensureUnobservedClassSlicesPassAll();
        return snap;
    }

    private void fireAndClearChromosomeReadyCallback() {
        Runnable cb = onChromosomeVariantsReady;
        if (cb != null) {
            onChromosomeVariantsReady = null;
            Platform.runLater(cb);
        }
    }

    /**
     * Full rematerialize only when the load-time filter changed or VCFs were removed.
     * Adding VCFs is handled by incremental append (stream new files only).
     */
    private boolean shouldResetVariantListBeforeLoad(VariantList cachedVariants, VariantFilter requestedFilter) {
        if (cachedVariants == null || cachedVariants.isEmpty()) {
            return false;
        }

        int loadedCount = cachedVariants.getVcfCountWhenLoaded();
        if (loadedCount > loadedVcfs.size()) {
            // Samples were unloaded — cannot surgically drop their calls; rebuild.
            return true;
        }

        return !isFilterCompatible(cachedVariants, requestedFilter);
    }

    private static boolean isFilterCompatible(VariantList cachedVariants, VariantFilter requestedFilter) {
        if (cachedVariants == null) {
            return false;
        }
        // Load identity ignores display-only cohort fields that change as samples open.
        String requestedKey = requestedFilter != null ? requestedFilter.toLoadIdentityKey() : null;
        return java.util.Objects.equals(cachedVariants.getLoadedFilterKey(), requestedKey);
    }

    /**
     * Region the newly added VCFs must cover so the merged cache stays consistent
     * with {@link VariantList#getLoadedRegions()} / full-chromosome markers.
     */
    private long[] regionToStreamForIncrementalAppend(
            String chromosome, VariantList list, long requestStart, long requestEnd) {
        if (isFullChromosomeCached(list)) {
            return new long[] { 1L, resolveChromosomeLoadEnd(chromosome) };
        }
        long start = requestStart;
        long end = requestEnd;
        for (VariantList.LoadedRegion region : list.getLoadedRegions()) {
            if (region == null) {
                continue;
            }
            start = Math.min(start, region.start);
            end = Math.max(end, region.end);
        }
        if (end >= Long.MAX_VALUE / 4) {
            return new long[] { 1L, resolveChromosomeLoadEnd(chromosome) };
        }
        return new long[] { start, end };
    }

    private boolean shouldReuseCachedVariants(String chromosome, long start, long end,
                                              VariantList cachedVariants, VariantFilter requestedFilter) {
        if (cachedVariants == null) {
            return false;  // No variants cached for this chromosome
        }
        if (start < 0 || end < start) {
            return false;
        }

        if (!cachedVariants.isRegionLoaded(start, end)) {
            return false;  // Requested region not yet loaded
        }

        if (cachedVariants.getVcfCountWhenLoaded() != loadedVcfs.size()) {
            return false;  // VCF count changed - must reload to merge with new VCFs
        }

        String requestedKey = requestedFilter != null ? requestedFilter.toLoadIdentityKey() : null;
        String loadedKey = cachedVariants.getLoadedFilterKey();
        if (java.util.Objects.equals(requestedKey, loadedKey)) {
            return true;
        }

        // Filter key often drifts after a load (auto-admit types, VM UI sync) even though
        // the alleles for this window are already in memory. Re-streaming a gene/region on
        // every analysis-table double-click is wrong. Keep filter identity as a gate only
        // for full-chromosome requests so reloadChromosomeForFilter still rematerializes.
        // Looser filters that need new alleles use the VM "Reload needed" banner.
        return !isFullChromosomeRequest(chromosome, start, end);
    }

    /** True when at least one open track has a visible VCF sample entry. */
    public boolean hasVisibleVcfSample() {
        SampleRegistry registry = ServiceRegistry.getInstance().getSampleRegistry();
        if (registry == null) {
            return false;
        }
        for (SampleTrack track : registry.getSampleTracks()) {
            if (track == null) {
                continue;
            }
            for (Sample sample : track.getSamples()) {
                if (sample != null
                    && sample.getDataType() == Sample.DataType.VCF
                    && sample.visible) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isFullChromosomeCached(VariantList list) {
        if (list == null) {
            return false;
        }
        // Session install and full-chrom loads mark coverage with end = Long.MAX_VALUE.
        return list.isRegionLoaded(1, Long.MAX_VALUE / 4);
    }

    private boolean isFullChromosomeRequest(String chromosome, long start, long end) {
        if (start > 1) {
            return false;
        }
        long fullEnd = resolveChromosomeLoadEnd(chromosome);
        return end >= (fullEnd - 1);
    }

    /**
     * Store {@code list} under a single canonical chromosome key.
     * Alias resolution belongs in {@link #findCachedVariantList} — never dual-index
     * the same instance (that duplicates rows in Variant Manager).
     */
    private void putVariantList(String requestedChromosome, VariantList list) {
        if (list == null) {
            return;
        }
        // After New Project / closeCurrentVcf, reject annotate-all or load races that
        // would re-anchor large SV graphs in the singleton cache with no open VCF.
        if (loadedVcfs.isEmpty()) {
            return;
        }
        String canonical = canonicalChromosomeKey(requestedChromosome, list);
        // Drop any stale alias keys that still point at this instance.
        variantCache.entrySet().removeIf(entry -> entry.getValue() == list);
        variantCache.put(canonical, list);
    }

    private static String canonicalChromosomeKey(String requestedChromosome, VariantList list) {
        if (list != null) {
            String fromList = list.getChromosome();
            if (fromList != null && !fromList.isBlank()) {
                return ChromosomeNames.strip(fromList);
            }
        }
        return ChromosomeNames.strip(requestedChromosome);
    }

    private void displayCachedVariants(String chromosome, VariantList cachedVariants) {
        lastLoadedChromosome = chromosome;
        updateCanvasesWithVariants(cachedVariants);
        calculateDensityOnAllCanvases();
        variantsRevision.incrementAndGet();
        GenomicCanvas.update.set(!GenomicCanvas.update.get());
        fireAndClearChromosomeReadyCallback();
    }

    private void updateCanvasesWithVariants(VariantList justLoaded) {
        if (!Platform.isFxApplicationThread()) {
            Platform.runLater(() -> updateCanvasesWithVariants(justLoaded));
            return;
        }
        // Match stream/cache identity: empty unobserved class slices pass-all until
        // Analysis Manager syncs checkbox state via applyFiltersNow.
        VariantFilter presentFilter = loadTimeFilterSnapshot(currentFilter);
        if (justLoaded != null) {
            justLoaded.ensureVisibleChain(presentFilter);
        }
        DrawStackManager stackManager = ServiceRegistry.getInstance().getDrawStackManager();
        for (DrawStack stack : stackManager.getStacks()) {
            VariantList list = findCachedVariantList(stack.getChromosome());
            if (list == null) {
                if (stack.sampleTrackCanvas != null) {
                    stack.sampleTrackCanvas.clearVariantList();
                }
                if (stack.sampleAggregateCanvas != null) {
                    stack.sampleAggregateCanvas.clearVariantList();
                }
                continue;
            }
            list.ensureVisibleChain(presentFilter);
            // Attach lists only — EventCoordinator paints via GenomicCanvas.update.
            // Drawing here + toggling update nested GC writes and corrupted NGCanvas.
            if (stack.sampleTrackCanvas != null) {
                stack.sampleTrackCanvas.setVariantList(list);
            }
            if (stack.sampleAggregateCanvas != null) {
                stack.sampleAggregateCanvas.setVariantList(list);
            }
        }
    }

    private void clearVariantListsForChromosome(String chromosome) {
        DrawStackManager stackManager = ServiceRegistry.getInstance().getDrawStackManager();
        for (DrawStack stack : stackManager.getStacks()) {
            if (!sameChromosomeName(stack.getChromosome(), chromosome)) {
                continue;
            }
            if (stack.sampleTrackCanvas != null) {
                stack.sampleTrackCanvas.clearVariantList();
            }
            if (stack.sampleAggregateCanvas != null) {
                stack.sampleAggregateCanvas.clearVariantList();
            }
        }
    }

    private void startNextPendingChromosomeLoad() {
        while (!pendingChromosomeLoads.isEmpty()) {
            PendingLoad next = pendingChromosomeLoads.remove(pendingChromosomeLoads.keySet().iterator().next());
            if (next == null || next.chromosome() == null || next.chromosome().isBlank()) {
                continue;
            }
            // Drop pending loads for chromosomes no stack still shows (e.g. after gene search).
            if (!isChromosomeVisibleOnAnyStack(next.chromosome())) {
                continue;
            }
            VariantList cached = findCachedVariantList(next.chromosome());
            if (cached != null && shouldReuseCachedVariants(next.chromosome(), next.start(), next.end(),
                    cached, loadTimeFilterSnapshot())) {
                displayCachedVariants(next.chromosome(), cached);
                continue;
            }
            loadRegionVariants(next.chromosome(), next.start(), next.end());
            return;
        }
    }

    /** Cancel the in-flight load and invalidate its generation so stale results are dropped. */
    private void cancelActiveChromosomeLoad() {
        if (activeChromosomeLoadTask != null && !activeChromosomeLoadTask.isCompleted()) {
            // RunnerTask.cancel → onCancel → finishCancelledChromosomeLoad.
            activeChromosomeLoadTask.cancel();
            return;
        }
        finishCancelledChromosomeLoad(false);
    }

    /**
     * Clear chrom-load ownership after user Cancel or preemption, and refresh Analysis
     * Manager so seeded effect categories can appear without a successful annotate.
     */
    private void finishCancelledChromosomeLoad(boolean bumpCanvas) {
        chromosomeLoadGeneration.incrementAndGet();
        activeChromosomeLoadTask = null;
        loading = false;
        loadingChromosome = null;
        if (!bumpCanvas) {
            return;
        }
        Platform.runLater(() -> {
            ServiceRegistry.getInstance().getRegionFetchCache().notifyChanged();
            GenomicCanvas.update.set(!GenomicCanvas.update.get());
        });
    }

    private boolean isChromosomeVisibleOnAnyStack(String chromosome) {
        if (chromosome == null || chromosome.isBlank()) {
            return false;
        }
        DrawStackManager stackManager = ServiceRegistry.getInstance().getDrawStackManager();
        for (DrawStack stack : stackManager.getStacks()) {
            if (sameChromosomeName(stack.getChromosome(), chromosome)) {
                return true;
            }
        }
        return false;
    }

    private void enqueuePendingLoad(String chromosome, long start, long end) {
        String key = ChromosomeNames.key(chromosome);
        PendingLoad existing = pendingChromosomeLoads.get(key);
        if (existing == null) {
            pendingChromosomeLoads.put(key, new PendingLoad(chromosome, start, end));
            return;
        }
        pendingChromosomeLoads.put(key, new PendingLoad(
            existing.chromosome(),
            Math.min(existing.start(), start),
            Math.max(existing.end(), end)));
    }

    private record PendingLoad(String chromosome, long start, long end) {}

    private static boolean sameChromosomeName(String a, String b) {
        return ChromosomeNames.equals(a, b);
    }

    private static String chromosomeAliasKey(String chrom) {
        return ChromosomeNames.key(chrom);
    }

    private void calculateDensityOnAllCanvases() {
        DrawStackManager stackManager = ServiceRegistry.getInstance().getDrawStackManager();
        for (DrawStack stack : stackManager.getStacks()) {
            if (stack.sampleAggregateCanvas != null) {
                stack.sampleAggregateCanvas.forceCalculateDensity();
            }
        }
    }

    public void closeCurrentVcf() {
        // Invalidate in-flight region loads and annotate-all puts before dropping VCFs,
        // otherwise a racing putVariantList can repopulate the cache after clear.
        cancelActiveLoadsForCacheClear();

        for (VcfData vcfData : loadedVcfs) {
            try {
                if (vcfData.reader != null) vcfData.reader.close();
            } catch (IOException e) {
                System.err.println("Error closing VCF: " + e.getMessage());
            }
        }
        loadedVcfs.clear();

        // Break node chains while lists may still be held by density threads / disposed UI.
        for (VariantList list : variantCache.values()) {
            if (list != null) {
                list.clear();
            }
        }
        variantCache.clear();
        lastLoadedChromosome = null;
        variantsRevision.incrementAndGet();
        // New Project / Clear All: return to pass-all so the next VCF is not hidden by
        // the previous project's type/effect/comparison thresholds.
        currentFilter = new VariantFilter();
        filterGeneration.incrementAndGet();
        clearCanvasTypeVisibility();
        onChromosomeVariantsReady = null;
        TranscriptCdsCache.getInstance().clearMemory();
        ServiceRegistry.getInstance().getRegionFetchCache().clear("VCF");

        clearVariantListsFromCanvases();
        org.baseplayer.controllers.MenuBarController.updateAnalysisManagerButtonVisibility();
    }
    
    /**
     * Check if any VCF files are currently loaded.
     */
    public boolean hasVcfLoaded() {
        return !loadedVcfs.isEmpty();
    }
    
    public int getLoadedVcfCount() {
        return loadedVcfs.size();
    }
    
    public List<File> getLoadedVcfFiles() {
        List<File> files = new ArrayList<>();
        for (VcfData vcfData : loadedVcfs) {
            files.add(vcfData.file);
        }
        return files;
    }

    /** Snapshot of currently registered VCF registry entries (order preserved). */
    public synchronized List<VcfData> getLoadedVcfDataSnapshot() {
        return List.copyOf(loadedVcfs);
    }

    public ThreadRunner.RunnerTask annotateAllReferenceChromosomes(
        VariantFilter filter,
        List<String> chromosomes,
        Consumer<AllChromosomeProgress> onProgress,
        Consumer<AllChromosomeAnnotationResult> onComplete) {
        return annotateAllReferenceChromosomes(
            filter, chromosomes, onProgress, onComplete, null);
    }

    /**
     * @param afterChromosomeReady optional hook after each chromosome is loaded/gene-annotated
     *        (and on cache reuse). Used to apply control AF per chrom — same order as manual
     *        chromosome switching — instead of a second pass after all chroms finish.
     */
    public ThreadRunner.RunnerTask annotateAllReferenceChromosomes(
        VariantFilter filter,
        List<String> chromosomes,
        Consumer<AllChromosomeProgress> onProgress,
        Consumer<AllChromosomeAnnotationResult> onComplete,
        Consumer<VariantList> afterChromosomeReady) {

        final VariantFilter filterSnapshot = loadTimeFilterSnapshot(filter);
        final List<File> filesSnapshot = getLoadedVcfFiles();
        final int totalChromosomes = chromosomes.size();
        final int samplesPerChromosome = Math.max(1,
            loadedVcfs.stream().mapToInt(vcf -> Math.max(1, vcf.loader.getMappedSampleCount())).sum());
        final int globalSampleTotal = Math.max(1, totalChromosomes * samplesPerChromosome);

        if (filesSnapshot.isEmpty() || chromosomes.isEmpty()) {
            if (onComplete != null) {
                Platform.runLater(() -> onComplete.accept(
                    new AllChromosomeAnnotationResult(false, 0, 0, 0, List.of())));
            }
            return null;
        }

        final ThreadRunner.RunnerTask[] taskRef = new ThreadRunner.RunnerTask[1];
        taskRef[0] = ThreadRunner.get().submit("Annotating all chromosomes…",
            () -> {
                List<String> warnings = new ArrayList<>();
                List<VcfData> batchReaders = openAnnotateAllReaders(filesSnapshot, warnings);
                try {
                    VariantAnnotator annotator = new VariantAnnotator(
                        ServiceRegistry.getInstance().getReferenceGenomeService());

                    int completedChromosomes = 0;
                    int totalRows = 0;
                    final int[] progressState = { 0, 0 }; // [completedChroms, totalRows]

                    org.baseplayer.services.LoadingManager.get().setProgress(0, globalSampleTotal);
                    updateAnnotateAllTaskSuffix(taskRef[0],
                        "0/" + totalChromosomes + " chromosomes, rows: 0");
                    clearAnnotateAllDetail(taskRef[0]);

                    for (String chromosome : chromosomes) {
                        if (Thread.currentThread().isInterrupted()) {
                            break;
                        }

                        final int chromBase = completedChromosomes * samplesPerChromosome;
                        final String chromLabel = chromosome;
                        final int[] lastNotifiedSample = { -1 };
                        updateAnnotateAllTaskSuffix(taskRef[0],
                            chromLabel
                                + " (" + progressState[0] + "/" + totalChromosomes + ")"
                                + ", rows: " + progressState[1]);
                        setAnnotateAllDetail(taskRef[0], "Loading / annotating variants…",
                            0, samplesPerChromosome);
                        int chromosomeRows = buildChromosomeCacheForAnnotation(
                            chromosome,
                            filesSnapshot,
                            filterSnapshot,
                            annotator,
                            warnings,
                            (samplesDoneInChrom, samplesTotalInChrom) -> {
                                int clamped = Math.min(samplesPerChromosome,
                                    Math.max(0, samplesDoneInChrom));
                                // Overall bar stays chromosome/sample advancement.
                                org.baseplayer.services.LoadingManager.get().setProgress(
                                    chromBase + clamped, globalSampleTotal);
                                // Throttle message updates so FX isn't flooded.
                                if (clamped != lastNotifiedSample[0]
                                    && (clamped == 0
                                        || clamped >= samplesPerChromosome
                                        || clamped - lastNotifiedSample[0] >= 1)) {
                                    lastNotifiedSample[0] = clamped;
                                    updateAnnotateAllTaskSuffix(taskRef[0],
                                        chromLabel
                                            + " (" + progressState[0] + "/" + totalChromosomes + ")"
                                            + ", rows: " + progressState[1]);
                                    setAnnotateAllDetail(taskRef[0],
                                        "Loading samples " + clamped + "/" + samplesPerChromosome,
                                        clamped, samplesPerChromosome);
                                }
                            });

                        // Per-chrom control AF / ClinVar — detail bar only; overall suffix stays chrom-level.
                        if (afterChromosomeReady != null && !Thread.currentThread().isInterrupted()) {
                            VariantList built = findCachedVariantList(chromosome);
                            if (built != null) {
                                updateAnnotateAllTaskSuffix(taskRef[0],
                                    chromLabel
                                        + " (" + (progressState[0] + 1) + "/" + totalChromosomes + ")"
                                        + ", rows: " + progressState[1]);
                                setAnnotateAllDetail(taskRef[0],
                                    "Control / ClinVar annotation…", -1, 0);
                                try {
                                    afterChromosomeReady.accept(built);
                                } catch (Throwable t) {
                                    warnings.add("Control AF failed for " + chromosome + ": "
                                        + t.getMessage());
                                }
                                clearAnnotateAllDetail(taskRef[0]);
                            }
                        }

                        completedChromosomes++;
                        totalRows += chromosomeRows;
                        progressState[0] = completedChromosomes;
                        progressState[1] = totalRows;
                        org.baseplayer.services.LoadingManager.get().setProgress(
                            completedChromosomes * samplesPerChromosome, globalSampleTotal);
                        updateAnnotateAllTaskSuffix(taskRef[0],
                            chromosome
                                + " (" + completedChromosomes + "/" + totalChromosomes + ")"
                                + ", rows: " + totalRows);
                        clearAnnotateAllDetail(taskRef[0]);

                        if (onProgress != null) {
                            int completedSnapshot = completedChromosomes;
                            int totalRowsSnapshot = totalRows;
                            String chromosomeSnapshot = chromosome;
                            Platform.runLater(() -> onProgress.accept(new AllChromosomeProgress(
                                chromosomeSnapshot,
                                completedSnapshot,
                                totalChromosomes,
                                totalRowsSnapshot,
                                samplesPerChromosome,
                                globalSampleTotal)));
                        }
                    }

                    boolean cancelled = Thread.currentThread().isInterrupted();
                    if (!cancelled) {
                        // clearAll / reload leaves lastLoadedChromosome null; reattach to an on-screen
                        // stack chrom (or first rebuilt chrom) so UI can find the active list.
                        restoreLastLoadedChromosomeAfterAnnotateAll(chromosomes);

                        // Ensure the chromosome currently on screen matches the annotate-all filter.
                        // Soft filter changes leave loadedFilterKey stale; skip-compatible chroms are fine,
                        // but the active view must never keep pre-filter rows after annotate-all.
                        String active = lastLoadedChromosome;
                        if (active != null && !active.isBlank()) {
                            VariantList activeList = findCachedVariantList(active);
                            String requestedKey = filterSnapshot.toLoadIdentityKey();
                            boolean needsRefresh = activeList == null
                                || !java.util.Objects.equals(requestedKey, activeList.getLoadedFilterKey())
                                || !activeList.isAnnotated();
                            if (needsRefresh) {
                                buildChromosomeCacheForAnnotation(
                                    active,
                                    filesSnapshot,
                                    filterSnapshot,
                                    annotator,
                                    warnings,
                                    null);
                                if (afterChromosomeReady != null
                                        && !Thread.currentThread().isInterrupted()) {
                                    VariantList rebuilt = findCachedVariantList(active);
                                    if (rebuilt != null) {
                                        try {
                                            afterChromosomeReady.accept(rebuilt);
                                        } catch (Throwable t) {
                                            warnings.add("Control AF failed for " + active + ": "
                                                + t.getMessage());
                                        }
                                    }
                                }
                            } else {
                                variantsRevision.incrementAndGet();
                            }
                        } else {
                            variantsRevision.incrementAndGet();
                        }
                        Platform.runLater(() -> {
                            updateCanvasesWithVariants(null);
                            calculateDensityOnAllCanvases();
                            GenomicCanvas.update.set(!GenomicCanvas.update.get());
                        });
                    }
                    return new AllChromosomeAnnotationResult(
                        cancelled,
                        completedChromosomes,
                        totalChromosomes,
                        totalRows,
                        List.copyOf(warnings));
                } finally {
                    closeAnnotateAllReaders(batchReaders);
                }
            },
            result -> {
                if (onComplete != null) {
                    AllChromosomeAnnotationResult safeResult = result;
                    if (safeResult == null) {
                        safeResult = new AllChromosomeAnnotationResult(
                            true,
                            0,
                            totalChromosomes,
                            0,
                            List.of("Annotation failed before completion"));
                    }
                    onComplete.accept(safeResult);
                }
            });
        return taskRef[0];
    }

    /**
     * Open one {@link VcfReader} per annotate-all VCF and keep it on {@link VcfData#reader}
     * for the whole batch so chromosomes reuse header/index handles.
     */
    private List<VcfData> openAnnotateAllReaders(List<File> files, List<String> warnings) {
        List<VcfData> opened = new ArrayList<>();
        if (files == null || files.isEmpty()) {
            return opened;
        }
        synchronized (this) {
            for (File file : files) {
                VcfData match = null;
                for (VcfData vcfData : loadedVcfs) {
                    if (vcfData.file != null && vcfData.file.equals(file)) {
                        match = vcfData;
                        break;
                    }
                }
                if (match == null || match.file == null) {
                    continue;
                }
                if (match.reader != null) {
                    opened.add(match);
                    continue;
                }
                try {
                    match.reader = new VcfReader(match.file.toPath());
                    opened.add(match);
                } catch (IOException e) {
                    if (warnings != null) {
                        warnings.add("Open failed for " + match.file.getName() + ": " + e.getMessage());
                    }
                }
            }
        }
        System.err.printf(
            "[VcfManager] annotate-all readers open=%d/%d%n",
            opened.size(),
            files.size());
        return opened;
    }

    private static void closeAnnotateAllReaders(List<VcfData> opened) {
        if (opened == null || opened.isEmpty()) {
            return;
        }
        for (VcfData vcfData : opened) {
            if (vcfData == null || vcfData.reader == null) {
                continue;
            }
            try {
                vcfData.reader.close();
            } catch (IOException e) {
                System.err.println("Error closing VCF after annotate-all: " + e.getMessage());
            } finally {
                vcfData.reader = null;
                if (vcfData.loader != null) {
                    vcfData.loader.setVcfReader(null);
                }
            }
        }
    }

    private static void updateAnnotateAllTaskSuffix(ThreadRunner.RunnerTask task, String suffix) {
        if (task == null) return;
        task.setProgressSuffix(suffix);
        ThreadRunner.get().notifyDescriptionChanged();
    }

    private static void setAnnotateAllDetail(
            ThreadRunner.RunnerTask task, String detail, int current, int total) {
        if (task != null) {
            task.setDetailMessage(detail != null ? detail : "");
        }
        if (detail == null || detail.isBlank()) {
            org.baseplayer.services.LoadingManager.get().clearDetail();
        } else {
            org.baseplayer.services.LoadingManager.get().setDetailMessage(detail);
            if (total > 0) {
                org.baseplayer.services.LoadingManager.get().setDetailProgress(current, total);
            } else if (current < 0) {
                org.baseplayer.services.LoadingManager.get().setDetailProgress(-1.0);
            }
        }
        ThreadRunner.get().notifyDescriptionChanged();
    }

    private static void clearAnnotateAllDetail(ThreadRunner.RunnerTask task) {
        if (task != null) {
            task.setDetailMessage("");
        }
        org.baseplayer.services.LoadingManager.get().clearDetail();
        ThreadRunner.get().notifyDescriptionChanged();
    }

    /**
     * After annotate-all / reload-all, reattach {@link #lastLoadedChromosome} to a visible
     * stack chrom that now has a cache (cleared reloads leave it null).
     */
    private void restoreLastLoadedChromosomeAfterAnnotateAll(List<String> rebuiltChromosomes) {
        DrawStackManager stackManager = ServiceRegistry.getInstance().getDrawStackManager();
        for (DrawStack stack : stackManager.getStacks()) {
            if (stack == null) {
                continue;
            }
            String chrom = stack.getChromosome();
            if (chrom == null || chrom.isBlank()) {
                continue;
            }
            VariantList list = findCachedVariantList(chrom);
            if (list != null && !list.isEmpty()) {
                lastLoadedChromosome = chrom;
                return;
            }
        }
        if (lastLoadedChromosome != null && findCachedVariantList(lastLoadedChromosome) != null) {
            return;
        }
        if (rebuiltChromosomes != null) {
            for (String chrom : rebuiltChromosomes) {
                VariantList list = findCachedVariantList(chrom);
                if (list != null && !list.isEmpty()) {
                    lastLoadedChromosome = chrom;
                    return;
                }
            }
        }
    }

    private int buildChromosomeCacheForAnnotation(
        String chromosome,
        List<File> files,
        VariantFilter filter,
        VariantAnnotator annotator,
        List<String> warnings,
        java.util.function.BiConsumer<Integer, Integer> onSampleProgress) {

        long loadEnd = resolveChromosomeLoadEnd(chromosome);
        VariantList cachedVariants = findCachedVariantList(chromosome);
        boolean hasCache = cachedVariants != null;
        boolean annotated = hasCache && cachedVariants.isAnnotated();
        boolean nonEmpty = hasCache && !cachedVariants.isEmpty();
        boolean vcfCountMatches = hasCache && cachedVariants.getVcfCountWhenLoaded() == files.size();
        String requestedKey = filter != null ? filter.toLoadIdentityKey() : null;
        boolean filterCompatible = hasCache
            && java.util.Objects.equals(requestedKey, cachedVariants.getLoadedFilterKey());
        boolean fullRegionLoaded = hasCache && isChromosomeFullyLoadedForCache(cachedVariants, loadEnd);

        if (hasCache && annotated && nonEmpty && vcfCountMatches && filterCompatible && fullRegionLoaded) {
            // Keep fetch-cache / loaded-region markers in sync with annotate-all reuse.
            cachedVariants.addLoadedRegion(1, Long.MAX_VALUE);
            markVcfRegionFetched(chromosome, 1, Long.MAX_VALUE, cachedVariants);
            if (onSampleProgress != null) {
                int samples = Math.max(1,
                    loadedVcfs.stream().mapToInt(vcf -> Math.max(1, vcf.loader.getMappedSampleCount())).sum());
                onSampleProgress.accept(samples, samples);
            }
            return cachedVariants.size();
        }

        VariantList variants = cachedVariants != null ? cachedVariants : new VariantList(chromosome);
        putVariantList(chromosome, variants);

        int previouslyLoaded = variants.getVcfCountWhenLoaded();
        boolean canAppend = !variants.isEmpty()
            && previouslyLoaded > 0
            && previouslyLoaded < files.size()
            && filterCompatible
            && fullRegionLoaded
            && previouslyLoaded <= loadedVcfs.size();

        int streamFromIndex = 0;
        if (canAppend) {
            streamFromIndex = previouslyLoaded;
            variants.setAnnotated(false);
        } else {
            clearOverlapScanFlags(chromosome);
            variants.clear();
            previouslyLoaded = 0;
            streamFromIndex = 0;
        }

        final Set<VcfVariantType> knownTypesBeforeLoad = getSessionAvailableTypes();
        List<VcfData> vcfsToStream = new ArrayList<>();
        synchronized (this) {
            for (int fileIndex = streamFromIndex; fileIndex < files.size(); fileIndex++) {
                File file = files.get(fileIndex);
                for (VcfData vcfData : loadedVcfs) {
                    if (vcfData.file != null && vcfData.file.equals(file)) {
                        vcfsToStream.add(vcfData);
                        break;
                    }
                }
            }
        }

        // Phase 1: same populate path as gene/region load (shared cursor + merge).
        long phaseStartNs = System.nanoTime();
        try {
            streamVcfsIntoList(
                chromosome,
                1,
                loadEnd,
                variants,
                vcfsToStream,
                filter,
                knownTypesBeforeLoad,
                null,
                onSampleProgress,
                () -> Thread.currentThread().isInterrupted(),
                warnings);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 0;
        }
        long streamNs = System.nanoTime() - phaseStartNs;

        projectMateBreakpoints(chromosome, variants, 1, loadEnd);

        if (Thread.currentThread().isInterrupted() || variants.isEmpty()) {
            return 0;
        }

        // Phase 2: annotate once (existing alleles keep their annotation).
        // Annotate-all already owns the busy overlay — no separate begin/end flash.
        phaseStartNs = System.nanoTime();
        try {
            annotator.annotate(variants, chromosome);
            noteObservedEffectsFromList(variants);
        } catch (Throwable t) {
            warnings.add("Annotation failed for " + chromosome + ": " + t.getMessage());
            return 0;
        }
        long annotateNs = System.nanoTime() - phaseStartNs;

        phaseStartNs = System.nanoTime();
        variants.retainVariants(filter::passesCacheRetention);
        variants.rebuildVisibleChain(filter);
        long rebuildNs = System.nanoTime() - phaseStartNs;

        // Mark the variants as annotated and store the filter info.
        // Use Long.MAX_VALUE so isFullChromosomeCached / RegionFetchCache agree with
        // loadRegionVariants full-chromosome loads (gene viewports with padding still match).
        String filterKey = filter.toLoadIdentityKey();
        variants.setLoadedFilterKey(filterKey);
        variants.setLoadedFilter(filter.copy());
        variants.setAnnotated(true);
        variants.addLoadedRegion(1, Long.MAX_VALUE);
        variants.setVcfCountWhenLoaded(files.size());
        markVcfRegionFetched(chromosome, 1, Long.MAX_VALUE, variants);
        variantsRevision.incrementAndGet();

        System.err.printf(
            "[VcfManager] annotate-all timing chrom=%s vcfs=%d reusedReaders=%d listSize=%d "
                + "stream=%.2fs annotate=%.2fs rebuild=%.2fs%n",
            chromosome,
            vcfsToStream.size(),
            (int) vcfsToStream.stream().filter(v -> v.reader != null).count(),
            variants.size(),
            streamNs / 1e9,
            annotateNs / 1e9,
            rebuildNs / 1e9);
        return variants.size();
    }

    /**
     * Chromosome list for streaming genomewide Discover/Compare.
     * When {@code discardAfterFold} is true the list is not in {@code variantCache}
     * and should be dropped after folding. When false, the list is an existing cache
     * entry and must be left alone.
     */
    public record ChromFoldSource(VariantList list, boolean discardAfterFold) {}

    /**
     * Annotate one chromosome for genomewide fold without permanently caching every chrom.
     * Reuses a compatible full-chromosome cache entry when present; otherwise builds a
     * temporary list that is not installed into {@code variantCache}.
     */
    public ChromFoldSource prepareChromosomeForGenomewideFold(
            String chromosome,
            VariantFilter filter,
            List<String> warnings,
            Consumer<VariantList> afterReady) {
        return prepareChromosomeForGenomewideFold(chromosome, filter, warnings, afterReady, true);
    }

    /**
     * Stream one chromosome for allele-CN calling: genotypes only, no gene annotation, not
     * installed into {@code variantCache}. Caller keeps only {@code AlleleCnInterval}s.
     */
    public ChromFoldSource prepareChromosomeForAlleleCnCalling(
            String chromosome,
            VariantFilter filter,
            List<String> warnings) {
        return prepareChromosomeForGenomewideFold(chromosome, filter, warnings, null, false);
    }

    /**
     * @param geneAnnotate when false, skip gene annotation (allele-CN calling only needs GTs)
     */
    private ChromFoldSource prepareChromosomeForGenomewideFold(
            String chromosome,
            VariantFilter filter,
            List<String> warnings,
            Consumer<VariantList> afterReady,
            boolean geneAnnotate) {
        VariantFilter filterSnapshot = loadTimeFilterSnapshot(filter);
        List<File> files = getLoadedVcfFiles();
        if (files.isEmpty() || chromosome == null || chromosome.isBlank()) {
            return new ChromFoldSource(null, true);
        }
        long loadEnd = resolveChromosomeLoadEnd(chromosome);
        VariantList cached = findCachedVariantList(chromosome);
        String requestedKey = filterSnapshot != null ? filterSnapshot.toLoadIdentityKey() : null;
        // Allele-CN calling never reuses the gene-annotated cache: effect retention drops
        // unannotated / INTERGENIC markers that parental hets often are.
        boolean reusable = geneAnnotate
            && cached != null
            && cached.isAnnotated()
            && !cached.isEmpty()
            && cached.getVcfCountWhenLoaded() == files.size()
            && java.util.Objects.equals(requestedKey, cached.getLoadedFilterKey())
            && isChromosomeFullyLoadedForCache(cached, loadEnd);
        if (reusable) {
            cached.rebuildVisibleChain(filterSnapshot);
            if (afterReady != null) {
                afterReady.accept(cached);
            }
            return new ChromFoldSource(cached, false);
        }

        VariantList variants = new VariantList(chromosome);
        final Set<VcfVariantType> knownTypesBeforeLoad = getSessionAvailableTypes();
        List<VcfData> vcfsToStream = new ArrayList<>();
        synchronized (this) {
            for (File file : files) {
                for (VcfData vcfData : loadedVcfs) {
                    if (vcfData.file != null && vcfData.file.equals(file)) {
                        vcfsToStream.add(vcfData);
                        break;
                    }
                }
            }
        }
        try {
            streamVcfsIntoList(
                chromosome,
                1,
                loadEnd,
                variants,
                vcfsToStream,
                filterSnapshot,
                knownTypesBeforeLoad,
                null,
                null,
                () -> Thread.currentThread().isInterrupted(),
                warnings != null ? warnings : new ArrayList<>());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new ChromFoldSource(null, true);
        }
        projectMateBreakpoints(chromosome, variants, 1, loadEnd);
        if (Thread.currentThread().isInterrupted() || variants.isEmpty()) {
            return new ChromFoldSource(variants.isEmpty() ? null : variants, true);
        }
        if (geneAnnotate) {
            try {
                VariantAnnotator annotator = new VariantAnnotator(
                    ServiceRegistry.getInstance().getReferenceGenomeService());
                annotator.annotate(variants, chromosome);
                noteObservedEffectsFromList(variants);
            } catch (Throwable t) {
                if (warnings != null) {
                    warnings.add("Annotation failed for " + chromosome + ": " + t.getMessage());
                }
                return new ChromFoldSource(null, true);
            }
            // Effect/display retention is for gene tables — not for genotype allele-CN calling.
            variants.retainVariants(filterSnapshot::passesCacheRetention);
            variants.rebuildVisibleChain(filterSnapshot);
        }
        if (afterReady != null) {
            afterReady.accept(variants);
        }
        return new ChromFoldSource(variants, true);
    }

    /**
     * Sole VCF→{@link VariantList} populate implementation for gene/region load and
     * annotate-all. Resets stream-merge state once, then streams every VCF through
     * {@link VariantLoader#streamRegionVariantsToList} with one shared cursor so allele
     * merging (including multiallelic loci) cannot diverge between call sites.
     *
     * @param autoAdmittedOut when non-null, newly admitted types are recorded here
     * @param abortRequested  checked between files; {@code true} aborts with InterruptedException
     * @param warningsOut     optional per-file IO warnings (annotate-all); silent when null
     */
    private void streamVcfsIntoList(
            String chromosome,
            long start,
            long end,
            VariantList target,
            List<VcfData> vcfs,
            VariantFilter loadFilter,
            Set<VcfVariantType> knownTypesBeforeLoad,
            Set<VcfVariantType> autoAdmittedOut,
            BiConsumer<Integer, Integer> onSampleProgress,
            BooleanSupplier abortRequested,
            List<String> warningsOut) throws InterruptedException {

        if (target == null || vcfs == null || vcfs.isEmpty()) {
            return;
        }

        target.resetStreamMergeState();
        VariantNode cursor = null;

        int samplesTotal = Math.max(1,
            vcfs.stream().mapToInt(v -> Math.max(1, v.loader.getMappedSampleCount())).sum());
        int samplesDone = 0;
        if (onSampleProgress != null) {
            onSampleProgress.accept(0, samplesTotal);
        }

        final String chromKey = ChromosomeNames.strip(chromosome);
        final long chromEnd = resolveChromosomeLoadEnd(chromosome);

        for (VcfData vcfData : vcfs) {
            if (abortRequested != null && abortRequested.getAsBoolean()) {
                throw new InterruptedException("Variant stream aborted");
            }
            if (vcfData == null || vcfData.file == null || vcfData.loader == null) {
                continue;
            }

            try {
                if (!vcfData.headerBound) {
                    ensureVcfHeaderBound(vcfData, null);
                }
            } catch (IOException e) {
                if (warningsOut != null) {
                    warningsOut.add("Header bind failed for " + vcfData.file.getName()
                        + ": " + e.getMessage());
                }
                continue;
            }

            int mappedForFile = Math.max(1, vcfData.loader.getMappedSampleCount());
            boolean overlapAware = vcfNeedsOverlapAwareLoad(vcfData);
            // SV/CNV spans (and TRA mates on this chrom) are not guaranteed by a narrow
            // tabix locus hit — stream the whole chromosome once, then skip on later pans.
            long fileStart = start;
            long fileEnd = end;
            if (overlapAware) {
                if (chromKey != null && vcfData.overlapScanChromsLoaded.contains(chromKey)
                        && !target.isEmpty()) {
                    samplesDone = Math.min(samplesTotal, samplesDone + mappedForFile);
                    if (onSampleProgress != null) {
                        onSampleProgress.accept(samplesDone, samplesTotal);
                    }
                    continue;
                }
                fileStart = 1;
                fileEnd = Math.max(end, chromEnd);
            }

            VcfReader ownedReader = null;
            VcfReader reader = vcfData.reader;
            try {
                if (reader == null) {
                    ownedReader = new VcfReader(vcfData.file.toPath());
                    reader = ownedReader;
                }
                vcfData.loader.setVcfReader(reader);
                vcfData.loader.setTypeObserver(vcfData::noteType);
                vcfData.loader.setAutoAdmitNewType(type -> {
                    if (type == null || knownTypesBeforeLoad.contains(type)) {
                        return false;
                    }
                    if (autoAdmittedOut != null) {
                        synchronized (autoAdmittedOut) {
                            autoAdmittedOut.add(type);
                        }
                    }
                    return true;
                });
                final int fileBase = samplesDone;
                cursor = vcfData.loader.streamRegionVariantsToList(
                    chromosome, fileStart, fileEnd, target, cursor,
                    onSampleProgress == null ? null : (cur, tot) -> onSampleProgress.accept(
                        Math.min(samplesTotal, fileBase + Math.max(0, cur)),
                        samplesTotal),
                    loadFilter);
                if (overlapAware && chromKey != null && fileStart <= 1
                        && fileEnd >= Math.max(2L, chromEnd - 1)) {
                    vcfData.overlapScanChromsLoaded.add(chromKey);
                }
            } catch (IOException e) {
                if (warningsOut != null) {
                    warningsOut.add("Load failed for " + vcfData.file.getName()
                        + " (" + chromosome + "): " + e.getMessage());
                }
            } finally {
                vcfData.loader.setTypeObserver(null);
                vcfData.loader.setAutoAdmitNewType(null);
                vcfData.loader.setVcfReader(null);
                if (ownedReader != null) {
                    try {
                        ownedReader.close();
                    } catch (IOException ignored) {
                    }
                }
            }

            samplesDone = Math.min(samplesTotal, samplesDone + mappedForFile);
            if (onSampleProgress != null) {
                onSampleProgress.accept(samplesDone, samplesTotal);
            }
        }
    }

    /**
     * Materialize TRA/BND mate breakpoints onto {@code target} from each open SV VCF's
     * {@link MateBreakpointIndex}. Does not depend on other chromosomes being cached.
     * Allele merge is idempotent against reciprocal BNDs already streamed onto this chrom.
     * When new mates are inserted, invalidates the visible-chain filter key so
     * {@link VariantList#ensureVisibleChain} rebuilds before draw.
     */
    private void projectMateBreakpoints(
            String chromosome, VariantList target, long start, long end) {
        if (target == null || chromosome == null || chromosome.isBlank()) {
            return;
        }
        long lo = Math.min(start, end);
        long hi = Math.max(start, end);
        // SV sessions: accept every mate on this contig (index is chrom-wide).
        if (sessionHasOverlapAwareVcf() || isFullChromosomeRequest(chromosome, lo, hi)) {
            lo = 1;
            hi = Math.max(hi, resolveChromosomeLoadEnd(chromosome));
        }

        List<VcfData> vcfs;
        synchronized (this) {
            vcfs = new ArrayList<>(loadedVcfs);
        }

        int sizeBefore = target.size();
        VariantNode cursor = null;
        for (VcfData vcfData : vcfs) {
            MateBreakpointIndex index = vcfData != null ? vcfData.mateIndex : null;
            if (index == null || index.isEmpty()) {
                continue;
            }
            for (MateBreakpointIndex.Hit hit : index.query(chromosome, lo, hi)) {
                if (hit == null || hit.calls().isEmpty()) {
                    continue;
                }
                // Prefer a streamed reciprocal BND already at this allele.
                if (hasAlleleAt(target, hit.matePos(), hit.ref(), hit.alt())) {
                    continue;
                }
                for (VariantNode.SampleCall call : hit.calls()) {
                    if (call == null) {
                        continue;
                    }
                    cursor = target.addVariantWithCursor(
                        cursor, hit.matePos(), hit.ref(), hit.alt(), hit.type(), call);
                    if (cursor == null) {
                        continue;
                    }
                    cursor.svEnd = hit.matePos();
                    cursor.svChr2 = hit.primaryChrom();
                    cursor.svEnd2 = hit.primaryPos();
                    if (hit.vcfId() != null && cursor.vcfId == null) {
                        cursor.vcfId = hit.vcfId();
                    }
                }
            }
        }
        if (target.size() != sizeBefore) {
            target.invalidateVisibleFilterKey();
        }
    }

    /** True when {@code target} already has the same (pos, ref, alt) allele. */
    private static boolean hasAlleleAt(VariantList target, long pos, String ref, String alt) {
        if (target == null) {
            return false;
        }
        for (VariantNode node = target.getFirst(); node != null; node = node.next) {
            if (node.position < pos) {
                continue;
            }
            if (node.position > pos) {
                return false;
            }
            if (sameAlleleString(node.ref, ref) && sameAlleleString(node.alt, alt)) {
                return true;
            }
        }
        return false;
    }

    private static boolean sameAlleleString(String a, String b) {
        if (a == null || b == null) {
            return a == b;
        }
        return a.equals(b);
    }

    private boolean sessionHasOverlapAwareVcf() {
        for (VcfData vcfData : loadedVcfs) {
            if (vcfNeedsOverlapAwareLoad(vcfData)) {
                return true;
            }
        }
        return false;
    }

    /**
     * After sample mapping on open: probe TRA recording style (and build a full mate
     * index only when single-sided), quietly, then run {@code onComplete} so the first
     * chrom load already includes mates when needed.
     */
    private void finishOpenAfterMateIndex(VcfData vcfData, Runnable onComplete) {
        Runnable done = () -> {
            if (onComplete != null) {
                if (Platform.isFxApplicationThread()) {
                    onComplete.run();
                } else {
                    Platform.runLater(onComplete);
                }
            }
        };
        if (vcfData == null) {
            done.run();
            return;
        }
        if (!vcfNeedsOverlapAwareLoad(vcfData)) {
            vcfData.mateIndex = MateBreakpointIndex.empty();
            done.run();
            return;
        }
        if (vcfData.mateIndex != null) {
            done.run();
            return;
        }
        scheduleMateSupportQuiet(vcfData, done);
    }

    /**
     * On the current thread: tabix-probe whether TRA/BNDs are single-sided; only then
     * scan the whole file into {@link VcfData#mateIndex}. Prefers an already-open reader.
     * Call only after sample→track mapping is ready — an empty map yields zero hits.
     * When mapping is still empty, returns without marking the index complete so a later
     * call can succeed.
     */
    public void prepareMateSupportInline(VcfData vcfData) {
        if (vcfData == null) {
            return;
        }
        if (!vcfNeedsOverlapAwareLoad(vcfData)) {
            vcfData.mateIndex = MateBreakpointIndex.empty();
            return;
        }
        if (vcfData.mateIndex != null) {
            return;
        }
        // Known non–single-sided (e.g. restore meta) — never full-scan.
        if (vcfData.breakendStyle != null
            && vcfData.breakendStyle != VcfReader.InterChromBreakendStyle.SINGLE_SIDED) {
            vcfData.mateIndex = MateBreakpointIndex.empty();
            return;
        }
        // Without mapped tracks, softFill drops every BND — do not sticky-empty the index.
        if (vcfData.loader == null || vcfData.loader.getMappedSampleCount() == 0) {
            System.err.printf(
                "[VcfManager] mate index deferred file=%s mappedSamples=0%n",
                vcfData.file != null ? vcfData.file.getName() : "?");
            return;
        }
        if (!vcfData.mateIndexBuildStarted.compareAndSet(false, true)) {
            return;
        }
        VcfReader tempReader = null;
        try {
            if (vcfData.reader != null) {
                vcfData.loader.setVcfReader(vcfData.reader);
            } else if (vcfData.file != null && vcfData.file.exists()) {
                tempReader = new VcfReader(vcfData.file.toPath());
                vcfData.loader.setVcfReader(tempReader);
            } else {
                vcfData.mateIndex = MateBreakpointIndex.empty();
                return;
            }
            vcfData.loader.setTypeObserver(vcfData::noteType);
            applyMateSupportAfterProbe(vcfData);
        } catch (IOException e) {
            System.err.println(
                "Mate support failed for "
                    + (vcfData.file != null ? vcfData.file.getName() : "?")
                    + ": " + e.getMessage());
            vcfData.mateIndex = MateBreakpointIndex.empty();
        } finally {
            vcfData.loader.setTypeObserver(null);
            if (tempReader != null) {
                try {
                    tempReader.close();
                } catch (IOException ignored) {
                }
                vcfData.loader.setVcfReader(null);
            }
        }
    }

    /**
     * Probe this SV file independently, then full mate-index scan only when
     * {@link VcfReader.InterChromBreakendStyle#SINGLE_SIDED} (breakpoint reported
     * once; mate lives in INFO/ALT). Dual-sided / none get an empty index.
     * Loader must already have a bound reader and a non-empty sample map.
     */
    private void applyMateSupportAfterProbe(VcfData vcfData) throws IOException {
        int mapped = vcfData.loader != null ? vcfData.loader.getMappedSampleCount() : 0;
        VcfReader.InterChromBreakendStyle style = vcfData.loader.detectInterChromBreakendStyle();
        vcfData.breakendStyle = style;
        if (style != VcfReader.InterChromBreakendStyle.SINGLE_SIDED) {
            vcfData.mateIndex = MateBreakpointIndex.empty();
            System.err.printf(
                "[VcfManager] mate index skipped file=%s style=%s mappedSamples=%d%n",
                vcfData.file != null ? vcfData.file.getName() : "?",
                style,
                mapped);
            return;
        }
        vcfData.mateIndex = vcfData.loader.buildMateBreakpointIndex();
        System.err.printf(
            "[VcfManager] mate index ready file=%s style=SINGLE_SIDED hits=%d mappedSamples=%d%n",
            vcfData.file != null ? vcfData.file.getName() : "?",
            vcfData.mateIndex.size(),
            mapped);
    }

    /**
     * Quiet background probe (+ optional full mate scan). Invokes {@code onDone} on the
     * FX thread when finished — chrom load must wait for this when single-sided.
     */
    private void scheduleMateSupportQuiet(VcfData vcfData, Runnable onDone) {
        Runnable finish = onDone != null ? onDone : () -> {};
        if (vcfData == null || vcfData.file == null || !vcfData.file.exists()) {
            finish.run();
            return;
        }
        if (!vcfNeedsOverlapAwareLoad(vcfData)) {
            vcfData.mateIndex = MateBreakpointIndex.empty();
            finish.run();
            return;
        }
        if (vcfData.mateIndex != null) {
            finish.run();
            return;
        }
        if (vcfData.loader == null || vcfData.loader.getMappedSampleCount() == 0) {
            System.err.printf(
                "[VcfManager] mate index deferred (quiet) file=%s mappedSamples=0%n",
                vcfData.file.getName());
            finish.run();
            return;
        }
        if (!vcfData.mateIndexBuildStarted.compareAndSet(false, true)) {
            finish.run();
            return;
        }
        final File file = vcfData.file;
        ThreadRunner.get().submitQuiet(
            "mate-support:" + file.getName(),
            () -> {
                try (VcfReader reader = new VcfReader(file.toPath())) {
                    vcfData.loader.setVcfReader(reader);
                    vcfData.loader.setTypeObserver(vcfData::noteType);
                    applyMateSupportAfterProbe(vcfData);
                    return vcfData.mateIndex;
                } catch (IOException e) {
                    System.err.println(
                        "Mate support failed for " + file.getName() + ": " + e.getMessage());
                    vcfData.mateIndex = MateBreakpointIndex.empty();
                    return vcfData.mateIndex;
                } finally {
                    vcfData.loader.setTypeObserver(null);
                    vcfData.loader.setVcfReader(null);
                }
            },
            index -> {
                synchronized (this) {
                    if (!loadedVcfs.contains(vcfData)) {
                        finish.run();
                        return;
                    }
                }
                if (vcfData.mateIndex == null) {
                    vcfData.mateIndex = index != null ? index : MateBreakpointIndex.empty();
                }
                softRefreshMateProjections();
                finish.run();
            });
    }

    /**
     * Project mates into already-cached chrom lists without starting a new region load
     * (avoids loading-popup flash). Upcoming loads pick up the index via
     * {@link #projectMateBreakpoints}.
     */
    private void softRefreshMateProjections() {
        syncCurrentFilterFromOpenAnalysisManager();
        DrawStackManager stackManager = ServiceRegistry.getInstance().getDrawStackManager();
        if (stackManager == null || stackManager.isEmpty()) {
            return;
        }
        VariantFilter filter = currentFilter != null ? currentFilter.copy() : new VariantFilter();
        boolean anyChanged = false;
        for (DrawStack stack : stackManager.getStacks()) {
            String chrom = stack.getChromosome();
            if (chrom == null || chrom.isBlank()) {
                continue;
            }
            VariantList list = findCachedVariantList(chrom);
            if (list == null) {
                continue;
            }
            int before = list.size();
            long qEnd = resolveChromosomeLoadEnd(chrom);
            projectMateBreakpoints(chrom, list, 1, qEnd);
            if (list.size() != before) {
                list.rebuildVisibleChain(filter);
                anyChanged = true;
            }
        }
        if (anyChanged) {
            updateCanvasesWithVariants(null);
            calculateDensityOnAllCanvases();
            variantsRevision.incrementAndGet();
            GenomicCanvas.update.set(!GenomicCanvas.update.get());
        }
    }

    /**
     * SV/CNV files cannot rely on a tabix locus query alone: a DEL/DUP/INV/CNV may start
     * upstream of the view (or a TRA may be recorded on another contig) while still
     * overlapping the requested region. Detect via observed types, INFO headers, or
     * common SV/CNV filename patterns.
     */
    private static boolean vcfNeedsOverlapAwareLoad(VcfData vcfData) {
        return vcfData != null && vcfData.looksStructural();
    }

    /**
     * Ready non-empty mate-breakpoint indexes from open SV VCFs (for Circos / mate views).
     * Snapshot is safe to use off the FX thread.
     */
    public synchronized List<MateBreakpointIndex> getReadyMateBreakpointIndexes() {
        List<MateBreakpointIndex> out = new ArrayList<>();
        for (VcfData vcfData : loadedVcfs) {
            if (vcfData == null || vcfData.mateIndex == null || vcfData.mateIndex.isEmpty()) {
                continue;
            }
            out.add(vcfData.mateIndex);
        }
        return out;
    }

    /** Drop per-file "SV chrom already scanned" flags when the chromosome list is rematerialized. */
    private void clearOverlapScanFlags(String chromosome) {
        String key = ChromosomeNames.strip(chromosome);
        if (key == null || key.isBlank()) {
            return;
        }
        for (VcfData vcfData : loadedVcfs) {
            if (vcfData != null) {
                vcfData.overlapScanChromsLoaded.remove(key);
            }
        }
    }

    private boolean isChromosomeFullyLoadedForCache(VariantList variants, long loadEnd) {
        if (variants == null) {
            return false;
        }
        if (variants.isRegionLoaded(1, loadEnd)) {
            return true;
        }
        // Be tolerant of inclusive/exclusive boundary differences at chromosome end.
        return loadEnd > 1 && variants.isRegionLoaded(1, loadEnd - 1);
    }

    private long resolveChromosomeLoadEnd(String chromosome) {
        ReferenceGenomeService refService = ServiceRegistry.getInstance().getReferenceGenomeService();
        long chromLength = refService.hasGenome()
            ? refService.getCurrentGenome().getChromosomeLength(chromosome)
            : 1_000_000_000L;
        return chromLength + 1;
    }

    public static record AllChromosomeProgress(
        String chromosome,
        int completedChromosomes,
        int totalChromosomes,
        int totalRows,
        int samplesPerChromosome,
        int globalSampleTotal) {
    }

    public static record AllChromosomeAnnotationResult(
        boolean cancelled,
        int completedChromosomes,
        int totalChromosomes,
        int totalRows,
        List<String> warnings) {
    }
    
    // ── Annotation and filtering API ─────────────────────────────────────────

    /** Annotate all variants for the chromosome if not already done; call from a background thread. */
    public synchronized void ensureAnnotated(String chromosome) {
        if (chromosome == null || chromosome.isBlank()) return;

        VariantList variants = variantCache.get(chromosome);
        if (variants == null || variants.isEmpty()) {
            return;
        }
        if (variants.isAnnotated()) {
            return;
        }

        VariantAnnotator annotator = new VariantAnnotator(
            ServiceRegistry.getInstance().getReferenceGenomeService());
        annotator.annotate(variants, chromosome);
        variants.setAnnotated(true);
    }

    /**
     * Advance status on the shared region-load ThreadRunner task (LoadingPopup +
     * Analysis overlay) without ending the task between phases.
     */
    private static void updateVariantLoadPhase(ThreadRunner.RunnerTask task, String status) {
        if (status == null || status.isBlank()) {
            return;
        }
        if (task != null) {
            task.setProgressSuffix("— " + status);
            ThreadRunner.get().notifyDescriptionChanged();
        }
        Platform.runLater(() -> AnalysisManagerFacade.setBusyStatus(status));
    }

    /** Returns true if variants for this chromosome have already been annotated. */
    public boolean isAnnotated(String chromosome) {
        if (chromosome == null || chromosome.isBlank()) return false;
        VariantList variants = findCachedVariantList(chromosome);
        return variants != null && variants.isAnnotated();
    }

    /**
     * Apply a filter, update canvases, and cache the filter for future chromosome loads.
     * If chromosome is provided, filter variants for that chromosome specifically.
     * Otherwise, filters the last loaded chromosome.
     * Safe to call from any thread.
     */
    public void applyFilter(VariantFilter filter, String chromosome) {
        applyFilter(filter, chromosome, true);
    }

    /**
     * Apply a filter. When {@code rebuildVisibleChainsOnFx} is false, only invalidate
     * cached visible chains and skip canvas redraw — the caller rebuilds chains off the
     * FX thread and redraws afterward.
     *
     * <p>When true, invalidate all cached chroms cheaply, rebuild only the active
     * chromosome on FX (other chroms rebuild lazily via {@link VariantList#ensureVisibleChain}),
     * then redraw canvases. Never walks every cached chromosome on the FX thread.
     */
    public void applyFilter(VariantFilter filter, String chromosome, boolean rebuildVisibleChainsOnFx) {
        boolean changed = filterChanged(filter);
        this.currentFilter = filter;
        filterGeneration.incrementAndGet();
        if (changed) {
            ProjectSessionState.get().markDirty();
        }
        // Genotype legend types follow loaded variants.
        // Keep live session document filter specs in sync (SSOT).
        if (!ProjectSessionState.get().isSuppressingDirty()) {
            SessionDocumentSync.writeVariantFilterFromRuntime(this);
        }
        // Stale-mark only — do not rebuild chains here. Table rebuild and canvas draw
        // call ensureVisibleChain; a parallel rebuild raced and cleared visibles mid-walk
        // (empty variant table / sparse canvas).
        invalidateVisibleChainKeysForCache();
        if (!rebuildVisibleChainsOnFx) {
            return;
        }
        Platform.runLater(this::redrawSampleCanvases);
    }

    /**
     * Rebuild the visible skip chain for one chromosome only. No-op if not cached.
     */
    public void rebuildVisibleChainForChromosome(String chromosome, VariantFilter filter) {
        if (chromosome == null || chromosome.isBlank()) {
            return;
        }
        VariantList list = findCachedVariantList(chromosome);
        if (list == null || list.isEmpty()) {
            return;
        }
        list.rebuildVisibleChain(filter);
    }

    /** Drop cached visible chains so the next ensure/rebuild uses the current filter. */
    public void clearVisibleChainsForCache() {
        java.util.IdentityHashMap<VariantList, Boolean> seen = new java.util.IdentityHashMap<>();
        for (VariantList list : variantCache.values()) {
            if (list == null || seen.put(list, Boolean.TRUE) != null) {
                continue;
            }
            list.clearVisibleChain();
        }
    }

    /** Cheap stale mark without walking every variant node (FX-safe). */
    public void invalidateVisibleChainKeysForCache() {
        java.util.IdentityHashMap<VariantList, Boolean> seen = new java.util.IdentityHashMap<>();
        for (VariantList list : variantCache.values()) {
            if (list == null || seen.put(list, Boolean.TRUE) != null) {
                continue;
            }
            list.invalidateVisibleFilterKey();
        }
    }

    /** Rebuild drawable skip chains on all cached chromosome lists for {@code filter}. */
    public void rebuildVisibleChainsForCache(VariantFilter filter) {
        java.util.IdentityHashMap<VariantList, Boolean> seen = new java.util.IdentityHashMap<>();
        for (VariantList list : variantCache.values()) {
            if (list == null || list.isEmpty() || seen.put(list, Boolean.TRUE) != null) {
                continue;
            }
            // Visible-chain rebuild only; allele-CN segments require Calculate in the Inheritance tab.
            list.rebuildVisibleChain(filter);
        }
    }

    /** Redraw sample tracks and aggregate density for the current filter. */
    public void redrawSampleCanvases() {
        if (!Platform.isFxApplicationThread()) {
            Platform.runLater(this::redrawSampleCanvases);
            return;
        }
        DrawStackManager stackManager = ServiceRegistry.getInstance().getDrawStackManager();
        for (DrawStack stack : stackManager.getStacks()) {
            if (stack.sampleTrackCanvas != null
                && stack.sampleTrackCanvas.getVariantDrawer() != null) {
                stack.sampleTrackCanvas.getVariantDrawer().markIndexDirty();
            }
            if (stack.sampleAggregateCanvas != null) {
                // Async pyramid completion triggers its own redrawCallback.
                stack.sampleAggregateCanvas.forceCalculateDensity();
            }
        }
        // Single coalesced paint via EventCoordinator — do not draw() here too.
        GenomicCanvas.update.set(!GenomicCanvas.update.get());
    }

    /**
     * Apply a filter to the last loaded chromosome variants.
     * Safe to call from any thread.
     */
    public void applyFilter(VariantFilter filter) {
        applyFilter(filter, lastLoadedChromosome, true);
    }

    /**
     * Apply filter metadata and invalidate visible chains without rebuilding on the FX thread.
     * Use when a background task will rebuild chains (sample comparison / allele CN).
     */
    public void applyFilterDeferVisibleRebuild(VariantFilter filter) {
        applyFilter(filter, lastLoadedChromosome, false);
    }

    public void clearFilter() {
        applyFilter(new VariantFilter());
    }

    public VariantFilter getCurrentFilter() {
        return currentFilter;
    }

    /** True unless the type was hidden via aggregate density legends. */
    public synchronized boolean isCanvasTypeVisible(VcfVariantType type) {
        return type != null && !canvasHiddenTypes.contains(type);
    }

    /**
     * Whether {@code type} should paint on sample tracks / aggregate density.
     * Hidden legend types are off; types outside the current legend universe are also
     * suppressed so deselecting every legend entry cannot leave “ghost” alleles from
     * default-visible types that never appeared as a swatch (e.g. indel bucket ORs).
     */
    public synchronized boolean isCanvasTypeDrawn(VcfVariantType type) {
        return isCanvasTypeDrawn(type, getSessionAvailableTypes());
    }

    /**
     * Same as {@link #isCanvasTypeDrawn(VcfVariantType)} with a pre-fetched legend
     * universe (avoid rebuilding the set in per-node draw loops).
     */
    public synchronized boolean isCanvasTypeDrawn(
            VcfVariantType type, Set<VcfVariantType> legendUniverse) {
        if (!isCanvasTypeVisible(type)) {
            return false;
        }
        if (legendUniverse == null || legendUniverse.isEmpty()) {
            return true;
        }
        return legendUniverse.contains(type);
    }

    /**
     * Toggle canvas-only visibility for the given types (legend click).
     * Does not modify {@link #currentFilter} or Variant Manager checkboxes.
     */
    public synchronized void toggleCanvasTypeVisibility(Set<VcfVariantType> types) {
        if (types == null || types.isEmpty()) {
            return;
        }
        boolean anyVisible = types.stream().anyMatch(t -> !canvasHiddenTypes.contains(t));
        if (anyVisible) {
            canvasHiddenTypes.addAll(types);
        } else {
            canvasHiddenTypes.removeAll(types);
        }
        Platform.runLater(this::redrawCanvasesForTypeVisibility);
    }

    public synchronized void clearCanvasTypeVisibility() {
        canvasHiddenTypes.clear();
    }

    /** Ensure the given types are not canvas-hidden (legend “show”). */
    public synchronized void ensureCanvasTypesVisible(Set<VcfVariantType> types) {
        setCanvasTypesVisible(types, true);
    }

    /**
     * Show or hide the given types on canvas (legend select/deselect-all).
     * Does not modify {@link #currentFilter} or Variant Manager checkboxes.
     */
    public synchronized void setCanvasTypesVisible(Set<VcfVariantType> types, boolean visible) {
        if (types == null || types.isEmpty()) {
            return;
        }
        boolean changed = visible
            ? canvasHiddenTypes.removeAll(types)
            : canvasHiddenTypes.addAll(types);
        if (changed) {
            Platform.runLater(this::redrawCanvasesForTypeVisibility);
        }
    }

    /** Redraw sample tracks + aggregate legends after canvas type visibility changes. */
    public void refreshCanvasesForTypeVisibility() {
        Platform.runLater(this::redrawCanvasesForTypeVisibility);
    }

    /**
     * True when the type was included in the filter used to materialize the current
     * chromosome cache (so canvas toggle alone can show/hide it).
     */
    public synchronized boolean isTypeMaterializedInCache(VcfVariantType type) {
        if (type == null) {
            return false;
        }
        VariantFilter loaded = getCurrentLoadedFilter();
        if (loaded == null) {
            return true;
        }
        return loaded.getAllowedTypes() != null && loaded.getAllowedTypes().contains(type);
    }

    /**
     * Types observed in any currently open VCF (union of {@link VcfData#getObservedTypes()}).
     * Recorded while streaming, before load filters — so a DEL-only reload does not erase
     * other types that were already seen for that file.
     */
    public synchronized Set<VcfVariantType> getSessionAvailableTypes() {
        EnumSet<VcfVariantType> types = EnumSet.noneOf(VcfVariantType.class);
        for (VcfData vcfData : loadedVcfs) {
            if (vcfData != null) {
                types.addAll(vcfData.observedTypes);
            }
        }
        return types;
    }

    /** Effects observed in any currently open VCF (union of {@link VcfData#getObservedEffects()}). */
    public synchronized Set<VariantEffect> getSessionAvailableEffects() {
        EnumSet<VariantEffect> effects = EnumSet.noneOf(VariantEffect.class);
        for (VcfData vcfData : loadedVcfs) {
            if (vcfData != null) {
                effects.addAll(vcfData.observedEffects);
            }
        }
        return effects;
    }

    /** Union of ##INFO header definitions across open VCFs (first description wins per ID). */
    public synchronized List<VcfHeaderFieldDef> getSessionInfoHeaderFields() {
        return unionHeaderFields(VcfHeaderFieldDef.Kind.INFO);
    }

    /** Union of ##FILTER header definitions across open VCFs. */
    public synchronized List<VcfHeaderFieldDef> getSessionFilterHeaderFields() {
        return unionHeaderFields(VcfHeaderFieldDef.Kind.FILTER);
    }

    /** Union of ##FORMAT header definitions across open VCFs. */
    public synchronized List<VcfHeaderFieldDef> getSessionFormatHeaderFields() {
        return unionHeaderFields(VcfHeaderFieldDef.Kind.FORMAT);
    }

    private List<VcfHeaderFieldDef> unionHeaderFields(VcfHeaderFieldDef.Kind kind) {
        LinkedHashMap<String, VcfHeaderFieldDef> byId = new LinkedHashMap<>();
        for (VcfData vcfData : loadedVcfs) {
            if (vcfData == null) {
                continue;
            }
            List<VcfHeaderFieldDef> fields = switch (kind) {
                case INFO -> vcfData.infoHeaderFields;
                case FILTER -> vcfData.filterHeaderFields;
                case FORMAT -> vcfData.formatHeaderFields;
            };
            if (fields == null) {
                continue;
            }
            for (VcfHeaderFieldDef field : fields) {
                if (field == null || !field.hasId()) {
                    continue;
                }
                byId.putIfAbsent(field.id(), field);
            }
        }
        List<VcfHeaderFieldDef> out = new ArrayList<>(byId.values());
        out.sort(Comparator.comparing(VcfHeaderFieldDef::id, String.CASE_INSENSITIVE_ORDER));
        return List.copyOf(out);
    }

    /**
     * Seed observed types/effects onto every open VCF (e.g. after cache install).
     * Callers must pass types actually seen in data — never filter allowedTypes defaults.
     */
    public synchronized void setSessionAvailableFilters(
            Set<VcfVariantType> types, Set<VariantEffect> effects) {
        for (VcfData vcfData : loadedVcfs) {
            if (vcfData == null) {
                continue;
            }
            vcfData.observedTypes.clear();
            vcfData.observedEffects.clear();
            vcfData.noteTypes(types);
            vcfData.noteEffects(effects);
        }
    }

    /** Grow observed types/effects on every open VCF (e.g. legend prompt to add types). */
    public synchronized void unionSessionAvailableFilters(
            Set<VcfVariantType> types, Set<VariantEffect> effects) {
        for (VcfData vcfData : loadedVcfs) {
            if (vcfData == null) {
                continue;
            }
            vcfData.noteTypes(types);
            vcfData.noteEffects(effects);
        }
    }

    public synchronized void clearSessionAvailableFilters() {
        for (VcfData vcfData : loadedVcfs) {
            if (vcfData == null) {
                continue;
            }
            vcfData.observedTypes.clear();
            vcfData.observedEffects.clear();
        }
    }

    /**
     * @deprecated Observed types live on each {@link VcfData}; getters union them live.
     * Kept as a no-op so older call sites compile until cleaned up.
     */
    @Deprecated
    public synchronized void rebuildSessionAvailableFromCaches() {
        // no-op: getSessionAvailableTypes/Effects read VcfData.observed* directly
    }

    /**
     * Drop VCFs that no longer have an open sample track referencing their file.
     * Call after sample removal so types/effects disappear when no sample still owns them.
     */
    public synchronized void unloadVcfsWithNoOpenSamples() {
        SampleRegistry registry = ServiceRegistry.getInstance().getSampleRegistry();
        java.util.Iterator<VcfData> it = loadedVcfs.iterator();
        while (it.hasNext()) {
            VcfData vcfData = it.next();
            if (vcfData == null || hasOpenSampleForVcf(vcfData, registry)) {
                continue;
            }
            try {
                if (vcfData.reader != null) {
                    vcfData.reader.close();
                }
            } catch (IOException e) {
                System.err.println("Error closing VCF: " + e.getMessage());
            }
            vcfData.reader = null;
            if (vcfData.loader != null) {
                vcfData.loader.setVcfReader(null);
                vcfData.loader.setTypeObserver(null);
            }
            it.remove();
        }
        if (loadedVcfs.isEmpty()) {
            variantCache.clear();
            lastLoadedChromosome = null;
            clearCanvasTypeVisibility();
        }
    }

    private boolean hasOpenSampleForVcf(VcfData vcfData, SampleRegistry registry) {
        if (vcfData == null || vcfData.file == null || registry == null) {
            return false;
        }
        String path = normalizeVcfPath(vcfData.file);
        if (path.isEmpty()) {
            return false;
        }
        for (SampleTrack track : registry.getSampleTracks()) {
            if (track == null) {
                continue;
            }
            for (org.baseplayer.samples.Sample sample : track.getSamples()) {
                if (sample == null || sample.getDataType() != org.baseplayer.samples.Sample.DataType.VCF) {
                    continue;
                }
                if (sample.getPath() == null) {
                    continue;
                }
                if (path.equals(normalizeVcfPath(sample.getPath().toFile()))) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * After annotation, record effects on each open VCF that contributed a call on the node.
     */
    private synchronized void noteObservedEffectsFromList(VariantList list) {
        if (list == null || list.isEmpty() || loadedVcfs.isEmpty()) {
            return;
        }
        Map<String, VcfData> byPath = new HashMap<>();
        for (VcfData vcfData : loadedVcfs) {
            if (vcfData == null || vcfData.file == null) {
                continue;
            }
            String path = normalizeVcfPath(vcfData.file);
            if (!path.isEmpty()) {
                byPath.put(path, vcfData);
            }
        }
        if (byPath.isEmpty()) {
            return;
        }
        for (VariantNode node = list.getFirst(); node != null; node = node.next) {
            if (node.annotation == null || node.annotation.effect() == null) {
                continue;
            }
            VariantEffect effect = node.annotation.effect();
            for (VariantNode.SampleCall call : node.getSamples()) {
                SampleTrack track = call != null ? call.getTrack() : null;
                if (track == null) {
                    continue;
                }
                for (org.baseplayer.samples.Sample sample : track.getSamples()) {
                    if (sample == null || sample.getDataType() != org.baseplayer.samples.Sample.DataType.VCF
                        || sample.getPath() == null) {
                        continue;
                    }
                    VcfData vcfData = byPath.get(normalizeVcfPath(sample.getPath().toFile()));
                    if (vcfData != null) {
                        vcfData.noteEffect(effect);
                    }
                }
            }
        }
    }

    private void redrawCanvasesForTypeVisibility() {
        if (!Platform.isFxApplicationThread()) {
            Platform.runLater(this::redrawCanvasesForTypeVisibility);
            return;
        }
        // One coalesced redraw path — avoid per-canvas draw racing EventCoordinator.
        GenomicCanvas.update.set(!GenomicCanvas.update.get());
    }

    /** Set filter state for future loads only; does not redraw current data. */
    public synchronized void setCurrentFilterForNextLoad(VariantFilter filter) {
        if (filter != null) {
            boolean changed = filterChanged(filter);
            this.currentFilter = filter;
            filterGeneration.incrementAndGet();
            if (changed) {
                ProjectSessionState.get().markDirty();
            }
        }
    }

    private boolean filterChanged(VariantFilter next) {
        if (next == null) {
            return currentFilter != null;
        }
        if (currentFilter == null) {
            return true;
        }
        return !java.util.Objects.equals(next.toStableKey(), currentFilter.toStableKey());
    }

    /** Get a copy of the filter used to load current chromosome variants. */
    public synchronized VariantFilter getCurrentLoadedFilter() {
        if (lastLoadedChromosome == null) return null;
        VariantList variants = variantCache.get(lastLoadedChromosome);
        if (variants == null) return null;
        VariantFilter filter = variants.getLoadedFilter();
        return filter == null ? null : filter.copy();
    }

    /** Update filter and reload chromosome variants from VCF to materialize with new filter settings. */
    public synchronized void reloadChromosomeForFilter(String chromosome, VariantFilter filter) {
        if (filter == null) return;
        boolean changed = filterChanged(filter);
        this.currentFilter = filter;
        filterGeneration.incrementAndGet();
        if (changed) {
            ProjectSessionState.get().markDirty();
        }
        // Ensure shouldReuse cannot attach the old list when only the filter key drifted.
        VariantList cached = findCachedVariantList(chromosome);
        if (cached != null) {
            cached.setLoadedFilterKey(null);
            cached.setLoadedFilter(null);
        }
        DrawStackManager sm = ServiceRegistry.getInstance().getDrawStackManager();
        DrawStack stack = sm.getStacks().stream()
            .filter(s -> s.getChromosome().equals(chromosome))
            .findFirst().orElse(null);
        if (stack != null) {
            loadRegionVariants(chromosome, 1, (long)(stack.chromSize + 1));
        }
    }

    public synchronized void reloadCurrentChromosome() {
        DrawStackManager stackManager = ServiceRegistry.getInstance().getDrawStackManager();
        if (stackManager.isEmpty()) return;

        LinkedHashSet<String> seen = new LinkedHashSet<>();
        for (DrawStack stack : stackManager.getStacks()) {
            if (stack == null || stack.getChromosome() == null || stack.getChromosome().isBlank()) {
                continue;
            }
            if (!seen.add(chromosomeAliasKey(stack.getChromosome()))) {
                continue;
            }

            var currentRegion = stack.getRegion();
            if (currentRegion != null) {
                long regionStart = currentRegion.start();
                long regionEnd = currentRegion.end();
                boolean isFullChromosomeView = (regionStart <= 1 && regionEnd >= (long) stack.chromSize);
                if (!isFullChromosomeView) {
                    continue;
                }
            }

            loadRegionVariants(stack.getChromosome(), 1, (long) (stack.chromSize + 1));
        }
    }

    /**
     * Clear currently cached chromosome variants from memory and canvases.
     * Intended for explicit reload flows that must start from an empty state.
     */
    public synchronized void clearCurrentChromosomeVariants() {
        cancelActiveLoadsForCacheClear();

        if (lastLoadedChromosome != null) {
            variantCache.remove(lastLoadedChromosome);
        }
        lastLoadedChromosome = null;
        clearVariantListsFromCanvases();
    }

    /**
     * Mark every cached chromosome list as filter-stale so the next annotate/rebuild
     * re-streams and re-annotates it (loadedFilterKey no longer matches).
     */
    public synchronized void markAllCachedVariantListsDirty() {
        java.util.IdentityHashMap<VariantList, Boolean> seen = new java.util.IdentityHashMap<>();
        for (VariantList list : variantCache.values()) {
            if (list == null || seen.put(list, Boolean.TRUE) != null) {
                continue;
            }
            list.setLoadedFilterKey(null);
            list.setLoadedFilter(null);
        }
    }

    /**
     * Drop every cached chromosome list and clear canvases.
     * Used when Reload must re-stream (e.g. looser filter than what is in memory).
     */
    public synchronized void clearAllVariantCaches() {
        cancelActiveLoadsForCacheClear();
        for (VariantList list : variantCache.values()) {
            if (list != null) {
                list.clear();
            }
        }
        variantCache.clear();
        lastLoadedChromosome = null;
        clearVariantListsFromCanvases();
        variantsRevision.incrementAndGet();
    }

    private void cancelActiveLoadsForCacheClear() {
        if (activeChromosomeLoadTask != null && !activeChromosomeLoadTask.isCompleted()) {
            activeChromosomeLoadTask.cancel();
        }
        chromosomeLoadGeneration.incrementAndGet();
        loading = false;
        loadingChromosome = null;
        pendingChromosomeLoads.clear();
        activeChromosomeLoadTask = null;
    }

    private void clearVariantListsFromCanvases() {
        DrawStackManager stackManager = ServiceRegistry.getInstance().getDrawStackManager();
        for (DrawStack stack : stackManager.getStacks()) {
            if (stack.sampleTrackCanvas != null) {
                stack.sampleTrackCanvas.clearVariantList();
            }
            if (stack.sampleAggregateCanvas != null) {
                stack.sampleAggregateCanvas.clearVariantList();
            }
        }
    }

    public int getFilterGeneration() {
        return (int) filterGeneration.get();
    }

    public long getVariantsRevision() {
        return variantsRevision.get();
    }

    /** Notify listeners (Variant Manager tables) that cached variant contents changed in place. */
    public void bumpVariantsRevision() {
        variantsRevision.incrementAndGet();
    }

    public String getLastLoadedChromosome() {
        return lastLoadedChromosome;
    }

    public VariantList getCachedVariants(String chromosome) {
        if (chromosome == null || chromosome.isBlank()) return null;
        return findCachedVariantList(chromosome);
    }

    /** Snapshot of chromosome → variant list for session cache write (one entry per list). */
    public synchronized Map<String, VariantList> snapshotVariantCache() {
        Map<String, VariantList> snapshot = new HashMap<>();
        java.util.IdentityHashMap<VariantList, Boolean> seen = new java.util.IdentityHashMap<>();
        for (Map.Entry<String, VariantList> entry : variantCache.entrySet()) {
            VariantList list = entry.getValue();
            if (list == null || seen.put(list, Boolean.TRUE) != null) {
                continue;
            }
            String key = canonicalChromosomeKey(entry.getKey(), list);
            snapshot.put(key, list);
        }
        return snapshot;
    }

    /**
     * Install pre-built chromosome lists from session cache and display the
     * list matching the current view (if any).
     *
     * <p>Each installed list is marked fully reusable so chromosome switches
     * hit {@link #variantCache} instead of re-streaming VCFs.
     *
     * @return true if at least one chromosome was installed
     */
    public boolean installCachedVariantLists(Map<String, VariantList> lists) {
        if (lists == null || lists.isEmpty()) return false;

        VariantFilter filterSnapshot = loadTimeFilterSnapshot();
        String filterKey = filterSnapshot.toLoadIdentityKey();
        int vcfCount = loadedVcfs.size();

        // Full-list walks are CPU-heavy — keep them off the FX thread when possible.
        EnumSet<VcfVariantType> cacheTypes = EnumSet.noneOf(VcfVariantType.class);
        EnumSet<VariantEffect> cacheEffects = EnumSet.noneOf(VariantEffect.class);
        for (VariantList list : lists.values()) {
            if (list == null || list.isEmpty()) {
                continue;
            }
            cacheTypes.addAll(list.collectVariantTypes());
            cacheEffects.addAll(list.collectVariantEffects());
        }

        synchronized (this) {
            variantCache.clear();
            ServiceRegistry.getInstance().getRegionFetchCache().clear("VCF");
            for (Map.Entry<String, VariantList> entry : lists.entrySet()) {
                VariantList list = entry.getValue();
                if (list == null) continue;
                prepareSessionCachedListForReuse(list, filterSnapshot, filterKey, vcfCount);
                putVariantList(entry.getKey(), list);
                markVcfRegionFetched(entry.getKey(), 1, Long.MAX_VALUE, list);
            }
            // Observed types come from data (cache here), never from filter specs.
            if (!cacheTypes.isEmpty() || !cacheEffects.isEmpty()) {
                for (VcfData vcfData : loadedVcfs) {
                    if (vcfData == null) {
                        continue;
                    }
                    vcfData.noteTypes(cacheTypes);
                    vcfData.noteEffects(cacheEffects);
                }
            }
        }

        // Visibility uses the load-time expansion so empty unobserved class slices
        // do not hide variants that the cache already contains.
        VariantFilter visibilityFilter = loadTimeFilterSnapshot();
        String openChrom = null;
        DrawStackManager stackManager = ServiceRegistry.getInstance().getDrawStackManager();
        for (DrawStack stack : stackManager.getStacks()) {
            String chrom = stack.getChromosome();
            VariantList list = chrom != null ? findCachedVariantList(chrom) : null;
            if (list != null) {
                openChrom = chrom;
                list.ensureVisibleChain(visibilityFilter);
            }
        }
        // Also prep other cached chromosomes off FX so later switches stay snappy.
        for (VariantList list : lists.values()) {
            if (list != null && !list.isEmpty()) {
                list.ensureVisibleChain(visibilityFilter);
            }
        }
        final String lastChrom = openChrom;

        Runnable fxAttach = () -> {
            lastLoadedChromosome = lastChrom;
            updateCanvasesWithVariants(null);
            calculateDensityOnAllCanvases();
            variantsRevision.incrementAndGet();
            GenomicCanvas.update.set(!GenomicCanvas.update.get());
            fireAndClearChromosomeReadyCallback();
        };
        if (Platform.isFxApplicationThread()) {
            fxAttach.run();
        } else {
            CountDownLatch latch = new CountDownLatch(1);
            Platform.runLater(() -> {
                try {
                    fxAttach.run();
                } finally {
                    latch.countDown();
                }
            });
            try {
                if (!latch.await(60, TimeUnit.SECONDS)) {
                    System.err.println("Timed out attaching cached variants on FX");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        // Do not call loadVariantsForCurrentView() here. Session restore already
        // installed annotated alleles (incl. control AF); a follow-up load often
        // rematerializes the open chromosome when the UI filter key differs from
        // the baked cache key. SessionRuntime streams only when usedCache is false.
        return true;
    }

    /**
     * Mark a session-restored list so {@link #shouldReuseCachedVariants} accepts it
     * for full-chromosome requests under the filter that was used when the cache was written.
     * Do not overwrite that identity with the project UI filter — content must match the key.
     */
    private static void prepareSessionCachedListForReuse(
        VariantList list,
        VariantFilter filter,
        String filterKey,
        int vcfCount) {
        if (list == null) return;
        // Session caches are full annotated chromosome snapshots.
        list.addLoadedRegion(1, Long.MAX_VALUE);
        list.setAnnotated(true);
        list.setVcfCountWhenLoaded(vcfCount);
        // Keep the sidecar's baked key when present — it describes how the list was pruned.
        String bakedKey = list.getLoadedFilterKey();
        if (bakedKey == null || bakedKey.isBlank()) {
            if (filterKey != null && !filterKey.isBlank()) {
                list.setLoadedFilterKey(filterKey);
            }
        }
        if (list.getLoadedFilter() == null && filter != null) {
            list.setLoadedFilter(filter.copy());
        }
    }

    /** Lookup cached list by internal (unprefixed) chromosome name. */
    private VariantList findCachedVariantList(String chromosome) {
        if (chromosome == null || chromosome.isBlank()) {
            return null;
        }
        return variantCache.get(ChromosomeNames.strip(chromosome));
    }

    /**
     * Return cached chromosome names in a deterministic order.
     * Preferred order is taken from the provided chromosome list (typically UI dropdown order),
     * then any extra cached chromosomes are appended in lexicographic order.
     * Each {@link VariantList} instance appears at most once (alias-safe).
     */
    public synchronized List<String> getCachedChromosomesInOrder(List<String> preferredOrder) {
        LinkedHashSet<String> ordered = new LinkedHashSet<>();
        java.util.IdentityHashMap<VariantList, Boolean> seenLists = new java.util.IdentityHashMap<>();

        if (preferredOrder != null) {
            for (String chromosome : preferredOrder) {
                if (chromosome == null || chromosome.isBlank()) {
                    continue;
                }
                VariantList variants = findCachedVariantList(chromosome);
                if (variants != null && !variants.isEmpty() && seenLists.put(variants, Boolean.TRUE) == null) {
                    ordered.add(chromosome);
                }
            }
        }

        List<String> remaining = new ArrayList<>();
        for (Map.Entry<String, VariantList> entry : variantCache.entrySet()) {
            String chromosome = entry.getKey();
            VariantList variants = entry.getValue();
            if (chromosome == null || chromosome.isBlank() || variants == null || variants.isEmpty()) {
                continue;
            }
            if (seenLists.put(variants, Boolean.TRUE) != null) {
                continue;
            }
            remaining.add(chromosome);
        }
        remaining.sort(Comparator.naturalOrder());
        ordered.addAll(remaining);

        return new ArrayList<>(ordered);
    }

    /**
     * Return non-empty cached variant lists paired with chromosome in deterministic order.
     * Guarantees one entry per list instance.
     */
    public synchronized List<CachedChromosomeVariants> getCachedVariantListsInOrder(List<String> preferredOrder) {
        List<String> chromosomes = getCachedChromosomesInOrder(preferredOrder);
        if (chromosomes.isEmpty()) {
            return Collections.emptyList();
        }

        List<CachedChromosomeVariants> result = new ArrayList<>(chromosomes.size());
        java.util.IdentityHashMap<VariantList, Boolean> seenLists = new java.util.IdentityHashMap<>();
        for (String chromosome : chromosomes) {
            VariantList variants = findCachedVariantList(chromosome);
            if (variants != null && !variants.isEmpty() && seenLists.put(variants, Boolean.TRUE) == null) {
                result.add(new CachedChromosomeVariants(chromosome, variants));
            }
        }
        return result;
    }

    /** Returns the currently loaded variants for the lastLoadedChromosome. */
    public VariantList getCachedVariants() {
        if (lastLoadedChromosome == null) return null;
        return findCachedVariantList(lastLoadedChromosome);
    }

    public boolean hasLoadedVcf() {
        return !loadedVcfs.isEmpty();
    }

    /**
     * Re-bind VCFs that listed a track by path but failed name matching
     * ({@code CRC.SW…} track vs {@code CRC-SW…} VCF sample id). Safe no-op when
     * mapping is already non-empty.
     */
    public void repairPathListedUnmappedVcfs() {
        SampleRegistry registry = ServiceRegistry.getInstance().getSampleRegistry();
        if (registry == null || loadedVcfs.isEmpty()) {
            return;
        }
        for (VcfData vcfData : loadedVcfs) {
            if (vcfData == null || vcfData.loader == null || vcfData.file == null) {
                continue;
            }
            if (vcfData.loader.getMappedSampleCount() > 0) {
                continue;
            }
            Path vcfPath = vcfData.file.toPath();
            List<Integer> allowed =
                org.baseplayer.io.SampleDataManager.findTrackIndicesListingVcf(registry, vcfPath);
            if (allowed.isEmpty()) {
                continue;
            }
            vcfData.loader.remapOntoAllowedTracks(allowed);
            org.baseplayer.io.SampleDataManager.attachVcfSamplesToMappedTracks(
                vcfData.loader, vcfPath);
        }
    }

    /**
     * Drop empty chromosome variant lists so a prior zero-hit load (e.g. unmapped
     * samples) cannot be reused when visibility is turned back on.
     */
    public synchronized void discardEmptyChromosomeCaches() {
        java.util.Iterator<Map.Entry<String, VariantList>> it = variantCache.entrySet().iterator();
        boolean removed = false;
        while (it.hasNext()) {
            Map.Entry<String, VariantList> entry = it.next();
            VariantList list = entry.getValue();
            if (list == null || list.isEmpty()) {
                it.remove();
                removed = true;
            }
        }
        if (removed) {
            ServiceRegistry.getInstance().getRegionFetchCache().clear("VCF");
            variantsRevision.incrementAndGet();
        }
    }

    public static record CachedChromosomeVariants(String chromosome, VariantList variants) {
    }

    /**
     * Consume manual chromosome scroll request if it matches the expected chromosome.
     */
    public synchronized boolean consumeManualChromosomeScrollRequest(String expectedChromosome) {
        if (expectedChromosome == null || expectedChromosome.isBlank()) {
            return false;
        }
        if (!java.util.Objects.equals(pendingManualChromosomeScrollTarget, expectedChromosome)) {
            return false;
        }
        pendingManualChromosomeScrollTarget = null;
        return true;
    }

    public synchronized boolean wasLastLoadManualChromosomeSelection() {
        return lastLoadManualChromosomeSelection;
    }

    /** True if a chromosome load task is currently running for this chromosome. */
    public synchronized boolean isLoadingChromosome(String chromosome) {
        if (chromosome == null || chromosome.isBlank()) return false;
        return loading && sameChromosomeName(chromosome, loadingChromosome);
    }

    public synchronized boolean isLoading() {
        return loading;
    }

    /** Register a one-shot callback invoked on the FX thread once chromosome variants are cached. */
    public void setOnChromosomeVariantsReady(Runnable callback) {
        this.onChromosomeVariantsReady = callback;
    }

    /** Register a callback invoked when a new VCF is added while dialog is already open. */
    public void setOnVcfAdded(Runnable callback) {
        this.onVcfAdded = callback;
    }

    /**
     * Get the first loaded VCF file, or null if none loaded.
     * Kept for backward compatibility.
     */
    public File getCurrentFile() {
        return loadedVcfs.isEmpty() ? null : loadedVcfs.get(0).file;
    }
    public static class VcfData {
        public VcfReader reader; // usually null after header parse; held open during annotate-all
        /** Replaced on first {@link #ensureVcfHeaderBound} when opened without a header. */
        public VariantLoader loader;
        final File file;
        /** Contig prefix in this VCF ({@code ""} or {@code "chr"}). */
        public String chromPrefix;
        /** ##INFO definitions captured at open (before the reader is closed). */
        List<VcfHeaderFieldDef> infoHeaderFields;
        /** ##FILTER definitions captured at open. */
        List<VcfHeaderFieldDef> filterHeaderFields;
        /** ##FORMAT definitions captured at open. */
        List<VcfHeaderFieldDef> formatHeaderFields;
        /** False until header sample columns / INFO defs are bound. */
        public volatile boolean headerBound;
        /**
         * Variant types seen while streaming this file (before load filters).
         * Cleared only when this VCF is unloaded.
         */
        final Set<VcfVariantType> observedTypes = EnumSet.noneOf(VcfVariantType.class);
        /** Annotation effects seen on alleles from this file. */
        final Set<VariantEffect> observedEffects = EnumSet.noneOf(VariantEffect.class);
        /**
         * Chromosomes for which this SV/CNV file has already been streamed as a full-chrom
         * overlap scan. Avoids re-reading the whole contig on every pan.
         */
        final Set<String> overlapScanChromsLoaded = java.util.concurrent.ConcurrentHashMap.newKeySet();
        /**
         * Inter-chrom TRA/BND mate index. Built only when {@link #breakendStyle} is
         * {@link VcfReader.InterChromBreakendStyle#SINGLE_SIDED}. Null while probing/building;
         * {@link MateBreakpointIndex#empty()} when dual-sided or no inter-chrom breaks.
         */
        volatile MateBreakpointIndex mateIndex;
        /** Result of the one-time tabix mate probe; null until probed. */
        volatile VcfReader.InterChromBreakendStyle breakendStyle;
        /** Ensures at most one mate-support probe/scan is scheduled per file. */
        final AtomicBoolean mateIndexBuildStarted = new AtomicBoolean(false);

        /** Mate-breakpoint index, or null while deferred / not yet built. */
        public MateBreakpointIndex getMateBreakpointIndex() {
            return mateIndex;
        }

        public File getFile() {
            return file;
        }

        public VariantLoader getLoader() {
            return loader;
        }

        public VcfReader.InterChromBreakendStyle getBreakendStyle() {
            return breakendStyle;
        }

        public void setBreakendStyle(VcfReader.InterChromBreakendStyle style) {
            this.breakendStyle = style;
        }
        
        public VcfData(VcfReader reader, VariantLoader loader, File file) {
            this.reader = reader;
            this.loader = loader;
            this.file = file;
            this.chromPrefix = reader != null ? reader.getChromPrefix() : org.baseplayer.utils.ChromosomeNames.NONE;
            this.infoHeaderFields = reader != null ? reader.getInfoHeaderDefs() : List.of();
            this.filterHeaderFields = reader != null ? reader.getFilterHeaderDefs() : List.of();
            this.formatHeaderFields = reader != null ? reader.getFormatHeaderDefs() : List.of();
            this.headerBound = reader != null;
            seedExpectedEffectsFromKind();
        }

        /** Register from project-saved metadata (no open {@link VcfReader}). */
        public VcfData(
                VariantLoader loader,
                File file,
                String chromPrefix,
                List<VcfHeaderFieldDef> infoHeaderFields,
                List<VcfHeaderFieldDef> filterHeaderFields,
                List<VcfHeaderFieldDef> formatHeaderFields) {
            this.reader = null;
            this.loader = loader;
            this.file = file;
            this.chromPrefix = chromPrefix != null
                ? chromPrefix
                : org.baseplayer.utils.ChromosomeNames.NONE;
            this.infoHeaderFields = infoHeaderFields != null ? List.copyOf(infoHeaderFields) : List.of();
            this.filterHeaderFields =
                filterHeaderFields != null ? List.copyOf(filterHeaderFields) : List.of();
            this.formatHeaderFields =
                formatHeaderFields != null ? List.copyOf(formatHeaderFields) : List.of();
            // Metadata restore already has sample names; treat as bound unless empty.
            this.headerBound = loader != null && loader.getTotalVcfSampleCount() > 0
                && (infoHeaderFields != null && !infoHeaderFields.isEmpty()
                    || filterHeaderFields != null && !filterHeaderFields.isEmpty()
                    || formatHeaderFields != null && !formatHeaderFields.isEmpty());
            seedExpectedEffectsFromKind();
        }

        /**
         * True when headers / filename / observed types indicate an SV/CNV VCF.
         * Same heuristics as overlap-aware chrom load.
         */
        public boolean looksStructural() {
            for (VcfVariantType type : observedTypes) {
                if (VariantTypeVisuals.isStructural(type)) {
                    return true;
                }
            }
            if (infoHeaderFields != null) {
                for (VcfHeaderFieldDef field : infoHeaderFields) {
                    if (field == null || field.id() == null) {
                        continue;
                    }
                    String id = field.id();
                    if (id.equalsIgnoreCase("SVTYPE")
                            || id.equalsIgnoreCase("SVLEN")
                            || id.equalsIgnoreCase("CHR2")
                            || id.equalsIgnoreCase("END2")) {
                        return true;
                    }
                }
            }
            String name = file != null ? file.getName().toLowerCase(java.util.Locale.ROOT) : "";
            return name.contains(".sv.")
                || name.contains(".cnv.")
                || name.contains("_sv.")
                || name.contains("_cnv.")
                || name.contains("cuddlysv")
                || name.contains("manta")
                || name.contains("delly")
                || name.endsWith(".sv.vcf.gz")
                || name.endsWith(".cnv.vcf.gz");
        }

        /**
         * Seed Analysis Manager effect categories from VCF kind at open so Point/SV
         * checkboxes appear even if the first chrom load is cancelled before annotate.
         * Real annotate still unions more via {@link #noteEffect}.
         */
        void seedExpectedEffectsFromKind() {
            if (!observedEffects.isEmpty()) {
                return;
            }
            if (looksStructural()) {
                noteEffects(EnumSet.of(VariantEffect.NONCODING_GENE, VariantEffect.INTERGENIC));
            } else {
                // Full Point palette (Missense…Intergenic); UI still skips generic CODING.
                noteEffects(EnumSet.allOf(VariantEffect.class));
            }
        }

        /** Install a restored mate index and mark the build complete. */
        public void installMateIndex(
                MateBreakpointIndex index, VcfReader.InterChromBreakendStyle style) {
            this.mateIndex = index != null ? index : MateBreakpointIndex.empty();
            this.breakendStyle = style;
            this.mateIndexBuildStarted.set(true);
        }

        public List<VcfHeaderFieldDef> getInfoHeaderFields() {
            return infoHeaderFields;
        }

        public List<VcfHeaderFieldDef> getFilterHeaderFields() {
            return filterHeaderFields;
        }

        public List<VcfHeaderFieldDef> getFormatHeaderFields() {
            return formatHeaderFields;
        }

        void noteType(VcfVariantType type) {
            if (type != null) {
                observedTypes.add(type);
            }
        }

        void noteTypes(java.util.Collection<VcfVariantType> types) {
            if (types == null || types.isEmpty()) {
                return;
            }
            for (VcfVariantType type : types) {
                noteType(type);
            }
        }

        void noteEffect(VariantEffect effect) {
            if (effect != null) {
                observedEffects.add(effect);
            }
        }

        void noteEffects(java.util.Collection<VariantEffect> effects) {
            if (effects == null || effects.isEmpty()) {
                return;
            }
            for (VariantEffect effect : effects) {
                noteEffect(effect);
            }
        }

        public Set<VcfVariantType> getObservedTypes() {
            return EnumSet.copyOf(observedTypes);
        }

        public Set<VariantEffect> getObservedEffects() {
            return EnumSet.copyOf(observedEffects);
        }
    }
}
