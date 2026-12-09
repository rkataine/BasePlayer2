package org.baseplayer.services;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import org.baseplayer.annotation.AnnotationData;
import org.baseplayer.draw.DrawStack;
import org.baseplayer.genome.gene.GeneLocation;
import org.baseplayer.project.ProjectSessionState;
import org.baseplayer.samples.Sample;
import org.baseplayer.samples.SampleGroup;
import org.baseplayer.samples.SampleTag;
import org.baseplayer.samples.SampleTrack;
import org.baseplayer.utils.DrawColors;

import javafx.application.Platform;
import javafx.beans.binding.DoubleBinding;
import javafx.beans.property.DoubleProperty;
import javafx.beans.property.IntegerProperty;
import javafx.beans.property.SimpleDoubleProperty;
import javafx.beans.property.SimpleIntegerProperty;
import javafx.collections.FXCollections;
import javafx.collections.ListChangeListener;
import javafx.collections.ObservableList;
import javafx.scene.paint.Color;

@SuppressWarnings("this-escape")
public class SampleRegistry extends TrackViewportRegistry {

    public static final double DEFAULT_MASTER_TRACK_HEIGHT = DEFAULT_MASTER_BAND_HEIGHT_PIXELS;

    public enum SubsetSource {
        TEXT_FILTER,
        GENE_FOCUS
    }

    /**
     * Prefix for {@link #getFocusedGeneName()} when focus came from a comparison
     * cluster click (aggregate band). Banner / sidebar detect cluster mode via this.
     */
    public static final String CLUSTER_FOCUS_PREFIX = "Cluster · ";

    private final ObservableList<SampleTrack> sampleTracks = FXCollections.observableArrayList();
    private final List<String> sampleList = new ArrayList<>();
    private String activeSampleFilterQuery = "";
    private Set<SampleTrack> focusedTracks = null;
    private String focusedGeneName = null;
    private GeneLocation focusedGeneLocus = null;
    private final IntegerProperty geneFocusRevision = new SimpleIntegerProperty(0);
    private final List<Integer> cachedDisplayedTrackIndices = new ArrayList<>();
    private boolean displayedTrackIndicesDirty = true;
    private final Map<Integer, SampleGroup> sampleGroups = new LinkedHashMap<>();
    private int nextSampleGroupId = 1;
    /** Bumps whenever sample groups are created, assigned, cleared, recolored, or removed. */
    private final IntegerProperty sampleGroupsRevision = new SimpleIntegerProperty(0);
    /**
     * Height of the sample-filter strip under the master header. Draw stacks mirror this
     * as a spacer so TrackBodyCanvas stays row-aligned with the sidebar list.
     */
    private final DoubleProperty sampleFilterStripHeightPixels = new SimpleDoubleProperty(0);

    /**
     * When &gt; 0, list-change side effects (viewport normalize, session sync) are deferred
     * until {@link #endBatchTrackMutation()}. Used when opening hundreds of VCFs.
     */
    private int batchTrackMutationDepth = 0;
    private boolean batchTrackMutationDirty = false;

    public SampleRegistry() {
        sampleTracks.addListener((ListChangeListener<SampleTrack>) change -> {
            // Keep O(1) track indices current even during batch adds (load calls getTrackIndex).
            reindexSampleTracks();
            if (batchTrackMutationDepth > 0) {
                batchTrackMutationDirty = true;
                invalidateDisplayedTrackIndicesCache();
                return;
            }
            applyTrackListMutationSideEffects();
        });
    }

    /** Refresh {@link SampleTrack#getRegistryIndex()} for every track in list order. */
    private void reindexSampleTracks() {
        for (int i = 0; i < sampleTracks.size(); i++) {
            SampleTrack track = sampleTracks.get(i);
            if (track != null) {
                track.setRegistryIndex(i);
            }
        }
    }

    /**
     * Suppress per-add viewport resize / session rewrite while bulk-adding tracks.
     * Pair with {@link #endBatchTrackMutation()}.
     */
    public void beginBatchTrackMutation() {
        batchTrackMutationDepth++;
    }

    /** Flush deferred side effects from {@link #beginBatchTrackMutation()}. */
    public void endBatchTrackMutation() {
        if (batchTrackMutationDepth > 0) {
            batchTrackMutationDepth--;
        }
        if (batchTrackMutationDepth == 0 && batchTrackMutationDirty) {
            batchTrackMutationDirty = false;
            applyTrackListMutationSideEffects();
        }
    }

    private void applyTrackListMutationSideEffects() {
        invalidateDisplayedTrackIndicesCache();
        normalizeVisibleRangeAfterDisplayedTrackCountChange();
        notifyVariantIndexDirty();
        // Keep session dirty + live document sampleTracks in sync.
        Runnable sync = () -> {
            ProjectSessionState.get().markDirty();
            if (ProjectSessionState.get().isSuppressingDirty()) {
                return;
            }
            org.baseplayer.project.SessionDocumentSync.writeSampleTracksFromRuntime(
                ProjectSessionState.get().getFile());
            org.baseplayer.project.SessionDocumentSync.writeSampleGroupsFromRegistry();
        };
        if (Platform.isFxApplicationThread()) {
            sync.run();
        } else {
            Platform.runLater(sync);
        }
    }

    @Override
    protected void onVisibleTrackRangeOrRowHeightChanged() {
        // Viewport range / row height only affects which sample rows are drawn.
        // Aggregate density is over the displayed subset (filter / gene focus), not the
        // visible window — do not clear or recompute density here (causes flashing).
        invalidateSampleTrackVariantIndexes();
        if (!ProjectSessionState.get().isSuppressingDirty()) {
            org.baseplayer.project.SessionDocumentSync.writeViewportsFromRuntime();
        }
    }

    public ObservableList<SampleTrack> getSampleTracks() {
        return sampleTracks;
    }

    public int getTrackIndex(SampleTrack track) {
        if (track == null) {
            return -1;
        }
        int idx = track.getRegistryIndex();
        if (idx >= 0 && idx < sampleTracks.size() && sampleTracks.get(idx) == track) {
            return idx;
        }
        // Stale after an unsynced mutation — repair once, then trust the cache.
        reindexSampleTracks();
        idx = track.getRegistryIndex();
        if (idx >= 0 && idx < sampleTracks.size() && sampleTracks.get(idx) == track) {
            return idx;
        }
        return -1;
    }

    /**
     * Find an existing track whose display/name/sample name equals
     * {@code candidateName} after {@link #normalizeNameKey} (case-insensitive).
     * No substring or separator-alias matching — shared prefixes must not bind
     * the wrong VCF/matrix column onto a track.
     *
     * @return track index, or {@code -1} if none
     */
    public int findTrackIndexMatchingName(String candidateName) {
        String needle = normalizeNameKey(candidateName).toLowerCase(Locale.ROOT);
        if (needle.isEmpty()) {
            return -1;
        }
        for (int i = 0; i < sampleTracks.size(); i++) {
            SampleTrack track = sampleTracks.get(i);
            if (track == null) {
                continue;
            }
            if (needle.equals(normalizeNameKey(track.getDisplayName()).toLowerCase(Locale.ROOT))
                || needle.equals(normalizeNameKey(track.getName()).toLowerCase(Locale.ROOT))) {
                return i;
            }
            for (Sample sample : track.getSamples()) {
                if (sample == null) {
                    continue;
                }
                if (needle.equals(normalizeNameKey(sample.getName()).toLowerCase(Locale.ROOT))) {
                    return i;
                }
            }
        }
        return -1;
    }

    public SampleTrack findTrackMatchingName(String candidateName) {
        int index = findTrackIndexMatchingName(candidateName);
        if (index < 0 || index >= sampleTracks.size()) {
            return null;
        }
        return sampleTracks.get(index);
    }

    /**
     * Strip path and common genomic extensions so {@code Sample.bam} matches track
     * {@code Sample}. Separators and spelling must otherwise match exactly
     * (comparison is case-insensitive at the call site).
     */
    public static String normalizeNameKey(String name) {
        if (name == null) {
            return "";
        }
        String key = name.trim();
        if (key.isEmpty()) {
            return "";
        }
        int slash = Math.max(key.lastIndexOf('/'), key.lastIndexOf('\\'));
        if (slash >= 0 && slash + 1 < key.length()) {
            key = key.substring(slash + 1);
        }
        String lower = key.toLowerCase(Locale.ROOT);
        // Longer extensions first.
        String[] extensions = {
            ".vcf.gz", ".bed.gz", ".bigwig", ".bam", ".cram", ".vcf", ".bed", ".bw"
        };
        for (String ext : extensions) {
            if (lower.endsWith(ext)) {
                key = key.substring(0, key.length() - ext.length());
                break;
            }
        }
        return key.trim();
    }

    public void addSampleTrack(SampleTrack track) {
        if (track == null) {
            throw new IllegalArgumentException("Sample track cannot be null");
        }
        sampleTracks.add(track);
        invalidateDisplayedTrackIndicesCache();
    }

    public void removeSampleTrack(SampleTrack track) {
        if (track != null) {
            track.setRegistryIndex(-1);
        }
        sampleTracks.remove(track);
        invalidateDisplayedTrackIndicesCache();
    }

    /**
     * Move {@code tracks} into a contiguous block inserted before the track
     * currently at {@code beforeIndex} (or at the end if
     * {@code beforeIndex >= size}). Relative order among moved tracks (current
     * list order) is preserved. No-op when already in place or when none of the
     * tracks are registered.
     */
    public void moveSampleTracks(List<SampleTrack> tracks, int beforeIndex) {
        if (tracks == null || tracks.isEmpty() || sampleTracks.isEmpty()) {
            return;
        }
        Set<SampleTrack> wanted = Collections.newSetFromMap(new IdentityHashMap<>());
        for (SampleTrack track : tracks) {
            if (track != null) {
                wanted.add(track);
            }
        }
        if (wanted.isEmpty()) {
            return;
        }

        List<SampleTrack> moving = new ArrayList<>();
        List<SampleTrack> staying = new ArrayList<>();
        List<String> movingNames = new ArrayList<>();
        List<String> stayingNames = new ArrayList<>();
        boolean syncNames = sampleList.size() == sampleTracks.size();

        for (int i = 0; i < sampleTracks.size(); i++) {
            SampleTrack track = sampleTracks.get(i);
            if (wanted.contains(track)) {
                moving.add(track);
                if (syncNames) {
                    movingNames.add(sampleList.get(i));
                }
            } else {
                staying.add(track);
                if (syncNames) {
                    stayingNames.add(sampleList.get(i));
                }
            }
        }
        if (moving.isEmpty()) {
            return;
        }

        int clampedBefore = Math.max(0, Math.min(beforeIndex, sampleTracks.size()));
        int dest = 0;
        for (int i = 0; i < clampedBefore; i++) {
            if (!wanted.contains(sampleTracks.get(i))) {
                dest++;
            }
        }
        dest = Math.max(0, Math.min(dest, staying.size()));

        if (dest + moving.size() <= sampleTracks.size()) {
            boolean already = true;
            for (int i = 0; i < moving.size(); i++) {
                if (sampleTracks.get(dest + i) != moving.get(i)) {
                    already = false;
                    break;
                }
            }
            if (already) {
                return;
            }
        }

        List<SampleTrack> newOrder = new ArrayList<>(sampleTracks.size());
        newOrder.addAll(staying.subList(0, dest));
        newOrder.addAll(moving);
        newOrder.addAll(staying.subList(dest, staying.size()));

        beginBatchTrackMutation();
        try {
            sampleTracks.setAll(newOrder);
            if (syncNames) {
                List<String> newNames = new ArrayList<>(newOrder.size());
                newNames.addAll(stayingNames.subList(0, dest));
                newNames.addAll(movingNames);
                newNames.addAll(stayingNames.subList(dest, stayingNames.size()));
                sampleList.clear();
                sampleList.addAll(newNames);
            }
        } finally {
            endBatchTrackMutation();
        }
    }

    /**
     * Gather all members of {@code groupId} into one contiguous block near the
     * top of the sample list, stacked after groups with lower ids (created
     * earlier). Relative order among members is preserved.
     */
    public void coalesceTracksInGroup(int groupId) {
        if (!sampleGroups.containsKey(groupId)) {
            return;
        }
        List<SampleTrack> members = getTracksInGroup(groupId);
        if (members.isEmpty()) {
            return;
        }
        Set<SampleTrack> moving = Collections.newSetFromMap(new IdentityHashMap<>());
        moving.addAll(members);
        moveSampleTracks(members, insertionIndexAfterEarlierGroups(groupId, moving));
    }

    /**
     * Index to insert {@code moving} before so the block sits after every track
     * that belongs to a group created earlier than {@code groupId}.
     */
    private int insertionIndexAfterEarlierGroups(int groupId, Set<SampleTrack> moving) {
        int insertBefore = 0;
        for (int i = 0; i < sampleTracks.size(); i++) {
            SampleTrack track = sampleTracks.get(i);
            if (moving.contains(track)) {
                continue;
            }
            if (belongsToEarlierGroup(track, groupId)) {
                insertBefore = i + 1;
            } else {
                insertBefore = i;
                break;
            }
        }
        return insertBefore;
    }

    /** True when {@code track} is in any existing group with id &lt; {@code groupId}. */
    private boolean belongsToEarlierGroup(SampleTrack track, int groupId) {
        if (track == null) {
            return false;
        }
        for (int otherId : track.getGroupIds()) {
            if (otherId < groupId && sampleGroups.containsKey(otherId)) {
                return true;
            }
        }
        return false;
    }

    public void clearSampleTracks() {
        for (SampleTrack track : sampleTracks) {
            if (track != null) {
                track.setRegistryIndex(-1);
            }
        }
        sampleTracks.clear();
        sampleList.clear();
        activeSampleFilterQuery = "";
        focusedTracks = null;
        focusedGeneName = null;
        focusedGeneLocus = null;
        bumpGeneFocusRevision();
        clearSampleGroups();
        invalidateDisplayedTrackIndicesCache();
        clearVisibleRange();
        setHoveredTrackIndex(-1);
    }

    public List<String> getSampleList() {
        return sampleList;
    }

    public int getHoverSample() {
        return getHoveredTrackIndex();
    }

    public void setHoverSample(int index) {
        setHoveredTrackIndex(index);
    }

    public IntegerProperty hoverSampleProperty() {
        return hoveredTrackIndexProperty();
    }

    /** Handles sample-track icon actions (close / settings / add / reload) from sidebar or canvas. */
    @FunctionalInterface
    public interface TrackIconActionHandler {
        boolean handle(String iconId, int trackIndex, double screenX, double screenY);
    }

    private TrackIconActionHandler trackIconActionHandler;

    public void setTrackIconActionHandler(TrackIconActionHandler handler) {
        this.trackIconActionHandler = handler;
    }

    public boolean handleTrackIconAction(
        String iconId, int trackIndex, double screenX, double screenY) {
        return trackIconActionHandler != null
            && trackIconActionHandler.handle(iconId, trackIndex, screenX, screenY);
    }

    public int getFirstVisibleSample() {
        return getFirstVisibleTrackSlot();
    }

    public int getLastVisibleSample() {
        return getLastVisibleTrackSlot();
    }

    public int getVisibleSampleCount() {
        return getVisibleTrackSlotCount();
    }

    public double getScrollBarPosition() {
        return getVerticalScrollOffsetPixels();
    }

    public double getTotalSampleContentHeight() {
        return getTotalTrackContentHeightPixels();
    }

    public double getMaxScrollBarPosition(double viewportHeight) {
        return getMaxVerticalScrollOffsetPixels(viewportHeight);
    }

    public double clampScrollBarPosition(double position, double viewportHeight) {
        return clampVerticalScrollOffsetPixels(position, viewportHeight);
    }

    public double getSampleHeight() {
        return getTrackRowHeightPixels();
    }

    public void lockSampleHeight() {
        lockTrackRowHeight();
    }

    public void unlockSampleHeight() {
        unlockTrackRowHeight();
    }

    public boolean isSampleHeightLocked() {
        return isTrackRowHeightLocked();
    }

    public void setVisibleSamples(int first, int last, double viewportHeight) {
        setVisibleTrackRange(first, last, viewportHeight);
    }

    public void setVisibleSamples(int first, int last, double height, double scroll,
                                  double viewportHeight) {
        setVisibleTrackRange(first, last, height, scroll, viewportHeight);
    }

    public void clearVisibleRange() {
        clearVisibleTrackRange();
    }

    public void setScrollOffset(double scroll, double viewportHeight) {
        setVerticalScrollOffsetPixels(scroll, viewportHeight);
    }

    public void clampScrollToViewport(double viewportHeight) {
        clampVerticalScrollOffsetForViewport(viewportHeight);
    }

    public void lockAndKeepSampleHeight(double height) {
        lockAndKeepTrackRowHeight(height);
    }

    public void ensureSampleHeightForViewport(double availableHeight) {
        ensureTrackRowHeightFitsViewport(availableHeight);
    }

    public void showAllTracksResetHeight() {
        showAllTracksAndResetRowHeight();
    }

    public void includeNewTracksAtEndResetHeight() {
        includeNewTracksAtEndAndResetRowHeight();
    }

    public String getActiveSampleFilterQuery() {
        return activeSampleFilterQuery;
    }

    public boolean hasActiveSampleFilterQuery() {
        return !activeSampleFilterQuery.isEmpty();
    }

    public void applyTextSubsetQuery(String query) {
        String normalized = query == null ? "" : query.trim();
        String oldQuery = this.activeSampleFilterQuery;
        this.activeSampleFilterQuery = normalized;
        invalidateDisplayedTrackIndicesCache();

        normalizeVisibleRangeAfterDisplayedTrackCountChange();
        if (!oldQuery.equals(this.activeSampleFilterQuery)) {
            // Same revision the subset banner listens to for gene focus.
            bumpGeneFocusRevision();
            notifyVariantIndexDirty();
            org.baseplayer.project.SessionDocumentSync.writeSampleFilter(
                this.activeSampleFilterQuery, focusedGeneName);
        }
    }

    /**
     * Replace a literal substring in sample track display names.
     * When {@code displayedOnly} is true, only tracks in the current filter/gene
     * subset are renamed (typical after searching for a shared prefix).
     *
     * @return number of tracks renamed
     */
    public int replaceInSampleDisplayNames(String find, String replacement, boolean displayedOnly) {
        if (find == null || find.isEmpty()) {
            return 0;
        }
        String repl = replacement == null ? "" : replacement;
        int renamed = 0;
        if (displayedOnly && hasActiveSubset()) {
            for (int trackIndex : getDisplayedTrackIndices()) {
                if (trackIndex < 0 || trackIndex >= sampleTracks.size()) {
                    continue;
                }
                if (renameTrackDisplaySubstring(sampleTracks.get(trackIndex), find, repl)) {
                    renamed++;
                }
            }
        } else {
            for (SampleTrack track : sampleTracks) {
                if (renameTrackDisplaySubstring(track, find, repl)) {
                    renamed++;
                }
            }
        }
        if (renamed > 0) {
            invalidateDisplayedTrackIndicesCache();
            bumpGeneFocusRevision();
            org.baseplayer.project.ProjectSessionState.get().markDirty();
        }
        return renamed;
    }

    private static boolean renameTrackDisplaySubstring(
        SampleTrack track, String find, String replacement) {
        if (track == null || find == null || find.isEmpty()) {
            return false;
        }
        String name = track.getDisplayName();
        if (name == null || name.isEmpty()) {
            return false;
        }
        String next;
        if (find.indexOf('*') >= 0) {
            Pattern pattern = compileSampleGlobPattern(find, true);
            if (pattern == null) {
                return false;
            }
            Matcher matcher = pattern.matcher(name);
            if (!matcher.find()) {
                return false;
            }
            // Replacement may reference $1, $2… for each '*' capture.
            StringBuffer rewritten = new StringBuffer(name.length());
            try {
                do {
                    matcher.appendReplacement(rewritten, replacement);
                } while (matcher.find());
                matcher.appendTail(rewritten);
            } catch (IllegalArgumentException | IndexOutOfBoundsException e) {
                return false;
            }
            next = rewritten.toString().trim();
        } else {
            // Case-insensitive literal substring replace (same as the text filter).
            String lowerName = name.toLowerCase(Locale.ROOT);
            String lowerFind = find.toLowerCase(Locale.ROOT);
            int idx = lowerName.indexOf(lowerFind);
            if (idx < 0) {
                return false;
            }
            StringBuilder rewritten = new StringBuilder(name.length());
            int from = 0;
            int findLen = find.length();
            while (idx >= 0) {
                rewritten.append(name, from, idx);
                rewritten.append(replacement);
                from = idx + findLen;
                idx = lowerName.indexOf(lowerFind, from);
            }
            rewritten.append(name, from, name.length());
            next = rewritten.toString().trim();
        }
        if (next.isEmpty() || next.equals(name)) {
            return false;
        }
        track.setCustomName(next);
        return true;
    }

    /**
     * Convert a sample-search glob to a regex. {@code *} matches any character
     * sequence. When {@code capturing} is true, each {@code *} becomes
     * {@code (.*)} so replace can use {@code $1}, {@code $2}, …
     */
    private static Pattern compileSampleGlobPattern(String glob, boolean capturing) {
        if (glob == null || glob.isEmpty()) {
            return null;
        }
        StringBuilder regex = new StringBuilder(glob.length() * 2);
        for (int i = 0; i < glob.length(); i++) {
            char c = glob.charAt(i);
            if (c == '*') {
                regex.append(capturing ? "(.*)" : ".*");
            } else if ("\\.[]{}()+-^$|?".indexOf(c) >= 0) {
                regex.append('\\').append(c);
            } else {
                regex.append(c);
            }
        }
        try {
            return Pattern.compile(regex.toString(), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        } catch (PatternSyntaxException e) {
            return null;
        }
    }

    private static boolean textMatchesSampleFilter(String text, String needleLower, Pattern globPattern) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        if (globPattern != null) {
            return globPattern.matcher(text).find();
        }
        return text.toLowerCase(Locale.ROOT).contains(needleLower);
    }

    /**
     * Inclusive-exclusive {@code [start, end)} spans in {@code text} that match the
     * active sample filter query (literal contains or {@code *} glob). Empty when
     * there is no query or no match.
     */
    public List<int[]> findActiveFilterMatchSpans(String text) {
        return findFilterMatchSpans(text, activeSampleFilterQuery);
    }

    /**
     * Inclusive-exclusive {@code [start, end)} spans in {@code text} matching
     * {@code query}. Literal queries highlight every case-insensitive occurrence;
     * globs with {@code *} highlight each regex match.
     */
    public static List<int[]> findFilterMatchSpans(String text, String query) {
        if (text == null || text.isEmpty() || query == null) {
            return List.of();
        }
        String trimmed = query.trim();
        if (trimmed.isEmpty()) {
            return List.of();
        }
        List<int[]> spans = new ArrayList<>();
        if (trimmed.indexOf('*') >= 0) {
            Pattern pattern = compileSampleGlobPattern(trimmed, false);
            if (pattern == null) {
                return List.of();
            }
            Matcher matcher = pattern.matcher(text);
            while (matcher.find()) {
                if (matcher.end() > matcher.start()) {
                    spans.add(new int[] { matcher.start(), matcher.end() });
                }
            }
            return spans;
        }
        String lowerText = text.toLowerCase(Locale.ROOT);
        String needle = trimmed.toLowerCase(Locale.ROOT);
        int from = 0;
        while (from < lowerText.length()) {
            int idx = lowerText.indexOf(needle, from);
            if (idx < 0) {
                break;
            }
            spans.add(new int[] { idx, idx + needle.length() });
            from = idx + Math.max(1, needle.length());
        }
        return spans;
    }

    public boolean hasFocusedTracks() {
        return focusedTracks != null;
    }

    /** Tracks currently included by gene focus (empty if none). */
    public List<SampleTrack> getFocusedTracks() {
        if (focusedTracks == null || focusedTracks.isEmpty()) {
            return List.of();
        }
        return List.copyOf(focusedTracks);
    }

    public String getFocusedGeneName() {
        return focusedGeneName;
    }

    /** Genomic locus for the current gene focus, if resolvable. */
    public GeneLocation getFocusedGeneLocus() {
        return focusedGeneLocus;
    }

    /**
     * True when a named gene (not a position click / cluster) currently restricts
     * the sample list. False when focus includes every sample — nothing is filtered.
     */
    public boolean hasGeneFocusBanner() {
        return hasRestrictingFocusedTracks()
            && focusedGeneName != null
            && !focusedGeneName.isBlank()
            && !focusedGeneName.startsWith("Position:")
            && !isClusterFocusName(focusedGeneName);
    }

    /** True when focus came from a comparison-cluster click on the aggregate band. */
    public boolean hasClusterFocusBanner() {
        return hasRestrictingFocusedTracks() && isClusterFocusName(focusedGeneName);
    }

    /** Gene or cluster focus card should be shown. */
    public boolean hasNamedFocusBanner() {
        return hasGeneFocusBanner() || hasClusterFocusBanner();
    }

    public static boolean isClusterFocusName(String name) {
        return name != null && name.startsWith(CLUSTER_FOCUS_PREFIX);
    }

    /** Detail after {@link #CLUSTER_FOCUS_PREFIX}, or the full name if not a cluster focus. */
    public static String clusterFocusDetail(String name) {
        if (!isClusterFocusName(name)) {
            return name == null ? "" : name;
        }
        return name.substring(CLUSTER_FOCUS_PREFIX.length()).trim();
    }

    /**
     * Restrict displayed samples to cluster contributors and show the cluster-focus banner.
     */
    public void applyClusterSubset(List<SampleTrack> tracks, String detail) {
        String label = detail == null || detail.isBlank()
            ? CLUSTER_FOCUS_PREFIX + "cluster"
            : (isClusterFocusName(detail) ? detail : CLUSTER_FOCUS_PREFIX + detail.trim());
        applyGeneSubset(tracks, label);
    }

    /** Focus set that actually hides at least one sample. */
    public boolean hasRestrictingFocusedTracks() {
        return focusedTracks != null
            && !focusedTracks.isEmpty()
            && !geneFocusIncludesAllSampleTracks(focusedTracks);
    }

    /** True when {@code focus} contains every non-null sample track (no filtering). */
    private boolean geneFocusIncludesAllSampleTracks(Set<SampleTrack> focus) {
        if (focus == null || sampleTracks.isEmpty()) {
            return false;
        }
        int total = 0;
        for (SampleTrack track : sampleTracks) {
            if (track == null) {
                continue;
            }
            total++;
            if (!focus.contains(track)) {
                return false;
            }
        }
        return total > 0;
    }

    public IntegerProperty geneFocusRevisionProperty() {
        return geneFocusRevision;
    }

    private void bumpGeneFocusRevision() {
        geneFocusRevision.set(geneFocusRevision.get() + 1);
    }

    /** Suggested group name: focused gene if any, otherwise {@code Group N} for the next id. */
    public String suggestNextGroupName() {
        if (focusedGeneName != null && !focusedGeneName.isBlank()) {
            return focusedGeneName.trim();
        }
        return "Group " + nextSampleGroupId;
    }

    public void applyGeneSubset(List<SampleTrack> tracks, String featureName) {
        boolean hadFocusedTracks = focusedTracks != null;
        String oldFeatureName = focusedGeneName;

        if (tracks == null || tracks.isEmpty()) {
            focusedTracks = null;
            focusedGeneName = null;
            focusedGeneLocus = null;
        } else {
            focusedTracks = new LinkedHashSet<>();
            for (SampleTrack track : tracks) {
                if (track != null) {
                    focusedTracks.add(track);
                }
            }
            if (focusedTracks.isEmpty()) {
                focusedTracks = null;
                focusedGeneName = null;
                focusedGeneLocus = null;
            } else if (geneFocusIncludesAllSampleTracks(focusedTracks)) {
                // Every sample has the feature — focus would filter nothing; drop it.
                focusedTracks = null;
                focusedGeneName = null;
                focusedGeneLocus = null;
            } else {
                focusedGeneName = featureName;
                focusedGeneLocus = resolveGeneLocus(featureName);
            }
        }

        invalidateDisplayedTrackIndicesCache();
        normalizeVisibleRangeAfterDisplayedTrackCountChange();
        bumpGeneFocusRevision();
        notifyVariantIndexDirty();
        boolean changed = (hadFocusedTracks != (focusedTracks != null))
            || (oldFeatureName == null ? focusedGeneName != null : !oldFeatureName.equals(focusedGeneName));
        if (changed) {
            org.baseplayer.project.SessionDocumentSync.writeSampleFilter(
                activeSampleFilterQuery, focusedGeneName);
        }
    }

    private static GeneLocation resolveGeneLocus(String featureName) {
        if (featureName == null || featureName.isBlank() || featureName.startsWith("Position:")) {
            return null;
        }
        return AnnotationData.getGeneLocation(featureName);
    }

    public boolean hasActiveSubset() {
        return hasActiveSampleFilterQuery() || hasRestrictingFocusedTracks();
    }

    public boolean hasActiveSubsetSource(SubsetSource source) {
        return switch (source) {
            case TEXT_FILTER -> hasActiveSampleFilterQuery();
            case GENE_FOCUS -> hasRestrictingFocusedTracks();
        };
    }

    public void clearSubsetSource(SubsetSource source) {
        switch (source) {
            case TEXT_FILTER -> applyTextSubsetQuery("");
            case GENE_FOCUS -> applyGeneSubset(null, null);
        }
    }

    public void clearAllSubsetSources() {
        boolean changed = false;

        if (!activeSampleFilterQuery.isEmpty()) {
            activeSampleFilterQuery = "";
            changed = true;
        }
        if (focusedTracks != null || focusedGeneName != null) {
            focusedTracks = null;
            focusedGeneName = null;
            focusedGeneLocus = null;
            changed = true;
        }

        invalidateDisplayedTrackIndicesCache();
        normalizeVisibleRangeAfterDisplayedTrackCountChange();
        if (changed) {
            bumpGeneFocusRevision();
            notifyVariantIndexDirty();
        }
    }

    public List<Integer> getDisplayedTrackIndices() {
        // Do not use List.copyOf on the live cache: concurrent clear/rebuild can
        // surface null slots (NPE) or structural changes (CME).
        return copyNonNullIntegers(getDisplayedTrackIndicesCached());
    }

    @Override
    public int getDisplayedTrackCount() {
        return getDisplayedTrackIndicesCached().size();
    }

    /** Sample tracks currently shown under text filter and/or gene focus. */
    public List<SampleTrack> getDisplayedTracks() {
        List<Integer> indices = getDisplayedTrackIndicesCached();
        if (indices.isEmpty()) {
            return List.of();
        }
        List<SampleTrack> tracks = new ArrayList<>(indices.size());
        for (int index : indices) {
            if (index >= 0 && index < sampleTracks.size()) {
                SampleTrack track = sampleTracks.get(index);
                if (track != null) {
                    tracks.add(track);
                }
            }
        }
        return tracks;
    }

    public List<VisibleTrackSlot> getVisibleTrackSlotsForChecks() {
        if (sampleTracks.isEmpty()) {
            return List.of();
        }

        boolean subsetActive = hasActiveSubset();
        List<Integer> displayed = subsetActive ? getDisplayedTrackIndicesCached() : null;
        int slotCount = subsetActive ? displayed.size() : sampleTracks.size();
        if (slotCount <= 0) {
            return List.of();
        }

        List<Integer> indices = new ArrayList<>(slotCount);
        if (subsetActive) {
            indices.addAll(displayed);
        } else {
            for (int i = 0; i < sampleTracks.size(); i++) {
                indices.add(i);
            }
        }
        return buildVisibleTrackSlotList(indices);
    }

    public List<Integer> getVisibleTrackIndicesForChecks() {
        List<VisibleTrackSlot> visibleSlots = getVisibleTrackSlotsForChecks();
        List<Integer> indices = new ArrayList<>(visibleSlots.size());
        for (VisibleTrackSlot slot : visibleSlots) {
            indices.add(slot.backingTrackIndex());
        }
        return indices;
    }

    public int getDisplayedSlotForTrackIndex(int trackIndex) {
        if (trackIndex < 0) {
            return -1;
        }
        List<Integer> displayed = getDisplayedTrackIndicesCached();
        for (int slot = 0; slot < displayed.size(); slot++) {
            if (displayed.get(slot) == trackIndex) {
                return slot;
            }
        }
        return -1;
    }

    private List<Integer> getDisplayedTrackIndicesCached() {
        if (!displayedTrackIndicesDirty) {
            return cachedDisplayedTrackIndices;
        }

        cachedDisplayedTrackIndices.clear();
        if (sampleTracks.isEmpty()) {
            displayedTrackIndicesDirty = false;
            return cachedDisplayedTrackIndices;
        }

        String query = activeSampleFilterQuery == null ? "" : activeSampleFilterQuery.trim();
        if (query.isEmpty()) {
            for (int i = 0; i < sampleTracks.size(); i++) {
                if (isTrackIncludedInProject(sampleTracks.get(i))) {
                    cachedDisplayedTrackIndices.add(i);
                }
            }
        } else {
            String needle = query.toLowerCase(Locale.ROOT);
            Pattern globPattern = query.indexOf('*') >= 0
                ? compileSampleGlobPattern(query, false)
                : null;
            for (int i = 0; i < sampleTracks.size(); i++) {
                SampleTrack track = sampleTracks.get(i);
                if (isTrackIncludedInProject(track)
                    && matchesSampleFilter(track, needle, globPattern)) {
                    cachedDisplayedTrackIndices.add(i);
                }
            }
        }

        if (focusedTracks != null) {
            cachedDisplayedTrackIndices.removeIf(index -> !focusedTracks.contains(sampleTracks.get(index)));
        }

        displayedTrackIndicesDirty = false;
        return cachedDisplayedTrackIndices;
    }

    private void invalidateDisplayedTrackIndicesCache() {
        displayedTrackIndicesDirty = true;
    }

    private boolean matchesSampleFilter(SampleTrack track, String needle, Pattern globPattern) {
        if (textMatchesSampleFilter(track.getDisplayName(), needle, globPattern)) {
            return true;
        }
        if (textMatchesSampleFilter(track.getName(), needle, globPattern)) {
            return true;
        }
        for (Sample sample : track.getSamples()) {
            if (textMatchesSampleFilter(sample.getName(), needle, globPattern)) {
                return true;
            }
        }
        for (SampleGroup group : getGroupsForTrack(track)) {
            if (textMatchesSampleFilter(group.getName(), needle, globPattern)) {
                return true;
            }
        }
        return false;
    }

    public double getMasterTrackHeight() {
        return getMasterBandHeightPixels();
    }

    public DoubleProperty masterTrackHeightProperty() {
        return masterBandHeightProperty();
    }

    public void setMasterTrackHeight(double height) {
        setMasterBandHeightPixels(height);
    }

    public double getSampleFilterStripHeightPixels() {
        return sampleFilterStripHeightPixels.get();
    }

    public DoubleProperty sampleFilterStripHeightProperty() {
        return sampleFilterStripHeightPixels;
    }

    public void setSampleFilterStripHeightPixels(double heightPixels) {
        sampleFilterStripHeightPixels.set(Math.max(0, heightPixels));
    }

    /**
     * Aggregate canvas height: master band (title / visible-samples slider) plus
     * the filter-samples strip so density paints beside both.
     */
    public double getAggregateBandHeightPixels() {
        return getMasterTrackHeight() + getSampleFilterStripHeightPixels();
    }

    public DoubleBinding aggregateBandHeightProperty() {
        return masterBandHeightProperty().add(sampleFilterStripHeightPixels);
    }

    private void invalidateSampleTrackVariantIndexes() {
        DrawStackManager stackManager = ServiceRegistry.getInstance().getDrawStackManager();
        for (DrawStack stack : stackManager.getStacks()) {
            if (stack.sampleTrackCanvas != null) {
                stack.sampleTrackCanvas.invalidateVariantIndex();
            }
        }
    }

    private void notifyVariantIndexDirty() {
        invalidateSampleTrackVariantIndexes();
        // Density bins are keyed by displayed-sample subset; gene focus / text
        // filter / track-list changes must recompute or the aggregate band keeps
        // the old heights. Visible-range scrolling must not call this.
        DrawStackManager stackManager = ServiceRegistry.getInstance().getDrawStackManager();
        for (DrawStack stack : stackManager.getStacks()) {
            if (stack.sampleAggregateCanvas != null) {
                stack.sampleAggregateCanvas.forceCalculateDensity();
            }
        }
    }

    public void repackBamReadsForStack(DrawStack stack) {
        for (SampleTrack track : sampleTracks) {
            for (Sample sample : track.getSamples()) {
                if (sample.getBamFile() != null) {
                    sample.getBamFile().repackReads(stack);
                }
            }
        }
    }

    // ── Sample groups + fixed tags (sidebar; independent of text/gene subsets) ──

    /** How directory segments map to lineage group names. */
    public enum DirectorySegmentMode {
        /** Immediate parent folder of the sample file. */
        PARENT_FOLDER,
        /**
         * Strip {@code commonBasePath} and use the first remaining path segment
         * (“root” under that base).
         */
        FIRST_UNDER_BASE
    }

    public IntegerProperty sampleGroupsRevisionProperty() {
        return sampleGroupsRevision;
    }

    private void bumpSampleGroupsRevision() {
        // Text filter also matches group names, so membership/rename must refresh
        // the displayed-track subset (not only sidebar chrome).
        invalidateDisplayedTrackIndicesCache();
        // Property listeners (sidebar draw, toolbar) must run on the FX thread.
        // Project restore bumps this from a background ThreadRunner job.
        Runnable bump = () -> {
            sampleGroupsRevision.set(sampleGroupsRevision.get() + 1);
            if (!ProjectSessionState.get().isSuppressingDirty()) {
                org.baseplayer.project.SessionDocumentSync.writeSampleGroupsFromRegistry();
            }
        };
        if (Platform.isFxApplicationThread()) {
            bump.run();
        } else {
            Platform.runLater(bump);
        }
    }

    /** Drop all group definitions and clear membership on every track. */
    public void clearSampleGroups() {
        if (sampleGroups.isEmpty() && nextSampleGroupId == 1) {
            for (SampleTrack track : sampleTracks) {
                if (track != null && track.hasGroup()) {
                    track.clearGroup();
                }
            }
            return;
        }
        for (SampleTrack track : sampleTracks) {
            if (track != null) {
                track.clearGroup();
            }
        }
        sampleGroups.clear();
        nextSampleGroupId = 1;
        bumpSampleGroupsRevision();
    }

    /**
     * Replace group definitions from a project snapshot (preserves ids).
     * Does not assign track membership — callers set {@link SampleTrack#addGroupId} after.
     */
    public void replaceSampleGroups(List<SampleGroup> groups) {
        sampleGroups.clear();
        int maxId = 0;
        if (groups != null) {
            for (SampleGroup group : groups) {
                if (group == null || group.getId() < 0) {
                    continue;
                }
                sampleGroups.put(group.getId(), group);
                maxId = Math.max(maxId, group.getId());
            }
        }
        nextSampleGroupId = maxId + 1;
        bumpSampleGroupsRevision();
    }

    public List<SampleGroup> getSampleGroups() {
        return List.copyOf(sampleGroups.values());
    }

    /** Groups currently included in the project (drawing + analysis). */
    public List<SampleGroup> getIncludedSampleGroups() {
        List<SampleGroup> out = new ArrayList<>();
        for (SampleGroup group : sampleGroups.values()) {
            if (group != null && group.isIncludedInProject()) {
                out.add(group);
            }
        }
        return out;
    }

    public SampleGroup getSampleGroup(int groupId) {
        return sampleGroups.get(groupId);
    }

    public boolean isGroupIncludedInProject(int groupId) {
        SampleGroup group = sampleGroups.get(groupId);
        return group != null && group.isIncludedInProject();
    }

    /**
     * Track-level exclude wins first. Otherwise ungrouped tracks stay in the
     * project; grouped tracks stay if they belong to at least one included group.
     */
    public boolean isTrackIncludedInProject(SampleTrack track) {
        if (track == null || !track.isIncludedInProject()) {
            return false;
        }
        if (!track.hasGroup()) {
            return true;
        }
        for (int groupId : track.getGroupIds()) {
            if (isGroupIncludedInProject(groupId)) {
                return true;
            }
        }
        return false;
    }

    public void setTrackIncludedInProject(SampleTrack track, boolean included) {
        if (track == null || track.isIncludedInProject() == included) {
            return;
        }
        track.setIncludedInProject(included);
        ProjectSessionState.get().markDirty();
        onGroupInclusionChanged();
    }

    public void setTracksIncludedInProject(Iterable<SampleTrack> tracks, boolean included) {
        if (tracks == null) {
            return;
        }
        boolean changed = false;
        for (SampleTrack track : tracks) {
            if (track == null || track.isIncludedInProject() == included) {
                continue;
            }
            track.setIncludedInProject(included);
            changed = true;
        }
        if (!changed) {
            return;
        }
        ProjectSessionState.get().markDirty();
        onGroupInclusionChanged();
    }

    /** Ordered union of numeric metadata field names across all tracks. */
    public List<String> getMetadataFieldNames() {
        LinkedHashSet<String> names = new LinkedHashSet<>();
        for (SampleTrack track : sampleTracks) {
            if (track == null) {
                continue;
            }
            names.addAll(track.getMetadata().keySet());
        }
        return new ArrayList<>(names);
    }

    /**
     * Set or clear a numeric metadata field on one track.
     *
     * @param value {@code null} removes the field
     */
    public void setTrackMetadata(SampleTrack track, String field, Double value) {
        if (track == null || field == null || field.isBlank()) {
            return;
        }
        Double previous = track.getMetadataValue(field);
        if (value == null) {
            if (previous == null) {
                return;
            }
            track.setMetadataValue(field, null);
        } else if (previous != null && previous.doubleValue() == value.doubleValue()) {
            return;
        } else {
            track.setMetadataValue(field, value);
        }
        ProjectSessionState.get().markDirty();
        bumpSampleGroupsRevision();
    }

    /** Notify listeners that metadata columns may have changed (e.g. Add field). */
    public void notifyMetadataColumnsChanged() {
        bumpSampleGroupsRevision();
    }

    /**
     * Merge numeric fields onto a track (overwrite keys present in {@code values}).
     *
     * @return true if any value changed
     */
    public boolean mergeTrackMetadata(SampleTrack track, Map<String, Double> values) {
        if (track == null || values == null || values.isEmpty()) {
            return false;
        }
        boolean changed = false;
        for (Map.Entry<String, Double> entry : values.entrySet()) {
            if (entry.getKey() == null || entry.getKey().isBlank() || entry.getValue() == null) {
                continue;
            }
            String key = entry.getKey().trim();
            Double previous = track.getMetadataValue(key);
            if (previous != null && previous.doubleValue() == entry.getValue().doubleValue()) {
                continue;
            }
            track.setMetadataValue(key, entry.getValue());
            changed = true;
        }
        if (changed) {
            ProjectSessionState.get().markDirty();
            bumpSampleGroupsRevision();
        }
        return changed;
    }

    /** Sample tracks currently included in the project (drawing + analysis). */
    public List<SampleTrack> getIncludedSampleTracks() {
        List<SampleTrack> out = new ArrayList<>();
        for (SampleTrack track : sampleTracks) {
            if (isTrackIncludedInProject(track)) {
                out.add(track);
            }
        }
        return out;
    }

    public void setGroupIncludedInProject(int groupId, boolean included) {
        SampleGroup group = sampleGroups.get(groupId);
        if (group == null || group.isIncludedInProject() == included) {
            return;
        }
        group.setIncludedInProject(included);
        ProjectSessionState.get().markDirty();
        onGroupInclusionChanged();
    }

    public void setAllGroupsIncludedInProject(boolean included) {
        boolean changed = false;
        for (SampleGroup group : sampleGroups.values()) {
            if (group == null || group.isIncludedInProject() == included) {
                continue;
            }
            group.setIncludedInProject(included);
            changed = true;
        }
        if (!changed) {
            return;
        }
        ProjectSessionState.get().markDirty();
        onGroupInclusionChanged();
    }

    private void onGroupInclusionChanged() {
        invalidateDisplayedTrackIndicesCache();
        normalizeVisibleRangeAfterDisplayedTrackCountChange();
        bumpGeneFocusRevision();
        notifyVariantIndexDirty();
        bumpSampleGroupsRevision();
    }

    public SampleGroup getGroupForTrack(SampleTrack track) {
        if (track == null || !track.hasGroup()) {
            return null;
        }
        // Prefer an included group for sidebar accent when multi-assigned.
        for (int groupId : track.getGroupIds()) {
            SampleGroup group = sampleGroups.get(groupId);
            if (group != null && group.isIncludedInProject()) {
                return group;
            }
        }
        return sampleGroups.get(track.getGroupId());
    }

    /** All groups this track belongs to, in sidebar bar order. */
    public List<SampleGroup> getGroupsForTrack(SampleTrack track) {
        if (track == null || !track.hasGroup()) {
            return List.of();
        }
        List<SampleGroup> groups = new ArrayList<>();
        for (int groupId : track.getGroupIds()) {
            SampleGroup group = sampleGroups.get(groupId);
            if (group != null) {
                groups.add(group);
            }
        }
        return groups;
    }

    public Color getSidebarColorForTrack(SampleTrack track) {
        SampleGroup group = getGroupForTrack(track);
        return group != null ? group.getColor() : null;
    }

    /** Flat group accent colors in membership order (no subgroup nesting). */
    public List<Color> getSidebarColorsForTrack(SampleTrack track) {
        List<SampleGroup> groups = getGroupsForTrack(track);
        if (groups.isEmpty()) {
            return List.of();
        }
        List<Color> colors = new ArrayList<>(groups.size());
        for (SampleGroup group : groups) {
            if (group != null && group.getColor() != null) {
                colors.add(group.getColor());
            }
        }
        return colors;
    }

    /** True when any named group exists or any track has a fixed tag. */
    public boolean hasGroupsOrTags() {
        if (!sampleGroups.isEmpty()) {
            return true;
        }
        // sampleTracks is mutated during load/clear while revision listeners run.
        // Index walk + retries; avoid List.copyOf (CME / null-hostile).
        for (SampleTrack track : snapshotSampleTracks()) {
            if (track.hasAnyTag()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Best-effort snapshot of {@link #sampleTracks} safe against concurrent mutation.
     * Index walk + retries — never iterate the live {@link ObservableList} (CME during
     * project restore / batch VCF load while the FX thread redraws).
     */
    public List<SampleTrack> snapshotSampleTracks() {
        for (int attempt = 0; attempt < 5; attempt++) {
            try {
                int n = sampleTracks.size();
                ArrayList<SampleTrack> out = new ArrayList<>(Math.max(0, n));
                for (int i = 0; i < n; i++) {
                    if (i >= sampleTracks.size()) {
                        break;
                    }
                    SampleTrack track = sampleTracks.get(i);
                    if (track != null) {
                        out.add(track);
                    }
                }
                return out;
            } catch (RuntimeException ignored) {
                // IndexOutOfBounds / CME-like races while list shrinks; retry.
            }
        }
        return List.of();
    }

    private static List<Integer> copyNonNullIntegers(List<Integer> live) {
        if (live == null || live.isEmpty()) {
            return List.of();
        }
        for (int attempt = 0; attempt < 5; attempt++) {
            try {
                int n = live.size();
                ArrayList<Integer> out = new ArrayList<>(Math.max(0, n));
                for (int i = 0; i < n; i++) {
                    if (i >= live.size()) {
                        break;
                    }
                    Integer value = live.get(i);
                    if (value != null) {
                        out.add(value);
                    }
                }
                return out;
            } catch (RuntimeException ignored) {
                // Concurrent clear/rebuild of the displayed-index cache.
            }
        }
        return List.of();
    }

    public void setTrackTags(SampleTrack track, Set<SampleTag> tags) {
        if (track == null) {
            return;
        }
        Set<SampleTag> before = track.getTags();
        track.setTags(tags);
        boolean changed = !before.equals(track.getTags());
        if (track.hasTag(SampleTag.PARENTAL)) {
            changed |= tagGroupMatesAsChild(track);
        }
        if (changed) {
            ProjectSessionState.get().markDirty();
            bumpSampleGroupsRevision();
        }
    }

    public void toggleTrackTag(SampleTrack track, SampleTag tag) {
        if (track == null || tag == null) {
            return;
        }
        track.toggleTag(tag);
        if (tag == SampleTag.PARENTAL && track.hasTag(SampleTag.PARENTAL)) {
            tagGroupMatesAsChild(track);
        }
        ProjectSessionState.get().markDirty();
        bumpSampleGroupsRevision();
    }

    public void setTracksTags(List<SampleTrack> tracks, Set<SampleTag> tags) {
        if (tracks == null || tracks.isEmpty()) {
            return;
        }
        boolean changed = false;
        for (SampleTrack track : tracks) {
            if (track == null) {
                continue;
            }
            Set<SampleTag> before = track.getTags();
            track.setTags(tags);
            if (!before.equals(track.getTags())) {
                changed = true;
            }
            if (track.hasTag(SampleTag.PARENTAL)) {
                changed |= tagGroupMatesAsChild(track);
            }
        }
        if (changed) {
            ProjectSessionState.get().markDirty();
            bumpSampleGroupsRevision();
        }
    }

    public void addTagToTracks(List<SampleTrack> tracks, SampleTag tag) {
        if (tracks == null || tag == null) {
            return;
        }
        boolean changed = false;
        for (SampleTrack track : tracks) {
            if (track != null && !track.hasTag(tag)) {
                track.addTag(tag);
                changed = true;
            }
        }
        if (tag == SampleTag.PARENTAL) {
            for (SampleTrack track : tracks) {
                if (track != null && track.hasTag(SampleTag.PARENTAL)) {
                    changed |= tagGroupMatesAsChild(track);
                }
            }
        }
        if (changed) {
            ProjectSessionState.get().markDirty();
            bumpSampleGroupsRevision();
        }
    }

    /**
     * Allele-CN calling convenience: when a track is tagged Parental, other members of its
     * sample groups that are not Parental/Marker get Child.
     *
     * @return true if any tag was added
     */
    private boolean tagGroupMatesAsChild(SampleTrack parentalTrack) {
        if (parentalTrack == null || !parentalTrack.hasTag(SampleTag.PARENTAL)
            || !parentalTrack.hasGroup()) {
            return false;
        }
        boolean changed = false;
        for (int groupId : parentalTrack.getGroupIds()) {
            for (SampleTrack other : getTracksInGroup(groupId)) {
                if (other == null || other == parentalTrack) {
                    continue;
                }
                if (other.hasTag(SampleTag.PARENTAL) || other.hasTag(SampleTag.MARKER)) {
                    continue;
                }
                if (!other.hasTag(SampleTag.CHILD)) {
                    other.addTag(SampleTag.CHILD);
                    changed = true;
                }
            }
        }
        return changed;
    }

    public void clearTagsFromTracks(List<SampleTrack> tracks) {
        if (tracks == null || tracks.isEmpty()) {
            return;
        }
        boolean changed = false;
        for (SampleTrack track : tracks) {
            if (track != null && track.hasAnyTag()) {
                track.clearTags();
                changed = true;
            }
        }
        if (changed) {
            ProjectSessionState.get().markDirty();
            bumpSampleGroupsRevision();
        }
    }

    public int countTracksInGroup(int groupId) {
        int count = 0;
        for (SampleTrack track : sampleTracks) {
            if (track.isInGroup(groupId)) {
                count++;
            }
        }
        return count;
    }

    public SampleGroup createSampleGroup(String name, Color color) {
        int id = nextSampleGroupId++;
        Color resolved = color != null
            ? color
            : DrawColors.SAMPLE_GROUP_COLORS[(id - 1) % DrawColors.SAMPLE_GROUP_COLORS.length];
        String resolvedName = (name == null || name.isBlank()) ? ("Group " + id) : name.trim();
        SampleGroup group = new SampleGroup(id, resolvedName, resolved);
        sampleGroups.put(id, group);
        ProjectSessionState.get().markDirty();
        bumpSampleGroupsRevision();
        return group;
    }

    public SampleGroup createSampleGroup(String name) {
        return createSampleGroup(name, null);
    }

    /** Add tracks to a group without removing existing memberships. */
    public void assignTracksToGroup(List<SampleTrack> tracks, int groupId) {
        if (tracks == null || !sampleGroups.containsKey(groupId)) {
            return;
        }
        boolean changed = false;
        for (SampleTrack track : tracks) {
            if (track == null || track.isInGroup(groupId)) {
                continue;
            }
            track.addGroupId(groupId);
            changed = true;
        }
        if (changed) {
            coalesceTracksInGroup(groupId);
            ProjectSessionState.get().markDirty();
            bumpSampleGroupsRevision();
        }
    }

    /**
     * Replace each track's group membership with exactly {@code groupId}
     * (one solid sidebar accent). Used when opening directories into groups.
     */
    public void setTracksExclusiveGroup(List<SampleTrack> tracks, int groupId) {
        if (tracks == null || !sampleGroups.containsKey(groupId)) {
            return;
        }
        boolean changed = false;
        for (SampleTrack track : tracks) {
            if (track == null) {
                continue;
            }
            List<Integer> current = track.getGroupIds();
            if (current.size() == 1 && current.get(0) == groupId) {
                continue;
            }
            track.setGroupId(groupId);
            changed = true;
        }
        if (changed) {
            coalesceTracksInGroup(groupId);
            ProjectSessionState.get().markDirty();
            bumpSampleGroupsRevision();
        }
    }

    public void assignTrackToGroup(SampleTrack track, int groupId) {
        if (track == null) {
            return;
        }
        if (groupId < 0) {
            clearTrackGroup(track);
            return;
        }
        if (!sampleGroups.containsKey(groupId) || track.isInGroup(groupId)) {
            return;
        }
        track.addGroupId(groupId);
        coalesceTracksInGroup(groupId);
        ProjectSessionState.get().markDirty();
        bumpSampleGroupsRevision();
    }

    public SampleGroup createGroupForTracks(List<SampleTrack> tracks, String name, Color color) {
        if (tracks == null || tracks.isEmpty()) {
            return null;
        }
        SampleGroup group = createSampleGroup(name, color);
        assignTracksToGroup(tracks, group.getId());
        return group;
    }

    /** Remove a track from one group; prune the group if emptied. */
    public void removeTrackFromGroup(SampleTrack track, int groupId) {
        if (track == null || !track.isInGroup(groupId)) {
            return;
        }
        track.removeGroupId(groupId);
        pruneEmptyGroup(groupId);
        ProjectSessionState.get().markDirty();
        bumpSampleGroupsRevision();
    }

    public void clearTrackGroup(SampleTrack track) {
        if (track == null || !track.hasGroup()) {
            return;
        }
        Set<Integer> previous = new LinkedHashSet<>(track.getGroupIds());
        track.clearGroup();
        for (int groupId : previous) {
            pruneEmptyGroup(groupId);
        }
        ProjectSessionState.get().markDirty();
        bumpSampleGroupsRevision();
    }

    /** Remove several tracks from all groups they belong to; delete emptied groups. */
    public void clearTracksFromGroups(List<SampleTrack> tracks) {
        if (tracks == null || tracks.isEmpty()) {
            return;
        }
        Set<Integer> touchedGroups = new LinkedHashSet<>();
        for (SampleTrack track : tracks) {
            if (track != null && track.hasGroup()) {
                touchedGroups.addAll(track.getGroupIds());
                track.clearGroup();
            }
        }
        for (int groupId : touchedGroups) {
            pruneEmptyGroup(groupId);
        }
        if (!touchedGroups.isEmpty()) {
            ProjectSessionState.get().markDirty();
            bumpSampleGroupsRevision();
        }
    }

    public void setGroupColor(int groupId, Color color) {
        SampleGroup group = sampleGroups.get(groupId);
        if (group != null && color != null) {
            group.setColor(color);
            ProjectSessionState.get().markDirty();
            bumpSampleGroupsRevision();
        }
    }

    public void removeSampleGroup(int groupId) {
        if (!sampleGroups.containsKey(groupId)) {
            return;
        }
        for (SampleTrack track : sampleTracks) {
            if (track.isInGroup(groupId)) {
                track.removeGroupId(groupId);
            }
        }
        sampleGroups.remove(groupId);
        ProjectSessionState.get().markDirty();
        bumpSampleGroupsRevision();
    }

    /** Drop a group definition when it no longer has any member tracks. */
    private void pruneEmptyGroup(int groupId) {
        if (!sampleGroups.containsKey(groupId)) {
            return;
        }
        if (countTracksInGroup(groupId) == 0) {
            sampleGroups.remove(groupId);
        }
    }

    public SampleGroup findSampleGroupByName(String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        String key = name.trim();
        for (SampleGroup group : sampleGroups.values()) {
            if (group != null && key.equals(group.getName())) {
                return group;
            }
        }
        return null;
    }

    public List<SampleTrack> getTracksInGroup(int groupId) {
        List<SampleTrack> tracks = new ArrayList<>();
        for (SampleTrack track : sampleTracks) {
            if (track != null && track.isInGroup(groupId)) {
                tracks.add(track);
            }
        }
        return tracks;
    }

    /** Primary file path for a track (first sample with a path). */
    public static Path primaryPathOf(SampleTrack track) {
        if (track == null) {
            return null;
        }
        for (Sample sample : track.getSamples()) {
            if (sample != null && sample.getPath() != null) {
                return sample.getPath();
            }
        }
        return null;
    }

    /**
     * Directory segment used as lineage group name for {@code track}.
     *
     * @param commonBasePath only used with {@link DirectorySegmentMode#FIRST_UNDER_BASE}
     */
    public static String directorySegmentFor(
        SampleTrack track, DirectorySegmentMode mode, Path commonBasePath) {
        Path path = primaryPathOf(track);
        if (path == null) {
            return null;
        }
        DirectorySegmentMode resolved = mode != null ? mode : DirectorySegmentMode.PARENT_FOLDER;
        if (resolved == DirectorySegmentMode.FIRST_UNDER_BASE && commonBasePath != null) {
            try {
                Path absolute = path.toAbsolutePath().normalize();
                Path base = commonBasePath.toAbsolutePath().normalize();
                if (absolute.startsWith(base)) {
                    Path relative = base.relativize(absolute);
                    if (relative.getNameCount() >= 1) {
                        Path first = relative.getName(0);
                        String name = first != null ? first.toString() : "";
                        return name.isBlank() ? null : name;
                    }
                }
            } catch (Exception ignored) {
                // fall through to parent folder
            }
        }
        Path parent = path.getParent();
        if (parent == null) {
            return null;
        }
        Path fileName = parent.getFileName();
        if (fileName == null) {
            return null;
        }
        String name = fileName.toString();
        return name.isBlank() ? null : name;
    }

    /** Preview of directory → group names and member counts (does not mutate). */
    public Map<String, List<SampleTrack>> previewGroupsFromDirectory(
        DirectorySegmentMode mode, Path commonBasePath) {
        Map<String, List<SampleTrack>> bySegment = new LinkedHashMap<>();
        for (SampleTrack track : sampleTracks) {
            if (track == null) {
                continue;
            }
            String segment = directorySegmentFor(track, mode, commonBasePath);
            if (segment == null || segment.isBlank()) {
                continue;
            }
            bySegment.computeIfAbsent(segment, key -> new ArrayList<>()).add(track);
        }
        return bySegment;
    }

    /**
     * Result of applying a sample→group text mapping.
     *
     * @param groupsCreated   new groups created by name
     * @param groupsUpdated   existing groups that received members
     * @param tracksAssigned  tracks that gained/changed membership
     * @param unmatchedSamples sample names from the file with no loaded track match
     */
    public record GroupMappingApplyResult(
        int groupsCreated,
        int groupsUpdated,
        int tracksAssigned,
        List<String> unmatchedSamples) {}

    /**
     * Create/reuse groups by name and assign matching tracks from
     * {@code [sampleName, groupName]} rows (file order).
     *
     * <p>A sample may appear under several groups in the file; membership for each
     * matched track becomes exactly the set of groups listed for it (multi-group).
     * Groups are coalesced to the top stack in file order.
     */
    public GroupMappingApplyResult applyGroupsFromMapping(List<String[]> sampleGroupPairs) {
        List<String> unmatched = new ArrayList<>();
        Map<String, List<SampleTrack>> byGroup =
            org.baseplayer.io.SampleGroupMappingImporter.resolveMapping(
                this, sampleGroupPairs, unmatched);
        if (byGroup.isEmpty()) {
            return new GroupMappingApplyResult(0, 0, 0, List.copyOf(unmatched));
        }

        int groupsCreated = 0;
        int groupsUpdated = 0;
        int tracksAssigned = 0;
        boolean changed = false;

        // Track → desired group ids (LinkedHashSet preserves first-seen group order).
        Map<SampleTrack, LinkedHashSet<Integer>> desired =
            new IdentityHashMap<>();
        List<Integer> groupOrder = new ArrayList<>();

        for (Map.Entry<String, List<SampleTrack>> entry : byGroup.entrySet()) {
            String groupName = entry.getKey();
            List<SampleTrack> members = entry.getValue();
            if (groupName == null || groupName.isBlank() || members == null || members.isEmpty()) {
                continue;
            }
            SampleGroup group = findSampleGroupByName(groupName);
            boolean created = false;
            if (group == null) {
                group = createSampleGroup(groupName, null);
                created = true;
                groupsCreated++;
                changed = true;
            }

            if (!created) {
                groupsUpdated++;
            }
            groupOrder.add(group.getId());
            for (SampleTrack track : members) {
                if (track == null) {
                    continue;
                }
                desired.computeIfAbsent(track, t -> new LinkedHashSet<>()).add(group.getId());
            }
        }

        for (Map.Entry<SampleTrack, LinkedHashSet<Integer>> entry : desired.entrySet()) {
            SampleTrack track = entry.getKey();
            LinkedHashSet<Integer> want = entry.getValue();
            List<Integer> current = track.getGroupIds();
            if (current.size() == want.size() && want.containsAll(current)) {
                continue;
            }
            track.setGroupIds(want);
            tracksAssigned++;
            changed = true;
        }

        for (Integer groupId : groupOrder) {
            if (groupId != null) {
                coalesceTracksInGroup(groupId);
                changed = true;
            }
        }

        if (changed) {
            ProjectSessionState.get().markDirty();
            bumpSampleGroupsRevision();
        }
        return new GroupMappingApplyResult(
            groupsCreated, groupsUpdated, tracksAssigned, List.copyOf(unmatched));
    }

    /**
     * Create (or reuse by name) a lineage group per distinct directory segment and
     * assign tracks. Existing memberships are kept; tracks are added to the lineage group.
     *
     * @return number of groups created or updated with new members
     */
    public int createGroupsFromDirectory(DirectorySegmentMode mode, Path commonBasePath) {
        Map<String, List<SampleTrack>> bySegment = previewGroupsFromDirectory(mode, commonBasePath);
        if (bySegment.isEmpty()) {
            return 0;
        }
        int touched = 0;
        boolean changed = false;
        for (Map.Entry<String, List<SampleTrack>> entry : bySegment.entrySet()) {
            String groupName = entry.getKey();
            List<SampleTrack> members = entry.getValue();
            if (members == null || members.isEmpty()) {
                continue;
            }
            SampleGroup group = findSampleGroupByName(groupName);
            boolean created = false;
            if (group == null) {
                group = createSampleGroup(groupName, null);
                created = true;
                changed = true;
            }
            boolean added = false;
            for (SampleTrack track : members) {
                if (track != null && !track.isInGroup(group.getId())) {
                    track.addGroupId(group.getId());
                    added = true;
                    changed = true;
                }
            }
            if (created || added) {
                touched++;
                coalesceTracksInGroup(group.getId());
            }
        }
        if (changed) {
            ProjectSessionState.get().markDirty();
            bumpSampleGroupsRevision();
        }
        return touched;
    }

    public void renameSampleGroup(int groupId, String name) {
        SampleGroup group = sampleGroups.get(groupId);
        if (group == null || name == null || name.isBlank()) {
            return;
        }
        String trimmed = name.trim();
        if (trimmed.equals(group.getName())) {
            return;
        }
        group.setName(trimmed);
        ProjectSessionState.get().markDirty();
        bumpSampleGroupsRevision();
    }
}

