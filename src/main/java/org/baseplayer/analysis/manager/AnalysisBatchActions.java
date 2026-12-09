package org.baseplayer.analysis.manager;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import org.baseplayer.io.VcfManager;
import org.baseplayer.samples.SampleGroup;
import org.baseplayer.samples.SampleTrack;
import org.baseplayer.services.LoadingManager;
import org.baseplayer.services.SampleRegistry;
import org.baseplayer.services.ServiceRegistry;
import org.baseplayer.services.ThreadRunner;
import org.baseplayer.variant.ComparisonProgress;
import org.baseplayer.analysis.allelecn.AlleleCnWriter;
import org.baseplayer.analysis.allelecn.AlleleCnInterval;
import org.baseplayer.analysis.signal.SignalDatasetCoordinator;
import org.baseplayer.variant.AlleleCnRegionBuilder;
import org.baseplayer.variant.VariantFilter;
import org.baseplayer.variant.VariantList;
import org.baseplayer.variant.ui.components.VariantClassWorkspace;

import org.baseplayer.components.AppDialog;

import javafx.application.Platform;
import javafx.util.Duration;

/**
 * Filter apply, debounce, on-demand field reload, annotate-all / reload-filtered chromosome
 * batches (Point + Signal), and on-demand allele-CN calling.
 * Chromosome batches call {@link ControlAnnotationOrchestrator#afterChromosomeHook()} per list.
 */
final class AnalysisBatchActions {

    private final ManagerContext ctx;
    private final TableUiCoordinator tables;
    private final ControlAnnotationOrchestrator control;
    private final Runnable loadData;

    /** Slider changes: apply 200 ms after the last move. */
    private final DebouncedAction filterDebounce =
        new DebouncedAction(Duration.millis(200), this::applyFiltersNow);
    /** Checkbox/filter actions: short delay so the UI paints first. */
    private final DebouncedAction immediateFilterApply =
        new DebouncedAction(Duration.millis(40), this::applyFiltersNow, true);
    /** Signal Sample Comparison: debounced slider → session settings (not VCF applyFiltersNow). */
    private final DebouncedAction signalComparisonDebounce =
        new DebouncedAction(Duration.millis(200), this::applySignalComparison);
    /** Signal Sample Comparison: short-delay apply for gene/tags/window/Apply. */
    private final DebouncedAction signalComparisonImmediate =
        new DebouncedAction(Duration.millis(40), this::applySignalComparison, true);
    /** Coalesce rapid Add-field actions into one on-demand field-value reload. */
    private final DebouncedAction onDemandFieldReload =
        new DebouncedAction(Duration.millis(600), this::runOnDemandFieldReload);
    private boolean pendingOnDemandFieldReload;

    AnalysisBatchActions(
            ManagerContext ctx,
            TableUiCoordinator tables,
            ControlAnnotationOrchestrator control,
            Runnable loadData) {
        this.ctx = ctx;
        this.tables = tables;
        this.control = control;
        this.loadData = loadData;
    }

    // ── Scheduling ────────────────────────────────────────────────────────────

    private boolean filterEventsBlocked() {
        return ctx.filterEvents.isSuppressed() || ctx.isAllChromosomeAnnotationRunning();
    }

    /** Debounced filter update: rapid slider movements trigger one update after the last change. */
    void scheduleFilterUpdate() {
        if (!filterEventsBlocked()) {
            filterDebounce.schedule();
        }
    }

    void scheduleImmediateFilterApply() {
        if (!filterEventsBlocked()) {
            immediateFilterApply.schedule();
        }
    }

    /** Debounced Signal Sample Comparison apply (slider); writes {@code SignalComparisonSettings}. */
    void scheduleSignalComparisonUpdate() {
        if (!ctx.filterEvents.isSuppressed() && !ctx.isAllChromosomeAnnotationRunning()) {
            signalComparisonDebounce.schedule();
        }
    }

    /** Immediate Signal Sample Comparison apply (gene/tags/window/Apply button). */
    void scheduleImmediateSignalComparisonApply() {
        if (!ctx.filterEvents.isSuppressed() && !ctx.isAllChromosomeAnnotationRunning()) {
            signalComparisonImmediate.schedule();
        }
    }

    private void applySignalComparison() {
        ctx.modeHost.applySignalComparison();
    }

    void cancelPendingFilterTimers() {
        filterDebounce.stop();
        immediateFilterApply.stop();
        signalComparisonDebounce.stop();
        signalComparisonImmediate.stop();
        onDemandFieldReload.stop();
        pendingOnDemandFieldReload = false;
    }

    public void loadFilterState(VariantFilter filter) {
        try (org.baseplayer.util.EventGate _ = ctx.filterEvents.suppress()) {
            VariantFilter point = filter != null && filter.getPointSlice() != null
                ? filter.getPointSlice()
                : filter;
            VariantFilter sv = filter != null && filter.getSvSlice() != null
                ? filter.getSvSlice()
                : filter;
            if (ctx.modeHost.point() != null) {
                ctx.modeHost.point().loadSlice(point);
            }
            if (ctx.modeHost.sv() != null) {
                ctx.modeHost.sv().loadSlice(sv);
            }
        }
        cancelPendingFilterTimers();
        ctx.pendingReloadFilter = null;
        for (VariantClassWorkspace ws : ctx.workspaces()) {
            ws.hideReloadBanner();
        }
    }

    void applyFiltersNow() {
        if (ctx.filterEvents.isSuppressed()) {
            return;
        }

        VariantFilter filter = ctx.buildFilterFromUI();
        // New INFO/FORMAT/FILTER values are not on nodes until reload — coalesce into one load.
        if (needsOnDemandFieldReload(filter)) {
            if (ctx.vcfManager != null) {
                ctx.vcfManager.setCurrentFilterForNextLoad(filter);
            }
            scheduleOnDemandFieldReload();
        }

        if (ctx.isAllChromosomeAnnotationRunning()) {
            return;
        }

        // Genotype roles (het/hom/present) use the same visible-chain filter path as
        // AF/GQ/etc.
        if (ctx.vcfManager != null) {
            ctx.vcfManager.setCurrentFilterForNextLoad(filter);
            ctx.vcfManager.applyFilter(filter);
        }

        boolean reloadNeeded = false;
        for (VariantClassWorkspace ws : ctx.workspaces()) {
            if (ws.anyFilterLooserThanSnapshot()) {
                reloadNeeded = true;
                break;
            }
        }
        // On-demand field reload owns the banner while pending.
        if (!pendingOnDemandFieldReload) {
            ctx.pendingReloadFilter = reloadNeeded ? filter : null;
            for (VariantClassWorkspace ws : ctx.workspaces()) {
                ws.refreshReloadBannerState(reloadNeeded, "Reload needed");
            }
        }
        tables.scheduleRebuild(filter);
    }

    private void scheduleOnDemandFieldReload() {
        pendingOnDemandFieldReload = true;
        for (VariantClassWorkspace ws : ctx.workspaces()) {
            ws.refreshReloadBannerState(true, "Loading filter fields…");
        }
        onDemandFieldReload.schedule();
    }

    private void runOnDemandFieldReload() {
        if (!pendingOnDemandFieldReload) {
            return;
        }
        if (ctx.filterEvents.isSuppressed()) {
            return;
        }
        if (ctx.isAllChromosomeAnnotationRunning()) {
            // Retry after the in-flight load finishes (see completeAllChromosomeAnnotation).
            return;
        }
        VariantFilter filter = ctx.buildFilterFromUI();
        if (!needsOnDemandFieldReload(filter)) {
            pendingOnDemandFieldReload = false;
            for (VariantClassWorkspace ws : ctx.workspaces()) {
                ws.hideReloadBanner();
            }
            return;
        }
        pendingOnDemandFieldReload = false;
        ctx.pendingReloadFilter = filter;
        reloadFilteredVariants();
    }

    /**
     * True when the UI asks for INFO/FORMAT keys or the FILTER column that were not
     * persisted on the last load — those values are kept out of memory until requested.
     */
    private boolean needsOnDemandFieldReload(VariantFilter filter) {
        if (filter == null || ctx.vcfManager == null) {
            return false;
        }
        VariantFilter loaded = ctx.vcfManager.getCurrentLoadedFilter();
        if (filter.shouldPersistVcfFilter()
                && (loaded == null || !loaded.shouldPersistVcfFilter())) {
            return true;
        }
        // INFO/FORMAT keys live on point/SV slices of the merged filter — never read the
        // empty parent maps with getInfoFieldFilters()/getFormatFieldFilters().
        if (keysMissingIgnoreCase(
                filter.infoFilterKeys(),
                loaded != null ? loaded.infoFilterKeys() : Set.of())) {
            return true;
        }
        return keysMissingIgnoreCase(
            filter.formatKeysToPersist(),
            loaded != null ? loaded.formatKeysToPersist() : Set.of());
    }

    private static boolean keysMissingIgnoreCase(Set<String> needed, Set<String> have) {
        if (needed == null || needed.isEmpty()) {
            return false;
        }
        if (have == null) {
            have = Set.of();
        }
        for (String key : needed) {
            if (key == null || key.isBlank()) {
                continue;
            }
            if (have.contains(key)) {
                continue;
            }
            boolean found = false;
            for (String existing : have) {
                if (existing != null && existing.equalsIgnoreCase(key)) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                return true;
            }
        }
        return false;
    }

    // ── Annotate-all / reload ─────────────────────────────────────────────────

    void annotateAllChromosomes() {
        if (ctx.isAllChromosomeAnnotationRunning()) {
            return;
        }
        // Signal mode: same button contract, different collect implementation.
        if (ctx.modeHost.isSignalModeSelected()) {
            annotateAllSignal();
            return;
        }
        if (ctx.vcfManager == null) {
            return;
        }
        ctx.modeHost.refreshMutationAllChromosomesButtons();
        org.baseplayer.analysis.AllChromAction action =
            ctx.modeHost.allChromActionForActiveMutationMode();
        if (action == org.baseplayer.analysis.AllChromAction.CALCULATE) {
            calculateInheritanceAllChromosomes();
            return;
        }
        if (action == org.baseplayer.analysis.AllChromAction.DISCOVER
            || action == org.baseplayer.analysis.AllChromAction.COMPARE) {
            runMutationGenomewide(action);
            return;
        }
        List<String> chromosomes = ctx.referenceChromosomeOrder();
        if (chromosomes.isEmpty()) {
            tables.setPlaceholder("No chromosomes available in dropdown");
            return;
        }
        runChromosomeBatch(
            "Annotating all chromosomes…",
            chromosomes,
            ctx::buildFilterFromUI,
            "No chromosomes available for annotation");
    }

    private void runMutationGenomewide(org.baseplayer.analysis.AllChromAction action) {
        List<String> chromosomes = ctx.referenceChromosomeOrder();
        if (chromosomes.isEmpty()) {
            tables.setPlaceholder("No chromosomes available in dropdown");
            return;
        }
        org.baseplayer.analysis.AnalysisMode mode = ctx.modeHost.activeMutationMode();
        org.baseplayer.analysis.ui.MutationPatternHost patterns = ctx.modeHost.patternHost(mode);
        org.baseplayer.analysis.pattern.SamplePatternEngine.Settings settings =
            patterns != null ? patterns.controls().buildSettings() : null;
        org.baseplayer.variant.VariantFilter filter = ctx.buildFilterFromUI();
        org.baseplayer.analysis.DifferenceThresholds thr =
            org.baseplayer.analysis.AnalysisSession.get().getThresholds();
        ctx.busyGate.run(action.buttonText() + "…", onDone -> {
            org.baseplayer.services.ThreadRunner.RunnerTask task =
                org.baseplayer.analysis.mutation.MutationGenomewideRunner.run(
                    mode,
                    action,
                    chromosomes,
                    filter,
                    thr,
                    settings,
                    control.afterChromosomeHook(),
                    new org.baseplayer.analysis.mutation.MutationGenomewideRunner.Listener() {
                        @Override
                        public void onStarted(
                            org.baseplayer.analysis.AnalysisMode runMode,
                            org.baseplayer.analysis.AllChromAction act) {
                            if (patterns != null) {
                                patterns.controls().setBusy(true);
                                patterns.controls().setStatus(act.buttonText() + "…");
                            }
                        }

                        @Override
                        public void onFinished(
                            org.baseplayer.analysis.AnalysisMode runMode,
                            org.baseplayer.analysis.AllChromAction act,
                            org.baseplayer.analysis.groupstat.GroupStatResult filteredOrRaw,
                            org.baseplayer.analysis.pattern.SamplePatternEngine.Result patternOrNull) {
                            org.baseplayer.analysis.ui.MutationEnrichmentPanel panel =
                                ctx.modeHost.enrichmentPanel(runMode);
                            if (panel != null) {
                                panel.refreshFromSession(true);
                            }
                            if (patterns != null) {
                                patterns.controls().setBusy(false);
                                patterns.controls().refreshApplyEnabled(runMode);
                                if (patternOrNull != null) {
                                    int kept = filteredOrRaw != null ? filteredOrRaw.rows().size() : 0;
                                    int raw = patternOrNull.markers() != null
                                        ? patternOrNull.markers().rows().size() : 0;
                                    patterns.controls().setStatus(String.format(
                                        java.util.Locale.ROOT,
                                        "%s · showing %d / %d",
                                        patternOrNull.summary(),
                                        kept,
                                        raw));
                                } else if (filteredOrRaw != null) {
                                    patterns.controls().setStatus(filteredOrRaw.summary());
                                }
                            }
                            onDone.run();
                        }

                        @Override
                        public void onFailed(
                            org.baseplayer.analysis.AnalysisMode runMode,
                            org.baseplayer.analysis.AllChromAction act,
                            String message) {
                            if (patterns != null) {
                                patterns.controls().setBusy(false);
                                patterns.controls().setStatus(
                                    message != null ? message : "Failed");
                            }
                            tables.setPlaceholder(message != null ? message : "Failed");
                            onDone.run();
                        }

                        @Override
                        public void onCancelled(
                            org.baseplayer.analysis.AnalysisMode runMode,
                            org.baseplayer.analysis.AllChromAction act) {
                            if (patterns != null) {
                                patterns.controls().setBusy(false);
                                patterns.controls().setStatus("Cancelled");
                            }
                            onDone.run();
                        }
                    });
            if (task == null) {
                onDone.run();
            } else if (ctx.busyGate != null) {
                ctx.busyGate.setStatusMessage(action.buttonText() + "…");
                ctx.busyGate.sync();
                org.baseplayer.services.ThreadRunner.get().notifyDescriptionChanged();
            }
        });
    }

    private void annotateAllSignal() {
        ctx.modeHost.syncActiveSignalPointers();
        if (ctx.modeHost.signalWorkspace() == null) {
            return;
        }
        ctx.modeHost.signalWorkspace().activateSessionSlice();
        ctx.modeHost.refreshSignalAllChromosomesButton();
        org.baseplayer.analysis.AllChromAction action =
            ctx.modeHost.signalWorkspace().actionForToolTab(
                ctx.modeHost.signalToolTabPane() != null
                    ? ctx.modeHost.signalToolTabPane().getSelectionModel().getSelectedItem()
                    : null);
        ctx.busyGate.run(action.buttonText() + "…", onDone -> {
            // Keep the busy gate task — do not replace it with the nested annotate/
            // discover task, or LoadingPopup can drop when the nested task is null
            // (CompactTableGrid fast path) or finishes mid-chain.
            ThreadRunner.RunnerTask task = ctx.modeHost.signalWorkspace().runAllChromosomes(action, onDone);
            if (task == null
                && action == org.baseplayer.analysis.AllChromAction.ANNOTATE) {
                // Annotate always returns a task when work starts; null = nothing to run.
                onDone.run();
            } else if (task == null
                && ctx.busyGate != null
                && !ctx.busyGate.isAllChromosomeAnnotationRunning()) {
                onDone.run();
            } else if (ctx.busyGate != null) {
                ctx.busyGate.setStatusMessage(action.buttonText() + "…");
                ctx.busyGate.sync();
                ThreadRunner.get().notifyDescriptionChanged();
            }
        });
    }

    void reloadFilteredVariants() {
        if (ctx.vcfManager == null || ctx.isAllChromosomeAnnotationRunning()) {
            return;
        }
        VariantFilter target =
            ctx.pendingReloadFilter != null ? ctx.pendingReloadFilter : ctx.buildFilterFromUI();
        ctx.pendingReloadFilter = null;
        ctx.hideReloadBanners();

        List<String> chromosomes =
            ctx.vcfManager.getCachedChromosomesInOrder(ctx.referenceChromosomeOrder());
        if (chromosomes.isEmpty() && ctx.chromosome != null && !ctx.chromosome.isBlank()) {
            chromosomes = List.of(ctx.chromosome);
        }
        if (chromosomes.isEmpty()) {
            return;
        }

        ctx.sourceVariants = null;
        tables.clearTableItemsForChromosomeSwitch();
        tables.setPlaceholder("Reloading variants…");
        ctx.vcfManager.setCurrentFilterForNextLoad(target);
        ctx.vcfManager.markAllCachedVariantListsDirty();

        final VariantFilter filterSnapshot = target.copy();
        runChromosomeBatch(
            "Reloading variants…",
            List.copyOf(chromosomes),
            () -> filterSnapshot,
            "No cached chromosomes to reload");
    }

    /**
     * Shared annotate-all / reload body: busy chrome, per-chromosome control AF hook,
     * then {@link #finishAllChromosomeAnnotationResult}.
     */
    private void runChromosomeBatch(
            String status,
            List<String> chromosomes,
            Supplier<VariantFilter> filter,
            String emptyMessage) {
        ctx.busyGate.run(status, onDone -> {
            ThreadRunner.RunnerTask task = ctx.vcfManager.annotateAllReferenceChromosomes(
                filter.get(),
                chromosomes,
                progress -> ctx.busyGate.updateProgress(progress),
                result -> {
                    finishAllChromosomeAnnotationResult(result);
                    onDone.run();
                },
                control.afterChromosomeHook());
            if (task == null) {
                tables.setPlaceholder(emptyMessage);
                onDone.run();
                return;
            }
            ThreadRunner.RunnerTask gate = ctx.busyGate.getAllChromosomeAnnotationTask();
            if (gate != null) {
                gate.setProgressSuffix("0/" + chromosomes.size() + " chromosomes, rows: 0");
                ThreadRunner.get().notifyDescriptionChanged();
            }
        });
    }

    /** Point/SV annotate-all / reload completion (busy chrome released by {@code onDone}). */
    private void finishAllChromosomeAnnotationResult(
        VcfManager.AllChromosomeAnnotationResult result) {
        // Annotate-all already materializes every chromosome with the current UI filter,
        // so a leftover "Reload needed" banner from soft filter apply is stale — unless
        // more INFO/FORMAT/FILTER keys were added while the load was running.
        if (result != null && !result.cancelled()) {
            ctx.pendingReloadFilter = null;
            VariantFilter filter = ctx.buildFilterFromUI();
            if (ctx.vcfManager != null) {
                ctx.vcfManager.setCurrentFilterForNextLoad(filter);
                ctx.vcfManager.applyFilter(filter);
            }
            if (pendingOnDemandFieldReload || needsOnDemandFieldReload(filter)) {
                scheduleOnDemandFieldReload();
            } else {
                for (VariantClassWorkspace ws : ctx.workspaces()) {
                    ws.hideReloadBanner();
                }
            }
        }

        ctx.sourceVariants = null;
        ctx.lastSeenVariantsRevision = -1;
        if (result != null && !result.cancelled() && result.completedChromosomes() > 0) {
            org.baseplayer.project.ProjectSessionState.get().markDirty();
            // Variant cache is gene-annotated — auto-run group comparison when groups exist.
            org.baseplayer.analysis.mutation.MutationGroupComparisonRunner.runAutoAfterAnnotation();
        }
        loadData.run();
    }

    // ── Inheritance calling (trio patterns + allele CN) ─────────────────────────────

    private enum CalcScope { LOADED, ALL_CHROMS }

    private InheritanceCallingPanel activeInheritancePanel() {
        return ctx.modeHost.inheritancePanel(ctx.modeHost.activeMutationMode());
    }

    /** Info dialog + false when the active Inheritance panel cannot run yet. */
    private boolean inheritanceReady(InheritanceCallingPanel panel) {
        if (panel != null && panel.isReady()) {
            return true;
        }
        showAlleleCnInfo(panel != null && panel.notReadyReason() != null
            ? panel.notReadyReason()
            : "Tag samples in the Inheritance tab first.");
        return false;
    }

    /** Put the selected trio pattern's roles into both Sample Comparison panels (no apply). */
    private void applyInheritanceRolesToComparison(InheritanceCallingPanel panel) {
        for (VariantClassWorkspace ws : ctx.workspaces()) {
            if (ws.comparison() != null) {
                ws.comparison().applyTagRoles(panel.selectedPattern().roles());
            }
        }
    }

    /**
     * Inheritance tab Calculate (loaded chromosomes): allele CN writes tables; trio patterns
     * push their roles into Sample Comparison and refresh the tables.
     */
    void calculateInheritanceLoaded() {
        InheritanceCallingPanel panel = activeInheritancePanel();
        if (!inheritanceReady(panel)) {
            return;
        }
        if (panel.selectedPattern().isAlleleCn()) {
            calculateAlleleCn(CalcScope.LOADED);
            return;
        }
        applyInheritanceRolesToComparison(panel);
        scheduleImmediateFilterApply();
    }

    /** Inheritance panel "Calculate all chromosomes" (and toolbar when Inheritance is selected). */
    void calculateInheritanceAll() {
        calculateInheritanceAllChromosomes();
    }

    /** Inheritance tab "Calculate All Chromosomes". */
    private void calculateInheritanceAllChromosomes() {
        InheritanceCallingPanel panel = activeInheritancePanel();
        if (!inheritanceReady(panel)) {
            return;
        }
        if (panel.selectedPattern().isAlleleCn()) {
            calculateAlleleCn(CalcScope.ALL_CHROMS);
            return;
        }
        applyInheritanceRolesToComparison(panel);
        runMutationGenomewide(org.baseplayer.analysis.AllChromAction.DISCOVER);
    }

    /**
     * On-demand allele-CN calling from the Inheritance tab's Allele CN pattern. Emits
     * allele-CN TABLE files per child track (ASCAT path), isolated per sample group.
     * {@link CalcScope#LOADED} walks chromosomes present in the live VCF cache;
     * {@link CalcScope#ALL_CHROMS} walks every reference chromosome. Both scopes
     * genotype-stream each chromosome for calling (never the gene-annotated cache).
     */
    private void calculateAlleleCn(CalcScope scope) {
        InheritanceCallingPanel panel = activeInheritancePanel();
        final VariantFilter filterSnapshot;
        try {
            filterSnapshot = ctx.buildFilterFromUI();
        } catch (RuntimeException ex) {
            return;
        }
        if (panel == null || filterSnapshot == null) {
            return;
        }
        // Roles come from the Inheritance panel, never from Sample Comparison state.
        panel.applyRolesToFilter(filterSnapshot);
        if (!filterSnapshot.isAlleleCnMode()) {
            showAlleleCnInfo("Tag a Child and a Parental/Marker track, then try again.");
            return;
        }

        final VcfManager vcf = ctx.vcfManager;
        final List<String> chromosomes;
        final Map<String, VariantList> loaded = new HashMap<>();
        if (scope == CalcScope.ALL_CHROMS) {
            if (vcf == null || !vcf.hasLoadedVcf()) {
                showAlleleCnInfo("Load VCF samples first.");
                return;
            }
            chromosomes = List.copyOf(ctx.referenceChromosomeOrder());
        } else {
            // Live cache — Analysis Manager's sourceVariantLists can still name the
            // first chromosome after a main-view switch to another chrom.
            List<VcfManager.CachedChromosomeVariants> sources = ctx.cachedVariantSources();
            ctx.sourceVariantLists = sources;
            List<String> names = new ArrayList<>();
            for (VcfManager.CachedChromosomeVariants cached : sources) {
                if (cached == null || cached.chromosome() == null || cached.variants() == null) {
                    continue;
                }
                names.add(cached.chromosome());
                loaded.put(cached.chromosome(), cached.variants());
            }
            // Ensure the chromosome currently on screen is included even if the
            // preferred-order walk missed an alias key.
            if (vcf != null) {
                String active = vcf.getLastLoadedChromosome();
                VariantList activeList = active != null ? vcf.getCachedVariants(active) : null;
                if (active != null && activeList != null && !activeList.isEmpty()
                        && !loaded.containsKey(active)) {
                    // Match whatever key findCached already resolved.
                    String key = activeList.getChromosome() != null && !activeList.getChromosome().isBlank()
                        ? activeList.getChromosome()
                        : active;
                    if (!loaded.containsKey(key)) {
                        names.add(key);
                        loaded.put(key, activeList);
                    }
                }
            }
            chromosomes = names;
            System.err.println("[AlleleCN] LOADED chromosomes=" + chromosomes);
            System.err.flush();
        }
        if (chromosomes.isEmpty()) {
            showAlleleCnInfo(scope == CalcScope.ALL_CHROMS
                ? "No chromosomes available."
                : "No cached chromosome variants to calculate allele CN on.");
            return;
        }

        // busyGate owns the loading chrome; submitQuiet avoids a second popup entry.
        ctx.busyGate.run("Calculating allele CN…", onDone -> {
            ThreadRunner.RunnerTask task = ThreadRunner.get().submitQuiet(
                "Calculating allele CN…",
                () -> computeAlleleCn(scope, filterSnapshot, chromosomes, loaded),
                result -> {
                    onDone.run();
                    if (result != null) {
                        finishAlleleCn(result);
                    }
                });
            task.onCancel(() -> Platform.runLater(onDone));
        });
    }

    /** Worker: build intervals per chromosome and group pool, write one table per child track. */
    private AlleleCnCalcResult computeAlleleCn(
            CalcScope scope,
            VariantFilter filterSnapshot,
            List<String> chromosomes,
            Map<String, VariantList> loaded) {
        SampleRegistry registry = ServiceRegistry.getInstance().getSampleRegistry();
        List<SampleTrack> allTracks = registry.getSampleTracks();
        Set<Integer> allHet = filterSnapshot.getAlleleCnHetTrackIndices();
        Set<Integer> allHom = filterSnapshot.getAlleleCnHomTrackIndices();
        if (allHet.isEmpty() || allHom.isEmpty()) {
            return AlleleCnCalcResult.message("No Parental/Marker (het) and Child (hom) tracks found.");
        }

        List<Set<Integer>> hetPools = new ArrayList<>();
        List<Set<Integer>> homPools = new ArrayList<>();
        buildAlleleCnTrackPools(registry, allTracks, allHet, allHom, hetPools, homPools);
        if (hetPools.isEmpty()) {
            return AlleleCnCalcResult.message(
                "No sample group contains both Parental/Marker and Child roles.");
        }

        int gapBp = filterSnapshot.alleleCnGapBp();
        Map<Integer, List<AlleleCnInterval>> byTrack = new HashMap<>();
        int total = Math.max(1, chromosomes.size() * hetPools.size());
        ComparisonProgress progress = new ComparisonProgress(
            total,
            filterSnapshot.comparisonCohortSummary(),
            tables::updateTableRebuildProgress,
            (cur, tot) -> LoadingManager.get().setProgress(cur, tot));
        List<String> warnings = new ArrayList<>();
        int step = 0;
        for (String chrom : chromosomes) {
            if (Thread.currentThread().isInterrupted()) {
                return null;
            }
            // Always genotype-stream for allele CN (do not use the gene-annotated
            // cache). Effect retention drops intergenic parental hets — LOADED used
            // to read that cache and could emit 0 intervals on later chromosomes.
            VariantList variants = ctx.vcfManager.prepareChromosomeForAlleleCnCalling(
                chrom, filterSnapshot, warnings).list();
            for (int pool = 0; pool < hetPools.size(); pool++) {
                step++;
                if (variants == null || variants.isEmpty() || variants.getFirst() == null) {
                    System.err.println(
                        "[AlleleCN] skip chrom=" + chrom
                            + " pool=" + (pool + 1) + "/" + hetPools.size()
                            + " reason=empty genotype stream"
                            + (loaded.containsKey(chrom)
                                ? " (annotated cache had "
                                    + (loaded.get(chrom) != null ? loaded.get(chrom).size() : 0)
                                    + " nodes)"
                                : ""));
                    System.err.flush();
                    progress.beginChrom(step, chrom, 0);
                    progress.finishChrom();
                    continue;
                }
                progress.beginChrom(step, chrom, variants.size());
                System.err.println(
                    "[AlleleCN] calculate chrom=" + chrom
                        + " pool=" + (pool + 1) + "/" + hetPools.size()
                        + " nodes=" + variants.size()
                        + " gapBp=" + gapBp
                        + " hetTracks=" + hetPools.get(pool).size()
                        + " childTracks=" + homPools.get(pool).size()
                        + " source=genotype-stream");
                System.err.flush();
                List<AlleleCnInterval> built = AlleleCnRegionBuilder.buildIntervals(
                    chrom,
                    variants.getFirst(),
                    filterSnapshot,
                    hetPools.get(pool),
                    homPools.get(pool),
                    gapBp,
                    progress);
                for (AlleleCnInterval iv : built) {
                    byTrack.computeIfAbsent(iv.trackIndex(), k -> new ArrayList<>()).add(iv);
                }
                progress.finishChrom();
            }
        }
        progress.done();

        // Write files off FX; attach on the FX thread in finishAlleleCn.
        List<AlleleCnAttach> attaches = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        for (Map.Entry<Integer, List<AlleleCnInterval>> e : byTrack.entrySet()) {
            if (Thread.currentThread().isInterrupted()) {
                return null;
            }
            int trackIndex = e.getKey();
            if (trackIndex < 0 || trackIndex >= allTracks.size()) {
                continue;
            }
            SampleTrack track = allTracks.get(trackIndex);
            if (track == null) {
                continue;
            }
            try {
                Path path = AlleleCnWriter.writeToProject(track, e.getValue());
                attaches.add(new AlleleCnAttach(track, path));
            } catch (Exception ex) {
                errors.add(track.getDisplayName() + ": " + ex.getMessage());
            }
        }
        if (attaches.isEmpty()) {
            if (!errors.isEmpty()) {
                return AlleleCnCalcResult.message("Allele-CN write failed:\n" + String.join("\n", errors));
            }
            return AlleleCnCalcResult.message("No allele-CN segments found for Child tracks.");
        }
        String msg = "Wrote " + attaches.size() + " allele-CN table"
            + (attaches.size() == 1 ? "" : "s")
            + " (nMinor=0, nMajor=2, genotype AA/BB/?). Signal lists genes across all chromosomes.";
        if (!warnings.isEmpty()) {
            msg += "\n\nSkipped / warnings:\n" + String.join("\n", warnings);
        }
        if (!errors.isEmpty()) {
            msg += "\n\nSome tracks failed:\n" + String.join("\n", errors);
        }
        return new AlleleCnCalcResult(msg, attaches);
    }

    /** FX: attach tables, open Signal, annotate all chroms. Does not change sample visibility. */
    private void finishAlleleCn(AlleleCnCalcResult result) {
        List<SampleTrack> attached = new ArrayList<>();
        List<Path> paths = new ArrayList<>();
        for (AlleleCnAttach attach : result.attaches()) {
            try {
                AlleleCnWriter.attachQuiet(attach.track(), attach.path());
                attached.add(attach.track());
                paths.add(attach.path());
            } catch (Exception ex) {
                // Keep attaching remaining tracks.
                System.err.println("Allele-CN attach failed: " + ex.getMessage());
            }
        }
        if (!attached.isEmpty()) {
            String datasetId = SignalDatasetCoordinator
                .registerOpenedSilent(attached, paths, null).orElse(null);
            SignalDatasetCoordinator.openAnalysisForDataset(datasetId);
            // Allele-CN tables are genome-wide files — gene list must cover all chroms.
            Platform.runLater(() -> {
                if (ctx.modeHost != null && ctx.modeHost.signalWorkspace() != null) {
                    ctx.modeHost.signalWorkspace().annotateAllChromosomes();
                }
            });
        }
        if (result.message() != null && !result.message().isBlank()) {
            showAlleleCnInfo(result.message());
        }
    }

    private record AlleleCnAttach(SampleTrack track, Path path) {}

    private record AlleleCnCalcResult(String message, List<AlleleCnAttach> attaches) {
        static AlleleCnCalcResult message(String message) {
            return new AlleleCnCalcResult(message, List.of());
        }
    }

    /**
     * One het/hom track-index pool per included {@link SampleGroup} that has both roles;
     * plus an ungrouped pool for het/hom-role tracks in no group.
     */
    private static void buildAlleleCnTrackPools(
            SampleRegistry registry,
            List<SampleTrack> allTracks,
            Set<Integer> allHet,
            Set<Integer> allHom,
            List<Set<Integer>> hetPools,
            List<Set<Integer>> homPools) {
        Set<Integer> assignedHom = new HashSet<>();
        Set<Integer> assignedHet = new HashSet<>();
        List<SampleGroup> groups = registry.getSampleGroups();
        if (groups != null) {
            for (SampleGroup group : groups) {
                if (group == null || !group.isIncludedInProject()) {
                    continue;
                }
                Set<Integer> het = new HashSet<>();
                Set<Integer> hom = new HashSet<>();
                for (SampleTrack track : registry.getTracksInGroup(group.getId())) {
                    if (track == null) {
                        continue;
                    }
                    int idx = track.getRegistryIndex();
                    if (idx < 0) {
                        idx = allTracks.indexOf(track);
                    }
                    if (idx < 0) {
                        continue;
                    }
                    if (allHet.contains(idx)) {
                        het.add(idx);
                    }
                    if (allHom.contains(idx)) {
                        hom.add(idx);
                    }
                }
                if (!het.isEmpty() && !hom.isEmpty()) {
                    hetPools.add(het);
                    homPools.add(hom);
                    assignedHet.addAll(het);
                    assignedHom.addAll(hom);
                }
            }
        }
        Set<Integer> ungroupedHet = new HashSet<>();
        Set<Integer> ungroupedHom = new HashSet<>();
        for (Integer idx : allHet) {
            if (idx != null && !assignedHet.contains(idx)) {
                ungroupedHet.add(idx);
            }
        }
        for (Integer idx : allHom) {
            if (idx != null && !assignedHom.contains(idx)) {
                ungroupedHom.add(idx);
            }
        }
        if (!ungroupedHet.isEmpty() && !ungroupedHom.isEmpty()) {
            hetPools.add(ungroupedHet);
            homPools.add(ungroupedHom);
        }
        // Fallback: no groups at all — use global role sets.
        if (hetPools.isEmpty() && !allHet.isEmpty() && !allHom.isEmpty()) {
            hetPools.add(Set.copyOf(allHet));
            homPools.add(Set.copyOf(allHom));
        }
    }

    private void showAlleleCnInfo(String message) {
        AppDialog.info(ctx.stage, "Inheritance calling", null, message);
    }
}
