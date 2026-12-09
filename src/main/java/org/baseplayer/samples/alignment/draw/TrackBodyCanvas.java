package org.baseplayer.samples.alignment.draw;

import org.baseplayer.draw.DrawStack;
import org.baseplayer.draw.GenomicCanvas;

import java.io.IOException;
import org.baseplayer.features.AbstractUcscTrack;
import org.baseplayer.features.BedTrack;
import org.baseplayer.features.BedTrackOpen;
import org.baseplayer.features.BigWigTrack;
import org.baseplayer.features.MotifTrack;
import org.baseplayer.features.MotifTrackOpen;
import org.baseplayer.features.Track;
import org.baseplayer.io.UserPreferences;
import org.baseplayer.services.FeatureTrackViewportRegistry;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.MenuItem;
import javafx.scene.control.SeparatorMenuItem;
import javafx.scene.input.MouseButton;
import javafx.scene.input.ScrollEvent;
import javafx.stage.FileChooser;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.baseplayer.annotation.AnnotationData;
import org.baseplayer.controllers.MainController;
import org.baseplayer.genome.ReferenceGenomeService;
import org.baseplayer.genome.gene.Gene;
import org.baseplayer.genome.gene.Transcript;
import org.baseplayer.io.Settings;
import org.baseplayer.samples.Sample;
import org.baseplayer.samples.SampleTrack;
import org.baseplayer.samples.alignment.AlignmentFile;
import org.baseplayer.samples.alignment.BAMRecord;
import org.baseplayer.sanger.ChromatogramPainter;
import org.baseplayer.sanger.SangerAligner;
import org.baseplayer.sanger.SangerTrace;
import org.baseplayer.services.DrawStackManager;
import org.baseplayer.services.ServiceRegistry;
import org.baseplayer.services.ThreadRunner;
import org.baseplayer.services.TrackViewportRegistry;
import org.baseplayer.utils.AminoAcids;
import org.baseplayer.utils.AppFonts;
import org.baseplayer.utils.DrawColors;
import org.baseplayer.variant.VariantFilter;
import org.baseplayer.variant.VariantList;
import org.baseplayer.variant.draw.VariantDrawer;
import org.baseplayer.variant.draw.VariantInfoPopup;

import javafx.application.Platform;
import javafx.animation.PauseTransition;
import javafx.geometry.Point2D;
import javafx.scene.Cursor;
import javafx.scene.canvas.Canvas;
import javafx.scene.canvas.GraphicsContext;
import javafx.scene.image.Image;
import javafx.scene.layout.StackPane;
import javafx.scene.paint.Color;
import javafx.scene.text.FontWeight;
import javafx.stage.Window;
import javafx.util.Duration;

/**
 * Scrollable track body under an aggregate band. Create one instance bound to
 * {@link org.baseplayer.services.SampleRegistry} (sample pane) and one bound to
 * {@link FeatureTrackViewportRegistry} (feature pane) — same class, same draw
 * pipeline; availability of variant/coverage/read/feature layers follows the
 * bound registry and loaded data.
 */
@SuppressWarnings("this-escape")
public class TrackBodyCanvas extends GenomicCanvas {

  public static final double TRACK_PADDING = 2;

  public Image snapshot;
  private final GraphicsContext gc;
  private final TrackViewportRegistry viewportRegistry;
  private final FeatureTrackViewportRegistry featureRegistry;

  /** Last sample-body frame; stretched while the pane size is changing. */
  private Image resizeFrame;
  private double resizeFrameW;
  private double resizeFrameH;
  private PauseTransition resizeCommitTimer;
  /** Debounced capture so pan/zoom redraws do not snapshot every frame. */
  private PauseTransition resizeFrameCaptureTimer;

  /** Unified coverage data computation and rendering. */
  private final CoverageDrawer coverageDrawer = new CoverageDrawer();

  /** Unified read rendering, hit-testing, and reactive highlighting. */
  private final DrawReads drawReads;
  
  /** Variant drawing and index management. */
  private final VariantDrawer variantDrawer = new VariantDrawer();
  private final VariantInfoPopup variantInfoPopup = new VariantInfoPopup();
  
  /** Variant list for the current genomic region. */
  private VariantList variantList;

  private ContextMenu featureContextMenu;
  private String lastNotifiedChrom = "";
  /**
   * Feature-body hover target drawn on the reactive canvas (BED bars / motif
   * logos), same idea as BAM read highlights.
   */
  private record FeatureBarHover(
      Object key,
      double x1,
      double y1,
      double width,
      double height,
      String name) {}

  private FeatureBarHover hoveredFeatureBar;
  private int hoveredFeatureSlotIndex = -1;
  private double hoveredFeatureRowTopY;
  private long lastNotifiedStart = -1;
  private long lastNotifiedEnd = -1;

  private static final double MIN_COVERAGE_HEIGHT = 30;
  private static final double MAX_COVERAGE_HEIGHT = 60;

  /**
   * Pre-computed per-sample layout geometry used by rendering, hit-testing,
   * and hover highlighting.  Avoids the previous 3× duplication.
   */
  record ReadLayout(double readsY, double readsH, double readHeight,
                    double gap, int maxRow, int hp2Start, double scrollOffset,
                    double scrollOffsetTop, double scrollOffsetBottom,
                    boolean butterfly, boolean strandSplit, boolean discordantSplit, boolean methylation) {

    static ReadLayout compute(double sampleY, double sampleH, double coverageH,
                              AlignmentFile bamFile, Sample sample, DrawStack drawStack) {
      double readsY     = sampleY + coverageH;
      double readsH     = sampleH - coverageH;
      double gap        = Settings.get().getReadGap();
      int    maxRow     = bamFile.getMaxRow(drawStack) + 1;
      int    hp2Start   = bamFile.getHP2StartRow(drawStack);
      int    strandStart = bamFile.getStrandSplitStartRow(drawStack);
      int    discStart   = bamFile.getDiscordantSplitStartRow(drawStack);
      double scrollOff  = bamFile.getReadScrollOffset(drawStack);
      double scrollTop  = bamFile.getReadScrollOffsetTop(drawStack);
      double scrollBot  = bamFile.getReadScrollOffsetBottom(drawStack);
      boolean methyl    = sample.isMethylationData();

      // Strand split and haplotype split both use butterfly layout
      // Discordant split takes priority, then strand split, then haplotype
      boolean discordantSplit = discStart >= 0 && bamFile.isSplitByDiscordant();
      boolean strandSplit = strandStart >= 0 && bamFile.isSplitByStrand();
      boolean butterfly;
      int splitRow;
      if (discordantSplit) {
        butterfly = true;
        splitRow = discStart;
      } else if (strandSplit) {
        butterfly = true;
        splitRow = strandStart;
      } else {
        butterfly = hp2Start >= 0 && sample.isHaplotypeData();
        splitRow = hp2Start;
      }

      double readHeight = Settings.get().getReadHeight();

      return new ReadLayout(readsY, readsH, readHeight, gap, maxRow,
                            splitRow, scrollOff, scrollTop, scrollBot,
                            butterfly, strandSplit, discordantSplit, methyl);
    }
  }

  private BAMRecord hoveredRead  = null;
  private BAMRecord selectedRead = null;  // currently selected read (kept after popup closes)
  private VariantDrawer.VariantHit hoveredVariant = null;
  /**
   * Coverage hover identity: {@code (sampleIndex << 32) | px}, or {@code -1} when none.
   * Used to skip reactive redraws when the mouse moves without changing the hovered base.
   */
  private long lastCoverageHoverKey = -1L;
  // Read-name highlight propagated from another stack when a cross-stack connector is active.
  private String externalLinkedReadName = null;
  private TrackBodyCanvas externalLinkedOwner = null;
  // Last target stack this canvas linked to (used to clear propagated highlight when link ends).
  private TrackBodyCanvas lastCrossStackTargetCanvas = null;
  private double lastMouseX = -1, lastMouseY = -1;
  private final ReadScrollbarComponent readScrollbarComponent = new ReadScrollbarComponent();
  private final ReadInfoPopup readInfoPopup = new ReadInfoPopup();
  private final DrawStackManager drawStackManager = ServiceRegistry.getInstance().getDrawStackManager();

  private record CoverageHoverInfo(CoverageDrawer.SampleRow row,
                                   double sampleY,
                                   double coverageHeight,
                                   double coverageBottom,
                                   int genomicPos,
                                   int pixelColumn,
                                   double coverage,
                                   double coverageFwd,
                                   double coverageRev,
                                   double mmA,
                                   double mmC,
                                   double mmG,
                                   double mmT,
                                   double mmAFwd,
                                   double mmARev,
                                   double mmCFwd,
                                   double mmCRev,
                                   double mmGFwd,
                                   double mmGRev,
                                   double mmTFwd,
                                   double mmTRev,
                                   double signalAvg,
                                   double signalMin,
                                   double signalMax,
                                   int signalCount,
                                   java.util.Map<Character, Double> modTypeCounts,
                                   java.util.Map<Character, Double> modTypeAvgProbs) {}

  private record AltCount(char altBase, double count, double fwd, double rev) {}

  private record TooltipLine(String text, Color color, boolean bold) {
    TooltipLine(String text, Color color) {
      this(text, color, false);
    }
  }

  /** Strand-support reliability for a coverage allele. */
  private enum StrandReliability {
    BALANCED,
    WEAK_STRAND,
    STRAND_BIAS,
    UNKNOWN
  }

  public TrackBodyCanvas(
      Canvas reactiveCanvas,
      StackPane parent,
      DrawStack drawStack,
      TrackViewportRegistry viewportRegistry) {
    super(reactiveCanvas, parent, drawStack);
    if (viewportRegistry == null) {
      throw new IllegalArgumentException("viewportRegistry cannot be null");
    }
    this.viewportRegistry = viewportRegistry;
    this.featureRegistry =
        viewportRegistry instanceof FeatureTrackViewportRegistry feature
            ? feature
            : null;

    widthProperty().addListener((obs, o, n) -> {
      if (isSampleBody() && isResizePreview(n.doubleValue(), getHeight())) {
        return;
      }
      setStartEnd(drawStack.getViewStart(), drawStack.getViewEnd());
    });
    gc = getGraphicsContext2D();
    gc.setLineWidth(1);
    gc.setFont(AppFonts.getUIFont());
    drawReads = new DrawReads(gc, drawStack);

    if (isSampleBody()) {
      setupReadMouseHandlers(reactiveCanvas);
      sampleRegistry.hoverSampleProperty().addListener((obs, oldVal, newVal) -> {
        // Sidebar chrome listens separately. Do not rebuild the reactive overlay
        // when nothing is highlighted — especially costly at chromosome zoom.
        if (!isSampleBody() || isBeyondCoverageZoom()) {
          return;
        }
        if (hoveredRead == null && selectedRead == null && hoveredVariant == null
            && externalLinkedReadName == null && lastCoverageHoverKey == -1L) {
          return;
        }
        requestReactive();
      });
    } else {
      setupFeatureContextMenu();
      setupFeatureMouseHandlers();
    }
    Platform.runLater(this::draw);
  }

  public boolean isSampleBody() {
    return featureRegistry == null;
  }

  public boolean isFeatureBody() {
    return featureRegistry != null;
  }

  public CoverageDrawer getCoverageDrawer() {
    return coverageDrawer;
  }

  @Override
  protected void paintFrame() {
    double width = getWidth();
    double height = getHeight();
    if (width <= 0 || height <= 0) {
      return;
    }

    // Fit rows before resize-preview early-return so height never stays 0 mid-load.
    ensureTrackRowHeightFitsViewport(height);

    if (isSampleBody() && isResizePreview(width, height)) {
      gc.drawImage(resizeFrame, 0, 0, width, height);
      scheduleResizeCommit();
      return;
    }

    gc.setFill(org.baseplayer.ui.theme.AppTheme.canvas().trackBackground());
    gc.fillRect(0, 0, width + 1, height + 1);
    prepareTrackDraw();
    drawSharedDataLayers();
    drawTrackRows();
    finishTrackDraw();
    super.paintFrame();

    if (isSampleBody()) {
      scheduleResizeFrameCapture();
    }
  }

  private boolean isResizePreview(double width, double height) {
    return resizeFrame != null
        && (Math.abs(width - resizeFrameW) > 0.5 || Math.abs(height - resizeFrameH) > 0.5);
  }

  /** Capture a stable frame shortly after drawing stops — used only for resize preview. */
  private void scheduleResizeFrameCapture() {
    if (resizeFrameCaptureTimer == null) {
      resizeFrameCaptureTimer = new PauseTransition(Duration.millis(80));
      resizeFrameCaptureTimer.setOnFinished(e -> {
        double width = getWidth();
        double height = getHeight();
        if (width <= 0 || height <= 0) return;
        resizeFrame = snapshot(null, null);
        resizeFrameW = width;
        resizeFrameH = height;
      });
    }
    resizeFrameCaptureTimer.playFromStart();
  }

  private void scheduleResizeCommit() {
    if (resizeCommitTimer == null) {
      resizeCommitTimer = new PauseTransition(Duration.millis(120));
      resizeCommitTimer.setOnFinished(e -> {
        boolean widthChanged = Math.abs(getWidth() - resizeFrameW) > 0.5;
        resizeFrame = null;
        if (resizeFrameCaptureTimer != null) {
          resizeFrameCaptureTimer.stop();
        }
        if (widthChanged) {
          setStartEnd(drawStack.getViewStart(), drawStack.getViewEnd());
        } else {
          draw();
        }
      });
    }
    resizeCommitTimer.playFromStart();
  }

  private void prepareTrackDraw() {
    if (isSampleBody()) {
      readScrollbarComponent.beginFrame();
      notifySampleBigWigRegionChanged(false);
      return;
    }
    notifyRegionChanged();
  }

  private void finishTrackDraw() {
    if (isFeatureBody()) {
      if (lastMouseX >= 0) {
        updateFeatureHoverState(lastMouseX, lastMouseY);
      }
      return;
    }
    if (!isSampleBody()) {
      return;
    }
    // Overview zoom: no read/allele/coverage hover overlays on sample rows.
    if (isBeyondCoverageZoom()) {
      hoveredRead = null;
      hoveredVariant = null;
      lastCoverageHoverKey = -1L;
      return;
    }
    if (lastMouseX >= 0) {
      if (isScrollbarOverrideActive()) {
        if (hoveredRead != null) {
          hoveredRead = null;
        }
        hoveredVariant = null;
      } else {
        BAMRecord hit = findReadAt(lastMouseX, lastMouseY);
        if (hit != hoveredRead) {
          hoveredRead = hit;
        }
        // Coverage band owns the hover when BAM+VCF share a track.
        hoveredVariant = isMouseInCoverageSection(lastMouseX, lastMouseY)
            ? null
            : findVariantHit(lastMouseX, lastMouseY);
      }
    }
  }

  @Override
  protected void restoreReactiveOverlays() {
    if (isReactiveOverlayReserved()) {
      return;
    }
    if (isFeatureBody()) {
      if (hoveredFeatureBar != null) {
        drawFeatureBarHoverHighlight();
      }
      return;
    }
    if (!isSampleBody()) {
      return;
    }
    if (isBeyondCoverageZoom()) {
      return;
    }
    if (isScrollbarOverrideActive()
        || hoveredRead != null || selectedRead != null || externalLinkedReadName != null
        || hoveredVariant != null
        || hasCoverageHoverTarget(lastMouseX, lastMouseY)) {
      paintReadHighlightOverlays();
    }
  }

  private void drawSharedDataLayers() {
    if (canDrawVariantData()) {
      drawVariantData();
    } else {
      // Drop stale click targets from a closer zoom (overview skips allele paint).
      variantDrawer.clearHits();
    }
    if (canDrawCoverageData()) {
      drawCoverageData();
    }
  }

  private void drawTrackRows() {
    double rowHeight = getTrackRowHeightPixels();
    double scroll = getVerticalScrollOffsetPixels();
    // When sample rows are shorter than a label, skip dividers — they become visual noise.
    boolean drawDividers = featureRegistry != null
        || !viewportRegistry.isTrackRowHeightTooSmallForLabels();
    for (TrackViewportRegistry.VisibleTrackSlot slot : getVisibleTrackSlotsForDrawing()) {
      double rowTopY = slot.slotIndex() * rowHeight - scroll;
      drawTrackRow(slot, rowTopY, rowHeight);
      if (drawDividers) {
        drawTrackRowTopDivider(rowTopY);
      }
    }
  }

  private void drawTrackRow(
      TrackViewportRegistry.VisibleTrackSlot slot, double rowTopY, double rowHeight) {
    if (!isTrackRowPresent(slot)) {
      return;
    }
    if (!isTrackRowVisible(slot)) {
      drawHiddenTrackPlaceholder(slot, rowTopY, rowHeight);
      return;
    }
    if (canDrawCoverageData(slot)) {
      drawCoverageData(slot, rowTopY, rowHeight);
    }
    if (canDrawReadData(slot)) {
      drawReadData(slot, rowTopY, rowHeight);
    }
    if (canDrawSangerData(slot)) {
      drawSangerData(slot, rowTopY, rowHeight);
    }
    if (canDrawFeatureData(slot)) {
      drawFeatureData(slot, rowTopY, rowHeight);
    }
    if (canDrawVariantData(slot)) {
      drawVariantData(slot, rowTopY, rowHeight);
    }
    // BigWig companions paint after BAM/coverage/variants so signals sit on top.
    if (canDrawSampleBigWigData(slot)) {
      drawSampleBigWigData(slot, rowTopY, rowHeight);
    }
    // Mapped table/segment bars (allele-CN, value tables, …) — all zoom levels.
    if (canDrawMappedTableData(slot)) {
      drawMappedTableData(slot, rowTopY, rowHeight);
    }
  }

  private void ensureTrackRowHeightFitsViewport(double viewportHeight) {
    viewportRegistry.ensureTrackRowHeightFitsViewport(viewportHeight);
  }

  private List<TrackViewportRegistry.VisibleTrackSlot> getVisibleTrackSlotsForDrawing() {
    if (featureRegistry != null) {
      return featureRegistry.getVisibleTrackSlots();
    }
    return sampleRegistry.getVisibleTrackSlotsForChecks();
  }

  private double getTrackRowHeightPixels() {
    return viewportRegistry.getTrackRowHeightPixels();
  }

  private double getVerticalScrollOffsetPixels() {
    return viewportRegistry.getVerticalScrollOffsetPixels();
  }

  private boolean isTrackRowPresent(TrackViewportRegistry.VisibleTrackSlot slot) {
    if (featureRegistry != null) {
      return resolveFeatureTrack(slot) != null;
    }
    return resolveSampleTrack(slot) != null;
  }

  private boolean isTrackRowVisible(TrackViewportRegistry.VisibleTrackSlot slot) {
    if (featureRegistry != null) {
      Track track = resolveFeatureTrack(slot);
      return track != null && track.isVisible();
    }
    SampleTrack track = resolveSampleTrack(slot);
    return track != null && track.isVisible();
  }

  private void drawHiddenTrackPlaceholder(
      TrackViewportRegistry.VisibleTrackSlot slot, double rowTopY, double rowHeight) {
    if (featureRegistry == null) {
      return;
    }
    Track track = resolveFeatureTrack(slot);
    if (track == null) {
      return;
    }
    gc.setFill(Color.rgb(20, 20, 25, 0.6));
    gc.fillRect(0, rowTopY, getWidth(), rowHeight);
    gc.setFill(Color.rgb(80, 80, 80));
    gc.setFont(AppFonts.getUIFont(10));
    gc.fillText(track.getName() + " (click eye icon to enable)", 10, rowTopY + rowHeight / 2 + 4);
  }

  @Override
  protected boolean handlesSampleVerticalScroll() {
    return isSampleBody();
  }

  @Override
  protected void handleScroll(ScrollEvent event) {
    if (isFeatureBody() && !event.isControlDown() && event.getDeltaY() != 0 && event.getDeltaX() == 0) {
      // Prefer in-track motif stack scroll when the hovered JASPAR track overflows.
      TrackViewportRegistry.VisibleTrackSlot slot = getVisibleSlotAtY(event.getY());
      if (slot != null) {
        Track track = resolveFeatureTrack(slot);
        if (track instanceof MotifTrack motif
            && motif.isVisible()
            && motif.canScrollStack()
            && motif.scrollStack(event.getDeltaY())) {
          GenomicCanvas.update.set(!GenomicCanvas.update.get());
          event.consume();
          return;
        }
      }
      double nextOffset =
          viewportRegistry.getVerticalScrollOffsetPixels() - event.getDeltaY();
      viewportRegistry.setVerticalScrollOffsetPixels(nextOffset, getHeight());
      GenomicCanvas.update.set(!GenomicCanvas.update.get());
      event.consume();
      return;
    }
    super.handleScroll(event);
  }

  // ── Mouse handlers (sample body) ─────────────────────────────────────────────

  private void setupReadMouseHandlers(Canvas reactiveCanvas) {
    reactiveCanvas.addEventFilter(javafx.scene.input.MouseEvent.MOUSE_PRESSED, event -> {
      if (event.getButton() != javafx.scene.input.MouseButton.PRIMARY) return;
      if (!readScrollbarComponent.handlePress(event.getX(), event.getY())) return;

      hoveredRead = null;
      update.set(!update.get());
      reactiveCanvas.setCursor(Cursor.V_RESIZE);
      event.consume();
    });

    reactiveCanvas.addEventFilter(javafx.scene.input.MouseEvent.MOUSE_DRAGGED, event -> {
      if (!readScrollbarComponent.handleDrag(event.getY())) return;
      hoveredRead = null;
      drawStack.nav.scrollbarDragging = true; // Signal to skip expensive recomputation
      update.set(!update.get());
      reactiveCanvas.setCursor(Cursor.V_RESIZE);
      event.consume();
    });

    reactiveCanvas.addEventFilter(javafx.scene.input.MouseEvent.MOUSE_RELEASED, event -> {
      if (!readScrollbarComponent.handleRelease(event.getX(), event.getY())) return;
      drawStack.nav.scrollbarDragging = false; // Re-enable full rendering
      reactiveCanvas.setCursor(readScrollbarComponent.cursorFor(event.getX(), event.getY()));
      update.set(!update.get());
      event.consume();
    });

    reactiveCanvas.setOnMouseMoved(event -> {
      if (isDragging() || drawStack.nav.animationRunning) return;
      lastMouseX = event.getX();
      lastMouseY = event.getY();

      // Chromosome / extreme overview: no reads, coverage hover, or allele hit-tests.
      // Only keep sidebar row highlight in sync — skip reactive redraw churn.
      if (isBeyondCoverageZoom()) {
        if (hoveredRead != null || hoveredVariant != null || lastCoverageHoverKey != -1L) {
          hoveredRead = null;
          hoveredVariant = null;
          lastCoverageHoverKey = -1L;
          reactiveCanvas.setCursor(Cursor.DEFAULT);
          requestReactive();
        }
        updateHoverSampleFromY(lastMouseY);
        return;
      }

      boolean scrollbarHoverChanged = readScrollbarComponent.handleMove(lastMouseX, lastMouseY);
      if (readScrollbarComponent.isOver(lastMouseX, lastMouseY)) {
        reactiveCanvas.setCursor(readScrollbarComponent.cursorFor(lastMouseX, lastMouseY));
        boolean cleared = hoveredRead != null || hoveredVariant != null || lastCoverageHoverKey != -1L;
        hoveredRead = null;
        hoveredVariant = null;
        lastCoverageHoverKey = -1L;
        if (cleared) {
          requestReactive();
        }
        if (scrollbarHoverChanged) {
          update.set(!update.get());
        }
        return;
      }

      if (scrollbarHoverChanged) {
        update.set(!update.get());
      }

      updateHoverSampleFromY(lastMouseY);

      BAMRecord hit = findReadAt(lastMouseX, lastMouseY);
      // Do not highlight / hand-cursor VCF alleles while the pointer is in the
      // upper coverage band — coverage hover owns that region when BAM is open.
      VariantDrawer.VariantHit variantHit = isMouseInCoverageSection(lastMouseX, lastMouseY)
          ? null
          : findVariantHit(lastMouseX, lastMouseY);
      boolean hand = variantHit != null || hit != null;
      reactiveCanvas.setCursor(hand ? Cursor.HAND : Cursor.DEFAULT);

      boolean variantChanged = !java.util.Objects.equals(variantHit, hoveredVariant);
      boolean readChanged = hit != hoveredRead;
      long coverageKey = coverageHoverKey(lastMouseX, lastMouseY);
      boolean coverageChanged = coverageKey != lastCoverageHoverKey;
      // Base/read tooltips follow the cursor along the same read at close zoom.
      boolean alongReadTooltip = hit != null
          && (hit == selectedRead || drawStack.getPixelSize() >= 6);

      hoveredRead = hit;
      hoveredVariant = variantHit;
      lastCoverageHoverKey = coverageKey;

      if (readChanged || variantChanged || coverageChanged || alongReadTooltip) {
        requestReactive();
      }
    });

    reactiveCanvas.setOnMouseClicked(event -> {
      if (readScrollbarComponent.isOver(event.getX(), event.getY())) {
        return;
      }
      if (event.getClickCount() == 1 && event.isStillSincePress()) {
        Window owner = reactiveCanvas.getScene() != null ? reactiveCanvas.getScene().getWindow() : null;
        VariantDrawer.VariantHit variantHit = isMouseInCoverageSection(event.getX(), event.getY())
            ? null
            : findVariantHit(event.getX(), event.getY());
        if (variantHit != null && owner != null) {
          selectedRead = null;
          readInfoPopup.hide();
          double popupX = event.getScreenX() + 30;
          double popupY = event.getScreenY() + 10;
          String chrom = drawStack.getChromosome() != null ? drawStack.getChromosome() : "";
          variantInfoPopup.show(variantHit.node(), variantHit.call(), chrom, owner, popupX, popupY);
          draw();
          return;
        }

        BAMRecord hit = findReadAt(event.getX(), event.getY());
        if (hit != null) {
          if (owner != null) {
            selectedRead = hit;
            variantInfoPopup.hide();
            String chrom = drawStack.getChromosome() != null ? drawStack.getChromosome() : "";
            String mateChrName = resolveMateChromName(hit);

            double popupX = event.getScreenX() + 30;
            double popupY = event.getScreenY() + 10;

            readInfoPopup.show(hit, chrom, mateChrName, owner,
                popupX, popupY,
                (mateChr, matePos) -> Platform.runLater(() -> MainController.addStackAtPosition(mateChr, matePos)));
            draw();
          }
        } else {
          selectedRead = null;
          readInfoPopup.hide();
          variantInfoPopup.hide();
          draw();
        }
      }
    });

    reactiveCanvas.addEventHandler(javafx.scene.input.MouseEvent.MOUSE_DRAGGED, event -> {
      lastMouseX = event.getX();
      lastMouseY = event.getY();
    });

    reactiveCanvas.setOnMouseExited(event -> {
      lastMouseX = -1;
      lastMouseY = -1;
      if (readScrollbarComponent.clearHover()) {
        update.set(!update.get());
      }
      if (hoveredRead != null || hoveredVariant != null || lastCoverageHoverKey != -1L) {
        hoveredRead = null;
        hoveredVariant = null;
        lastCoverageHoverKey = -1L;
        reactiveCanvas.setCursor(Cursor.DEFAULT);
        requestReactive(); // keeps selectedRead highlighted if popup is still open
      }
      // Clear sidebar highlighting when mouse leaves the sample tracks
      if (sampleRegistry.hoverSampleProperty().get() != -1) {
        sampleRegistry.hoverSampleProperty().set(-1);
      }
    });
  }

  // ── Variant data (VCF) ───────────────────────────────────────────────────────

  private boolean canDrawVariantData() {
    if (!isSampleBody() || variantList == null || variantList.isEmpty()) {
      return false;
    }
    // Guard against a stale list from a previous chromosome after navigation.
    String viewChrom = drawStack != null ? drawStack.getChromosome() : null;
    String listChrom = variantList.getChromosome();
    if (viewChrom != null && listChrom != null
        && !org.baseplayer.utils.ChromosomeNames.equals(viewChrom, listChrom)) {
      return false;
    }
    return true;
  }

  /** Sidebar hover only — no canvas hit-testing. */
  private void updateHoverSampleFromY(double mouseY) {
    double sampleH = sampleRegistry.getSampleHeight();
    if (sampleH <= 0 || mouseY < 0) {
      return;
    }
    int slot = (int) ((mouseY + sampleRegistry.getScrollBarPosition()) / sampleH);
    List<Integer> displayed = sampleRegistry.getDisplayedTrackIndices();
    if (slot >= 0 && slot < displayed.size()) {
      int trackIndex = displayed.get(slot);
      if (sampleRegistry.hoverSampleProperty().get() != trackIndex) {
        sampleRegistry.hoverSampleProperty().set(trackIndex);
      }
    }
  }

  private void drawVariantData() {
    VariantFilter activeFilter = org.baseplayer.io.VcfManager.getInstance().getCurrentFilter();
    variantDrawer.draw(gc, variantList, drawStack, chromPosToScreenPos, getWidth(), activeFilter);
  }

  private VariantDrawer.VariantHit findVariantHit(double x, double y) {
    // Hover/click at realtime allele zoom (filled rects), or anytime in BAF-dot mode.
    boolean allowHits = variantDrawer.isBafDisplayMode()
        || (drawStack != null && VariantDrawer.isRealtimeAlleleZoom(drawStack.getPixelSize()));
    if (!allowHits) {
      return null;
    }
    if (!canDrawVariantData()) {
      return null;
    }
    return variantDrawer.findHit(x, y);
  }

  private void drawVariantHoverHighlight(VariantDrawer.VariantHit hit) {
    if (hit == null) {
      return;
    }
    double w = Math.max(1.0, hit.x2() - hit.x1());
    double h = Math.max(1.0, hit.y2() - hit.y1());
    reactiveGc.setStroke(Color.WHITE);
    reactiveGc.setLineWidth(1.5);
    reactiveGc.strokeRect(hit.x1() + 0.5, hit.y1() + 0.5, w - 1, h - 1);
    reactiveGc.setLineWidth(1.0);
  }

  private boolean canDrawVariantData(TrackViewportRegistry.VisibleTrackSlot slot) {
    return false;
  }

  private void drawVariantData(
      TrackViewportRegistry.VisibleTrackSlot slot, double rowTopY, double rowHeight) {
  }

  // ── Coverage data ────────────────────────────────────────────────────────────

  private boolean canDrawCoverageData() {
    return isSampleBody()
        && !sampleRegistry.getSampleTracks().isEmpty()
        && !isBeyondCoverageZoom()
        && isSampleHeightEnoughForReads();
  }

  private void drawCoverageData() {
    double sampleH = sampleRegistry.getSampleHeight();
    boolean coverageOnly = isCoverageOnlyLayout();
    double coverageFractionH = Math.max(MIN_COVERAGE_HEIGHT,
        Math.min(MAX_COVERAGE_HEIGHT, sampleH * Settings.get().getCoverageFraction()));
    try {
      if (!drawStack.nav.scrollbarDragging) {
        coverageDrawer.compute(drawStack, chromPosToScreenPos, (int) getWidth());
      }
      coverageDrawer.render(gc, getWidth(), sampleH,
          sampleRegistry.getScrollBarPosition(), coverageOnly, coverageFractionH);
    } catch (Exception e) {
      System.err.println("Error drawing coverage: " + e.getMessage());
    }
  }

  private boolean canDrawCoverageData(TrackViewportRegistry.VisibleTrackSlot slot) {
    return isSampleBody()
        && isBeyondCoverageZoom()
        && isSampledCoverageEnabled()
        && isSampleHeightEnoughForReads()
        && hasAnyVisibleSample(slot);
  }

  private void drawCoverageData(
      TrackViewportRegistry.VisibleTrackSlot slot, double rowTopY, double rowHeight) {
    SampleTrack track = resolveSampleTrack(slot);
    if (track == null) {
      return;
    }
    String chrom = drawStack.getChromosome();
    int start = Math.max(0, (int) drawStack.getViewStart());
    int end = (int) drawStack.getViewEnd();
    for (Sample sample : track.getSamples()) {
      if (!sample.visible) {
        continue;
      }
      coverageDrawer.drawSampled(gc, sample, chrom, start, end,
          rowTopY, rowHeight, getWidth(), chromPosToScreenPos, drawStack);
    }
  }

  // ── Read data (BAM/CRAM) ─────────────────────────────────────────────────────

  private boolean canDrawReadData(TrackViewportRegistry.VisibleTrackSlot slot) {
    if (!isSampleBody() || !hasVisibleSampleOfType(slot, Sample.DataType.BAM)) {
      return false;
    }
    if (isBeyondCoverageZoom()) {
      return false;
    }
    // Coverage still draws when rows are short; read piles need enough vertical room.
    if (!(isWithinReadZoom() && isSampleHeightEnoughForReads())) {
      return false;
    }
    // Skip pile drawing when every visible BAM on the track is coverage-only mode.
    SampleTrack track = resolveSampleTrack(slot);
    return track == null || !trackAllBamsCoverageOnly(track);
  }

  private static boolean trackAllBamsCoverageOnly(SampleTrack track) {
    boolean anyBam = false;
    for (Sample sample : track.getSamples()) {
      if (!sample.visible || sample.getDataType() != Sample.DataType.BAM) {
        continue;
      }
      anyBam = true;
      if (!sample.isCoverageOnlyMode()) {
        return false;
      }
    }
    return anyBam;
  }

  private boolean isSampleHeightEnoughForReads() {
    return Settings.get().isSampleHeightEnoughForReads(sampleRegistry.getSampleHeight());
  }

  private void drawReadData(
      TrackViewportRegistry.VisibleTrackSlot slot, double rowTopY, double rowHeight) {
    SampleTrack track = resolveSampleTrack(slot);
    if (track == null) {
      return;
    }
    String chrom = drawStack.getChromosome();
    int start = Math.max(0, (int) drawStack.getViewStart());
    int end = (int) drawStack.getViewEnd();
    double coverageFractionH = Math.max(MIN_COVERAGE_HEIGHT,
        Math.min(MAX_COVERAGE_HEIGHT, rowHeight * Settings.get().getCoverageFraction()));
    boolean sampleListScrolling = sampleRegistry.isSampleListScrolling();
    boolean allowFetch = drawStack.nav.mayFetch() && !sampleListScrolling;
    try {
      for (Sample sample : track.getSamples()) {
        if (sample.visible && sample.getDataType() == Sample.DataType.BAM) {
          if (sample.isCoverageOnlyMode()) {
            continue;
          }
          // Never open BAM on the FX paint path (blocks gene jump + scrollbar).
          // Queue a background open once navigation/scroll has settled.
          if (sample.getBamFile() == null) {
            if (allowFetch) {
              org.baseplayer.samples.alignment.BamOpenQueue.get().request(sample);
            }
            continue;
          }
          drawSampleReads(sample, chrom, start, end, rowTopY, rowHeight, coverageFractionH, allowFetch);
        }
      }
    } catch (Exception e) {
      System.err.println("Error drawing BAM reads: " + e.getMessage());
    }
  }

  // ── Sanger / AB1 chromatograms ───────────────────────────────────────────────

  /** Matches DrawExon reference-base fetch/display threshold (≤100 kb). */
  private static final int SANGER_ALIGN_VIEW_THRESHOLD_BP = 100_000;

  private boolean canDrawSangerData(TrackViewportRegistry.VisibleTrackSlot slot) {
    return isSampleBody() && hasVisibleSampleOfType(slot, Sample.DataType.AB1);
  }

  private void drawSangerData(
      TrackViewportRegistry.VisibleTrackSlot slot, double rowTopY, double rowHeight) {
    SampleTrack track = resolveSampleTrack(slot);
    if (track == null || drawStack == null) {
      return;
    }

    List<Sample> ab1Samples = new ArrayList<>();
    for (Sample sample : track.getSamples()) {
      if (sample.visible && sample.getDataType() == Sample.DataType.AB1 && sample.getSangerTrace() != null) {
        ab1Samples.add(sample);
      }
    }
    if (ab1Samples.isEmpty()) {
      return;
    }

    String chrom = drawStack.getChromosome();
    double viewStart = drawStack.getViewStart();
    double viewEnd = drawStack.getViewEnd();
    ReferenceGenomeService refSvc = ServiceRegistry.getInstance().getReferenceGenomeService();
    // Same window as DrawExon reference-base fetch/display.
    boolean refSeqAvailable = refSvc != null
        && refSvc.hasGenome()
        && drawStack.getViewLength() <= SANGER_ALIGN_VIEW_THRESHOLD_BP;

    if (refSeqAvailable) {
      for (Sample sample : ab1Samples) {
        maybeAlignSangerTrace(sample.getSangerTrace(), refSvc, chrom, viewStart, viewEnd);
      }
    }

    int stackTotal = ab1Samples.size();
    double stackHeight = rowHeight / stackTotal;

    for (int i = 0; i < ab1Samples.size(); i++) {
      SangerTrace trace = ab1Samples.get(i).getSangerTrace();
      double y = rowTopY + i * stackHeight;
      boolean alignedHere = trace.isAligned() && chrom.equals(trace.getChromosome());
      if (!alignedHere) {
        drawSangerStatus(gc, y, stackHeight, trace, !refSeqAvailable);
        continue;
      }
      ChromatogramPainter.paint(
          gc,
          trace,
          viewStart,
          viewEnd,
          getWidth(),
          y,
          stackHeight,
          chromPosToScreenPos);
    }
  }

  private void maybeAlignSangerTrace(
      SangerTrace trace,
      ReferenceGenomeService refSvc,
      String chrom,
      double viewStart,
      double viewEnd) {
    if (trace == null || refSvc == null || !refSvc.hasGenome()) {
      return;
    }
    final long start = (long) viewStart;
    final long end = (long) viewEnd;
    if (!trace.shouldRetryAlign(chrom, start)) {
      return;
    }
    trace.setAligning(true);
    trace.markAlignAttempt(chrom, start);
    final String alignChrom = chrom;
    ThreadRunner.get().submit(
        "Aligning " + trace.getName(),
        () -> SangerAligner.alignToView(trace, refSvc, alignChrom, start, end),
        matched -> {
          trace.setAligning(false);
          if (Boolean.TRUE.equals(matched)) {
            GenomicCanvas.update.set(!GenomicCanvas.update.get());
          }
        });
  }

  private static void drawSangerStatus(
      GraphicsContext gc, double y, double height, SangerTrace trace, boolean refUnavailable) {
    gc.setFill(Color.rgb(90, 90, 90));
    gc.setFont(AppFonts.getUIFont(11));
    String msg;
    if (refUnavailable) {
      msg = "Zoom in for reference sequence to align";
    } else if (trace.isAligning()) {
      msg = "Aligning…";
    } else {
      msg = "Navigate near locus to align";
    }
    gc.fillText(msg, 8, y + height / 2 + 4);
  }

  // ── Sample-owned BigWig signals (DRAGEN companions, etc.) ───────────────────

  private static final double SAMPLE_BIGWIG_OVERLAY_ALPHA = 0.65;
  private static final double SAMPLE_BIGWIG_STACK_GAP = 1.0;
  private static final double SAMPLE_TABLE_STACK_GAP = 1.0;

  private boolean canDrawSampleBigWigData(TrackViewportRegistry.VisibleTrackSlot slot) {
    return isSampleBody() && hasVisibleSampleOfType(slot, Sample.DataType.BIGWIG);
  }

  private boolean canDrawMappedTableData(TrackViewportRegistry.VisibleTrackSlot slot) {
    return isSampleBody() && hasVisibleSampleOfType(slot, Sample.DataType.TABLE);
  }

  private void drawMappedTableData(
      TrackViewportRegistry.VisibleTrackSlot slot, double rowTopY, double rowHeight) {
    SampleTrack track = resolveSampleTrack(slot);
    if (track == null || drawStack == null) {
      return;
    }
    List<Sample> tables = new ArrayList<>();
    for (Sample sample : track.getSamples()) {
      if (sample.visible
          && sample.getDataType() == Sample.DataType.TABLE
          && sample.getMappedTable() != null) {
        tables.add(sample);
      }
    }
    if (tables.isEmpty()) {
      return;
    }

    boolean hasBamOrBigWig = false;
    for (Sample sample : track.getSamples()) {
      if (!sample.visible) {
        continue;
      }
      if (sample.getDataType() == Sample.DataType.BAM
          || sample.getDataType() == Sample.DataType.BIGWIG) {
        hasBamOrBigWig = true;
        break;
      }
    }

    String chrom = drawStack.getChromosome();
    double viewStart = drawStack.getViewStart();
    double viewEnd = drawStack.getViewEnd();
    double width = getWidth();
    int laneCount = tables.size();
    double laneGap = laneCount > 1 ? SAMPLE_TABLE_STACK_GAP : 0.0;
    double laneHeight;
    double laneTopBase;
    if (hasBamOrBigWig) {
      // Companion overlay: keep a compact band inside the row.
      double usableH = Math.max(1, rowHeight - 2);
      double band = Math.max(14, Math.min(usableH * 0.4, 36));
      if (laneCount == 1) {
        laneHeight = band;
        laneTopBase = rowTopY + 2;
      } else {
        double totalGap = laneGap * (laneCount - 1);
        laneHeight = Math.max(10, (band - totalGap) / laneCount);
        laneTopBase = rowTopY + 2;
      }
    } else if (laneCount == 1) {
      laneHeight = Math.max(12, rowHeight - 2);
      laneTopBase = rowTopY + 1;
    } else {
      double totalGap = laneGap * (laneCount - 1);
      double laneArea = Math.max(1, rowHeight - 2 - totalGap);
      laneHeight = Math.max(12, laneArea / laneCount);
      double usedH = laneHeight * laneCount + totalGap;
      laneTopBase = rowTopY + (rowHeight - usedH) * 0.5;
    }

    for (int lane = 0; lane < tables.size(); lane++) {
      Sample sample = tables.get(lane);
      org.baseplayer.io.table.MappedTableData table = sample.getMappedTable();
      // Interval-bar matrices draw from shared loci + compactValues (SSOT); skip row materialization.
      List<org.baseplayer.io.table.MappedTableRow> rows = table.isIntervalBars()
          ? List.of()
          : table.rowsOverlapping(chrom, (long) viewStart, (long) viewEnd);
      double laneY = laneTopBase + lane * (laneHeight + laneGap);
      drawMappedTableLane(
          sample, table, rows, 0, laneY, width, laneHeight, viewStart, viewEnd);
    }
  }

  /**
   * Step-plot of table segments with Y scale (total CN or VALUE) and a short legend.
   * Gene/region matrices ({@link org.baseplayer.io.table.MappedTableData#isIntervalBars()})
   * paint discrete BED-like bars with gaps between loci — no continuous connectors.
   */
  private void drawMappedTableLane(
      Sample sample,
      org.baseplayer.io.table.MappedTableData table,
      List<org.baseplayer.io.table.MappedTableRow> rows,
      double x,
      double y,
      double width,
      double height,
      double viewStart,
      double viewEnd) {
    if (table == null || width <= 0 || height < 8) {
      return;
    }
    if (table.isIntervalBars()) {
      drawMappedTableIntervalBars(sample, table, x, y, width, height, viewStart, viewEnd);
      return;
    }
    boolean alleleCn = table.hasAlleleCn();
    boolean hasValue = table.hasValueColumn();
    double viewLen = Math.max(1e-9, viewEnd - viewStart);
    double top = y + 2;
    double usable = Math.max(4, height - 4);

    double dispMin;
    double dispMax;
    double midDisplay;
    String scaleLabel;
    if (alleleCn) {
      dispMin = 0;
      dispMax = 4;
      midDisplay = 2;
      scaleLabel = "Total CN";
      if (rows != null) {
        for (org.baseplayer.io.table.MappedTableRow row : rows) {
          double v = mappedTableDisplayValue(row, true, false);
          if (Double.isFinite(v)) {
            dispMax = Math.max(dispMax, Math.ceil(v + 0.01));
          }
        }
      }
      dispMax = Math.min(12, Math.max(4, dispMax));
    } else if (hasValue) {
      double min = Double.POSITIVE_INFINITY;
      double max = Double.NEGATIVE_INFINITY;
      if (rows != null) {
        for (org.baseplayer.io.table.MappedTableRow row : rows) {
          double v = mappedTableDisplayValue(row, false, true);
          if (!Double.isFinite(v)) {
            continue;
          }
          min = Math.min(min, v);
          max = Math.max(max, v);
        }
      }
      if (!(max > min) || !Double.isFinite(min)) {
        min = -1.5;
        max = 1.5;
      } else {
        double pad = Math.max(0.1, (max - min) * 0.08);
        min -= pad;
        max += pad;
      }
      dispMin = min;
      dispMax = max;
      midDisplay = (min <= 0 && max >= 0) ? 0 : (min + max) * 0.5;
      scaleLabel = "Value";
    } else {
      // Interval-only table: still show presence as a midline step, with a note.
      dispMin = 0;
      dispMax = 2;
      midDisplay = 1;
      scaleLabel = "Segments";
    }

    Color axis = org.baseplayer.ui.theme.AppTheme.canvas().axisInk();
    Color faint = Color.color(axis.getRed(), axis.getGreen(), axis.getBlue(), 0.25);
    // Scale guides/labels need vertical room; skip on narrow lanes.
    boolean drawScale = height >= 28;

    gc.setLineWidth(1);
    gc.setFont(org.baseplayer.utils.AppFonts.getFont("Segoe UI", 9));
    if (drawScale) {
      if (alleleCn) {
        for (int cn = (int) Math.ceil(dispMin); cn <= (int) Math.floor(dispMax); cn++) {
          double frac = (cn - dispMin) / (dispMax - dispMin);
          double gy = top + usable * (1.0 - frac);
          gc.setStroke(cn == 2 ? Color.color(axis.getRed(), axis.getGreen(), axis.getBlue(), 0.55) : faint);
          if (cn == 2) {
            gc.setLineDashes(3, 3);
          } else {
            gc.setLineDashes();
          }
          gc.strokeLine(x, gy, x + width, gy);
          gc.setLineDashes();
          gc.setFill(axis);
          gc.fillText(String.valueOf(cn), x + 3, gy - 1);
        }
      } else {
        double midY = top + usable * (1.0 - ((midDisplay - dispMin) / (dispMax - dispMin)));
        midY = Math.max(top, Math.min(top + usable, midY));
        gc.setStroke(Color.color(axis.getRed(), axis.getGreen(), axis.getBlue(), 0.55));
        gc.setLineDashes(3, 3);
        gc.strokeLine(x, midY, x + width, midY);
        gc.setLineDashes();
        gc.setStroke(faint);
        gc.strokeLine(x, top, x + width, top);
        gc.strokeLine(x, top + usable, x + width, top + usable);
        gc.setFill(axis);
        gc.fillText(formatScaleTick(dispMax), x + 3, top + 9);
        gc.fillText(formatScaleTick(midDisplay), x + 3, midY - 1);
        gc.fillText(formatScaleTick(dispMin), x + 3, top + usable - 1);
      }

      // Legend / meaning.
      gc.setFill(Color.color(axis.getRed(), axis.getGreen(), axis.getBlue(), 0.85));
      String legend = alleleCn
          ? scaleLabel + "  ·  blue = Gain  ·  amber = Loss  ·  red = LOH  ·  green = diploid"
          : (hasValue ? scaleLabel + "  ·  blue = low  ·  red = high" : scaleLabel);
      String name = sample != null ? sample.getName() : null;
      if (name != null && !name.isBlank() && name.length() < 40) {
        legend = name + "  ·  " + legend;
      }
      gc.fillText(legend, x + 28, y + 11);
    }

    if (rows == null || rows.isEmpty()) {
      gc.setFill(Color.color(axis.getRed(), axis.getGreen(), axis.getBlue(), 0.6));
      gc.fillText("No segments in view", x + 28, y + height * 0.55);
      return;
    }

    double alpha = sample != null && sample.overlay ? 0.9 : 1.0;
    gc.setLineWidth(3.0);
    Double prevEndX = null;
    Double prevValueY = null;
    Color prevStroke = null;

    for (org.baseplayer.io.table.MappedTableRow row : rows) {
      // Sample Comparison / event-type gate: hide filtered Gain/Loss/LOH (null), never
      // recolor them as diploid green. True NONE still paints.
      SampleTrack paintTrack = sample != null ? sample.getTrack() : null;
      if (alleleCn && row.hasAlleleCn()) {
        org.baseplayer.analysis.allelecn.AlleleCnEvent paintEvent =
            org.baseplayer.analysis.AnalysisSession.get().alleleCnEventForPaint(
                paintTrack,
                row.chromosome(),
                row.start1Based(),
                row.end1Based(),
                row.minorCn(),
                row.majorCn());
        if (paintEvent == null) {
          prevEndX = null;
          prevValueY = null;
          prevStroke = null;
          continue;
        }
      }
      double value = mappedTableDisplayValue(row, alleleCn, hasValue);
      if (!Double.isFinite(value) && !alleleCn && !hasValue) {
        value = midDisplay;
      }
      if (!Double.isFinite(value)) {
        continue;
      }
      double frac = (value - dispMin) / (dispMax - dispMin);
      frac = Math.max(0, Math.min(1, frac));
      double valueY = top + usable * (1.0 - frac);
      Color stroke = colorForMappedTableStep(
          paintTrack, row, value, midDisplay, alleleCn, hasValue);
      stroke = Color.color(stroke.getRed(), stroke.getGreen(), stroke.getBlue(), alpha);

      double x1 = x + ((Math.max(row.start1Based(), viewStart) - viewStart) / viewLen) * width;
      double x2 = x + ((Math.min(row.end1Based(), viewEnd) - viewStart) / viewLen) * width;
      if (x2 < x1) {
        double tmp = x1;
        x1 = x2;
        x2 = tmp;
      }
      if (x2 - x1 < 1) {
        x2 = x1 + 1;
      }

      if (prevEndX != null && prevValueY != null && Math.abs(prevEndX - x1) <= 1.5) {
        gc.setStroke(prevStroke != null ? prevStroke : stroke);
        gc.strokeLine(x1, prevValueY, x1, valueY);
      }
      gc.setStroke(stroke);
      gc.strokeLine(x1, valueY, x2, valueY);
      prevEndX = x2;
      prevValueY = valueY;
      prevStroke = stroke;
    }
    gc.setLineWidth(1.0);
  }

  /** BED-like score bars at gene/region loci (matrix files). */
  private void drawMappedTableIntervalBars(
      Sample sample,
      org.baseplayer.io.table.MappedTableData table,
      double x,
      double y,
      double width,
      double height,
      double viewStart,
      double viewEnd) {
    org.baseplayer.io.table.SharedMatrixLoci loci = table.sharedLoci();
    if (loci == null || drawStack == null) {
      return;
    }
    String chrom = drawStack.getChromosome();
    double viewLen = Math.max(1e-9, viewEnd - viewStart);
    double top = y + 2;
    double usable = Math.max(4, height - 4);
    double baseline = top + usable;

    double min = Double.POSITIVE_INFINITY;
    double max = Double.NEGATIVE_INFINITY;
    int[] idx = loci.overlappingIndices(chrom, (long) viewStart, (long) viewEnd);
    for (int i : idx) {
      float v = table.compactValue(i);
      if (!Float.isFinite(v)) {
        continue;
      }
      min = Math.min(min, v);
      max = Math.max(max, v);
    }
    if (!(max > min) || !Double.isFinite(min)) {
      min = 0;
      max = 1;
    } else if (min > 0) {
      min = 0; // bars grow from zero for expression-like counts
    }
    double span = Math.max(1e-9, max - min);

    Color axis = org.baseplayer.ui.theme.AppTheme.canvas().axisInk();
    boolean drawScale = height >= 28;
    if (drawScale) {
      gc.setFont(org.baseplayer.utils.AppFonts.getFont("Segoe UI", 9));
      gc.setStroke(Color.color(axis.getRed(), axis.getGreen(), axis.getBlue(), 0.35));
      gc.setLineDashes(3, 3);
      gc.strokeLine(x, baseline, x + width, baseline);
      gc.setLineDashes();
      gc.setFill(Color.color(axis.getRed(), axis.getGreen(), axis.getBlue(), 0.85));
      String name = sample != null ? sample.getName() : null;
      String legend = "Value bars";
      if (name != null && !name.isBlank() && name.length() < 40) {
        legend = name + "  ·  " + legend;
      }
      gc.fillText(legend, x + 4, y + 11);
      gc.fillText(formatScaleTick(max), x + 4, top + 9);
    }

    if (idx.length == 0) {
      return;
    }

    double alpha = sample != null && sample.overlay ? 0.75 : 0.9;
    Color fill = Color.rgb(45, 95, 180, alpha);
    for (int i : idx) {
      float v = table.compactValue(i);
      if (!Float.isFinite(v)) {
        continue;
      }
      double x1 = x + ((Math.max(loci.start1Based(i), viewStart) - viewStart) / viewLen) * width;
      double x2 = x + ((Math.min(loci.end1Based(i), viewEnd) - viewStart) / viewLen) * width;
      if (x2 < x1) {
        double tmp = x1;
        x1 = x2;
        x2 = tmp;
      }
      double barW = Math.max(1.0, x2 - x1);
      double t = (v - min) / span;
      t = Math.max(0, Math.min(1, t));
      double barH = Math.max(1.0, usable * t);
      gc.setFill(fill);
      gc.fillRect(x1, baseline - barH, barW, barH);
    }
  }

  private static double mappedTableDisplayValue(
      org.baseplayer.io.table.MappedTableRow row, boolean alleleCn, boolean hasValue) {
    if (alleleCn && row.hasAlleleCn()) {
      if (row.totalCn() != null && Double.isFinite(row.totalCn())) {
        return row.totalCn();
      }
      return row.minorCn() + row.majorCn();
    }
    if (hasValue) {
      return row.analysisValue();
    }
    return Double.NaN;
  }

  private static Color colorForMappedTableStep(
      SampleTrack paintTrack,
      org.baseplayer.io.table.MappedTableRow row,
      double displayValue,
      double midDisplay,
      boolean alleleCn,
      boolean hasValue) {
    if (alleleCn && row.hasAlleleCn()) {
      org.baseplayer.analysis.allelecn.AlleleCnEvent event =
          org.baseplayer.analysis.AnalysisSession.get().alleleCnEventForPaint(
              paintTrack,
              row.chromosome(),
              row.start1Based(),
              row.end1Based(),
              row.minorCn(),
              row.majorCn());
      // null = gated out (caller should skip); treat as diploid if reached.
      if (event == null || event == org.baseplayer.analysis.allelecn.AlleleCnEvent.NONE) {
        return Color.rgb(70, 150, 80); // true diploid
      }
      int[] rgb = event.rgb();
      return Color.rgb(rgb[0], rgb[1], rgb[2]);
    }
    if (hasValue) {
      if (displayValue > midDisplay + 1e-6) {
        return Color.rgb(200, 70, 70);
      }
      if (displayValue < midDisplay - 1e-6) {
        return Color.rgb(55, 100, 200);
      }
      return Color.rgb(120, 120, 120);
    }
    return Color.rgb(40, 140, 150);
  }

  private static String formatScaleTick(double v) {
    if (!Double.isFinite(v)) {
      return "";
    }
    if (Math.abs(v - Math.rint(v)) < 1e-6) {
      return String.valueOf((long) Math.rint(v));
    }
    return String.format(java.util.Locale.ROOT, "%.1f", v);
  }

  private void drawSampleBigWigData(
      TrackViewportRegistry.VisibleTrackSlot slot, double rowTopY, double rowHeight) {
    SampleTrack track = resolveSampleTrack(slot);
    if (track == null || drawStack == null) {
      return;
    }
    List<Sample> signals = new ArrayList<>();
    for (Sample sample : track.getSamples()) {
      if (sample.visible
          && sample.getDataType() == Sample.DataType.BIGWIG
          && sample.getBigWigTrack() != null) {
        signals.add(sample);
      }
    }
    if (signals.isEmpty()) {
      return;
    }

    String chrom = drawStack.getChromosome();
    double viewStart = drawStack.getViewStart();
    double viewEnd = drawStack.getViewEnd();
    double width = getWidth();
    SampleTrack.SignalLayout layout = track.getSignalLayout();

    if (layout == SampleTrack.SignalLayout.STACK) {
      int n = signals.size();
      double totalGap = SAMPLE_BIGWIG_STACK_GAP * Math.max(0, n - 1);
      double laneH = Math.max(4, (rowHeight - totalGap) / n);
      for (int i = 0; i < n; i++) {
        Sample sample = signals.get(i);
        BigWigTrack bw = sample.getBigWigTrack();
        double laneY = rowTopY + i * (laneH + SAMPLE_BIGWIG_STACK_GAP);
        bw.draw(gc, 0, laneY, width, laneH, chrom, viewStart, viewEnd, true);
      }
      return;
    }

    // OVERLAY: full-row translucent paint; skip opaque backgrounds so BAM stays visible.
    for (Sample sample : signals) {
      BigWigTrack bw = sample.getBigWigTrack();
      double alpha = sample.overlay ? SAMPLE_BIGWIG_OVERLAY_ALPHA : 0.9;
      gc.save();
      try {
        gc.setGlobalAlpha(alpha);
        bw.draw(gc, 0, rowTopY, width, rowHeight, chrom, viewStart, viewEnd, false);
      } finally {
        gc.restore();
      }
    }
  }

  private void notifySampleBigWigRegionChanged(boolean force) {
    if (!isSampleBody() || drawStack == null) {
      return;
    }
    if (drawStack.nav != null && drawStack.nav.animationRunning) {
      return;
    }
    String chrom = drawStack.getChromosome();
    long start = (long) drawStack.getViewStart();
    long end = (long) drawStack.getViewEnd();
    if (!force
        && chrom != null
        && chrom.equals(lastNotifiedChrom)
        && start == lastNotifiedStart
        && end == lastNotifiedEnd) {
      return;
    }
    lastNotifiedChrom = chrom;
    lastNotifiedStart = start;
    lastNotifiedEnd = end;
    for (SampleTrack track : sampleRegistry.getSampleTracks()) {
      if (track == null) {
        continue;
      }
      for (Sample sample : track.getSamples()) {
        if (!sample.visible || sample.getDataType() != Sample.DataType.BIGWIG) {
          continue;
        }
        BigWigTrack bw = sample.getBigWigTrack();
        if (bw != null && bw.isVisible()) {
          bw.onRegionChanged(chrom, start, end, drawStack);
        }
      }
    }
  }

  // ── Feature data ─────────────────────────────────────────────────────────────

  private boolean canDrawFeatureData(TrackViewportRegistry.VisibleTrackSlot slot) {
    return isFeatureBody() && isTrackRowVisible(slot);
  }

  private void drawFeatureData(
      TrackViewportRegistry.VisibleTrackSlot slot, double rowTopY, double rowHeight) {
    Track track = resolveFeatureTrack(slot);
    if (track == null) {
      return;
    }
    track.draw(
        gc, 0, rowTopY, getWidth(), rowHeight,
        drawStack.getChromosome(), drawStack.getViewStart(), drawStack.getViewEnd());
  }

  private boolean isBeyondCoverageZoom() {
    return drawStack != null
        && drawStack.getViewLength() > Settings.get().getMaxCoverageViewLength();
  }

  private boolean isWithinReadZoom() {
    return drawStack != null
        && drawStack.getViewLength() <= Settings.get().getMaxReadViewLength();
  }

  /** Full-band coverage layout when zoomed out past read view (height gate is separate). */
  private boolean isCoverageOnlyLayout() {
    return !isWithinReadZoom();
  }

  private boolean isSampledCoverageEnabled() {
    return Settings.get().isEnableSampledCoverage();
  }

  private Track resolveFeatureTrack(TrackViewportRegistry.VisibleTrackSlot slot) {
    if (featureRegistry == null) {
      return null;
    }
    return featureRegistry.getFeatureTrackAtBackingIndex(slot.backingTrackIndex());
  }

  private SampleTrack resolveSampleTrack(TrackViewportRegistry.VisibleTrackSlot slot) {
    int trackIndex = slot.backingTrackIndex();
    if (trackIndex < 0 || trackIndex >= sampleRegistry.getSampleTracks().size()) {
      return null;
    }
    return sampleRegistry.getSampleTracks().get(trackIndex);
  }

  private boolean hasVisibleSampleOfType(
      TrackViewportRegistry.VisibleTrackSlot slot, Sample.DataType type) {
    SampleTrack track = resolveSampleTrack(slot);
    if (track == null) {
      return false;
    }
    for (Sample sample : track.getSamples()) {
      if (sample.visible && sample.getDataType() == type) {
        return true;
      }
    }
    return false;
  }

  private boolean hasAnyVisibleSample(TrackViewportRegistry.VisibleTrackSlot slot) {
    SampleTrack track = resolveSampleTrack(slot);
    if (track == null) {
      return false;
    }
    for (Sample sample : track.getSamples()) {
      if (sample.visible) {
        return true;
      }
    }
    return false;
  }

  /**
   * Draws reads for one BAM/CRAM sample below its coverage strip.
   * Coverage is already drawn by {@link CoverageDrawer}; this only handles
   * read rows, scroll, and read-group separators.
   */
  private void drawSampleReads(Sample sample, String chrom, int start, int end,
                                double sampleY, double sampleH, double coverageH,
                                boolean allowFetch) {
    if (sample.getDataType() != Sample.DataType.BAM) return;

    AlignmentFile bamFile = sample.getBamFile();
    if (bamFile == null || bamFile.isCoverageOnlyMode()) return;

    boolean isHoverStack      = (drawStack == ServiceRegistry.getInstance().getDrawStackManager().getHoverStack());
    boolean shouldShowLoading = bamFile.isLoading(drawStack) && (isHoverStack || !drawStack.nav.navigating);
    if (shouldShowLoading) drawReads.drawLoadingIndicator(sampleY, sampleH);

    String status = sample.getStatusMessage();
    if (status != null && !status.isEmpty()) {
      gc.setFill(Color.rgb(200, 200, 200, 0.9));
      gc.setFont(org.baseplayer.utils.AppFonts.getFont("System", javafx.scene.text.FontWeight.NORMAL, 11));
      gc.fillText(status, 10, sampleY + 15);
    }

    List<BAMRecord> reads = bamFile.getCachedReads(drawStack);
    if (reads == null || reads.isEmpty()) {
      if (!allowFetch) return;
      if (drawStack.nav.navigating && !isHoverStack) return;
      reads = bamFile.getReads(chrom, start, end, drawStack, true);
    }
    if (reads == null || reads.isEmpty()) return;

    ReadLayout layout = ReadLayout.compute(sampleY, sampleH, coverageH, bamFile, sample, drawStack);

    gc.setStroke(org.baseplayer.ui.theme.AppTheme.canvas().separator());
    gc.strokeLine(0, layout.readsY(), getWidth(), layout.readsY());

    if (layout.butterfly()) {
      double middleY = layout.readsY() + layout.readsH() / 2;
      gc.setStroke(DrawColors.ALLELE_SEPARATOR);
      gc.setLineWidth(1.5);
      gc.strokeLine(0, middleY, getWidth(), middleY);
      gc.setLineWidth(1.0);
      gc.setFont(org.baseplayer.utils.AppFonts.getFont("System", javafx.scene.text.FontWeight.BOLD, 9));
      if (layout.discordantSplit()) {
        gc.setFill(javafx.scene.paint.Color.web("#ee8888"));
        gc.fillText("Discordant/Split \u25B8", 4, middleY - 4);
        gc.setFill(javafx.scene.paint.Color.web("#88bbee"));
        gc.fillText("\u25C2 Concordant", 4, middleY + 11);
      } else if (layout.strandSplit()) {
        gc.setFill(DrawColors.READ_FORWARD);
        gc.fillText("Forward \u25B8", 4, middleY - 4);
        gc.setFill(DrawColors.READ_REVERSE);
        gc.fillText("\u25C2 Reverse", 4, middleY + 11);
      } else {
        gc.setFill(DrawColors.ALLELE_HP1_LABEL);
        gc.fillText("HP1", 4, middleY - 4);
        gc.setFill(DrawColors.ALLELE_HP2_LABEL);
        gc.fillText("HP2", 4, middleY + 11);
      }
    }

    Color fwdFill, revFill, fwdStroke, revStroke;
    ReadColorMode readColorMode = bamFile.getReadColorMode();
    if (sample.overlay) {
      fwdFill = DrawColors.OVERLAY_FORWARD;          revFill   = DrawColors.OVERLAY_REVERSE;
      fwdStroke = DrawColors.OVERLAY_FORWARD_STROKE; revStroke = DrawColors.OVERLAY_REVERSE_STROKE;
    } else {
      fwdFill = DrawColors.READ_FORWARD;             revFill   = DrawColors.READ_REVERSE;
      fwdStroke = DrawColors.READ_FORWARD_STROKE;    revStroke = DrawColors.READ_REVERSE_STROKE;
    }

    if (layout.butterfly()) {
      double middleY    = layout.readsY() + layout.readsH() / 2;
      double topClip    = sampleY + coverageH;
      double bottomClip = sampleY + sampleH;
      double w          = getWidth();
      int    hp2Start   = layout.hp2Start();

      // Pre-split reads into top/bottom halves in a single pass so each draw call
      // only iterates its own half (no double-work).
      List<BAMRecord> topReads    = new java.util.ArrayList<>(reads.size() / 2 + 1);
      List<BAMRecord> bottomReads = new java.util.ArrayList<>(reads.size() / 2 + 1);
      for (BAMRecord r : reads) {
        if (r.row < hp2Start) topReads.add(r);
        else                  bottomReads.add(r);
      }

      // Top half: clipTop/clipBottom bound it to [topClip, middleY].
      // DrawReads clamps each read's rect to these bounds (no gc.clip() — gc.clip is
      // very slow in JavaFX Canvas, especially combined with many fillRect calls).
      drawReads.draw(topReads, layout.readsY(), layout.readsH(), layout.readHeight(),
          layout.gap(), true, hp2Start, layout.scrollOffset(),
          layout.scrollOffsetTop(), layout.scrollOffsetBottom(),
          fwdFill, revFill, fwdStroke, revStroke, readColorMode, layout.methylation(), selectedRead,
          topClip, middleY, w);

      // Bottom half: clipped to [middleY, bottomClip].
      drawReads.draw(bottomReads, layout.readsY(), layout.readsH(), layout.readHeight(),
          layout.gap(), true, hp2Start, layout.scrollOffset(),
          layout.scrollOffsetTop(), layout.scrollOffsetBottom(),
          fwdFill, revFill, fwdStroke, revStroke, readColorMode, layout.methylation(), selectedRead,
          middleY, bottomClip, w);
    } else {
      drawReads.draw(reads, layout.readsY(), layout.readsH(), layout.readHeight(),
          layout.gap(), false, layout.hp2Start(), layout.scrollOffset(),
          layout.scrollOffsetTop(), layout.scrollOffsetBottom(),
          fwdFill, revFill, fwdStroke, revStroke, readColorMode, layout.methylation(), selectedRead,
          sampleY + coverageH, sampleY + sampleH, getWidth());
    }

    if (!layout.butterfly()) {
      Map<String, Integer> rgs = bamFile.getReadGroupStartRows(drawStack);
      if (rgs.size() > 1) drawReadGroupSeparators(rgs, layout.readsY(), layout.readHeight(),
                                                    layout.gap(), sampleY, sampleH);
    }

    drawReadScrollbars(layout, bamFile);
  }

  private void drawReadScrollbars(ReadLayout layout, AlignmentFile bamFile) {
    double rowPitch = Math.max(1.0, layout.readHeight() + layout.gap());
    double rightX = getWidth() - 2;

    if (!layout.butterfly()) {
      int rowCount = Math.max(0, layout.maxRow());
      double contentH = rowCount * rowPitch;
      drawReadScrollbar(bamFile, ReadScrollbarComponent.Section.NORMAL,
          rightX, layout.readsY(), layout.readsH(), contentH, layout.scrollOffset(), false);
      return;
    }

    int splitRow = Math.max(0, Math.min(layout.maxRow(), layout.hp2Start()));
    int topRows = splitRow;
    int bottomRows = Math.max(0, layout.maxRow() - splitRow);
    double halfH = layout.readsH() / 2.0;

    drawReadScrollbar(bamFile, ReadScrollbarComponent.Section.TOP,
        rightX, layout.readsY(), halfH, topRows * rowPitch, layout.scrollOffsetTop(), true);
    drawReadScrollbar(bamFile, ReadScrollbarComponent.Section.BOTTOM,
        rightX, layout.readsY() + halfH, halfH, bottomRows * rowPitch, layout.scrollOffsetBottom(), false);
  }

  private void drawReadScrollbar(AlignmentFile bamFile,
                                 ReadScrollbarComponent.Section section,
                                 double rightX,
                                 double y, double viewportH,
                                 double contentH, double scrollOffset, boolean inverted) {
    readScrollbarComponent.drawScrollbar(
        gc,
        bamFile,
        section,
        rightX,
        y,
        viewportH,
        contentH,
        scrollOffset,
        inverted,
        offset -> {
          switch (section) {
            case NORMAL -> bamFile.setReadScrollOffset(drawStack, offset);
            case TOP -> bamFile.setReadScrollOffsetTop(drawStack, offset);
            case BOTTOM -> bamFile.setReadScrollOffsetBottom(drawStack, offset);
          }
        });
  }

  /** Draws dashed separator lines and labels between consecutive read groups. */
  private void drawReadGroupSeparators(Map<String, Integer> rgStartRows,
                                        double readsY, double readHeight, double gap,
                                        double sampleY, double sampleH) {
    boolean first = true;
    for (Map.Entry<String, Integer> entry : rgStartRows.entrySet()) {
      if (first) { first = false; continue; }
      double sepY = readsY + entry.getValue() * (readHeight + gap) - gap - 1;
      if (sepY > readsY && sepY < sampleY + sampleH) {
        gc.setStroke(Color.rgb(100, 160, 200, 0.6));
        gc.setLineDashes(6, 3);
        gc.strokeLine(0, sepY, getWidth(), sepY);
        gc.setLineDashes();
        String label = entry.getKey().equals("__none__") ? "(no RG)" : entry.getKey();
        gc.setFill(Color.rgb(150, 200, 240, 0.9));
        gc.setFont(org.baseplayer.utils.AppFonts.getFont("System", javafx.scene.text.FontWeight.BOLD, 9));
        gc.fillText(label, 4, sepY + 10);
      }
    }
    Map.Entry<String, Integer> firstEntry = rgStartRows.entrySet().iterator().next();
    String firstLabel = firstEntry.getKey().equals("__none__") ? "(no RG)" : firstEntry.getKey();
    gc.setFill(Color.rgb(150, 200, 240, 0.9));
    gc.setFont(org.baseplayer.utils.AppFonts.getFont("System", javafx.scene.text.FontWeight.BOLD, 9));
    gc.fillText(firstLabel, 4, readsY + firstEntry.getValue() * (readHeight + gap) + 10);
  }

  // ── Hover hit-test and highlight ──────────────────────────────────────────────

  private BAMRecord findReadAt(double mx, double my) {
    if (sampleRegistry.getSampleTracks().isEmpty()) return null;
    // Match canDrawReadData: no hit-test when piles are not painted (zoom or short rows).
    if (!isWithinReadZoom() || !isSampleHeightEnoughForReads()) return null;

    double sampleH           = sampleRegistry.getSampleHeight();
    double coverageFractionH = Math.max(MIN_COVERAGE_HEIGHT,
        Math.min(MAX_COVERAGE_HEIGHT, sampleH * Settings.get().getCoverageFraction()));

    List<TrackViewportRegistry.VisibleTrackSlot> visibleSlots = sampleRegistry.getVisibleTrackSlotsForChecks();
    for (TrackViewportRegistry.VisibleTrackSlot visibleSlot : visibleSlots) {
      int slot = visibleSlot.slot();
      int i = visibleSlot.trackIndex();
      SampleTrack track = sampleRegistry.getSampleTracks().get(i);
      if (!track.isVisible()) continue;
      double sampleY = slot * sampleH - sampleRegistry.getScrollBarPosition();

      // Skip this track entirely if the mouse is outside its vertical bounds.
      if (my < sampleY || my >= sampleY + sampleH) continue;

      for (Sample sample : track.getSamples()) {
        if (!sample.visible || sample.getDataType() != Sample.DataType.BAM) continue;
        AlignmentFile bamFile = sample.getBamFile();
        if (bamFile == null) continue;
        List<BAMRecord> reads = bamFile.getCachedReads(drawStack);
        if (reads == null || reads.isEmpty()) continue;

        ReadLayout layout = ReadLayout.compute(sampleY, sampleH, coverageFractionH, bamFile, sample, drawStack);

        BAMRecord hit = drawReads.findAt(reads, mx, my, layout.readsY(), layout.readsH(),
            layout.readHeight(), layout.gap(), layout.butterfly(), layout.hp2Start(), layout.scrollOffset(),
            layout.scrollOffsetTop(), layout.scrollOffsetBottom());
        if (hit != null) return hit;
      }
    }
    return null;
  }

  /** Reactive-layer read/coverage/variant overlays — only called from {@link #restoreReactiveOverlays()}. */
  private void paintReadHighlightOverlays() {
    if (hoveredVariant != null) {
      drawVariantHoverHighlight(hoveredVariant);
    }
    if (isScrollbarOverrideActive()) {
      clearCrossStackTargetHighlight();
      MainController.releaseCrossStackMateArc(this);
      return;
    }

    CoverageHoverInfo coverageHover = findCoverageHoverInfo(lastMouseX, lastMouseY);
    boolean hasExternalLinkedRead = externalLinkedReadName != null && externalLinkedOwner != null;

    if (!isSampleHeightEnoughForReads()) {
      // Short rows: neither reads nor coverage are painted.
      hoveredRead = null;
      clearCrossStackTargetHighlight();
      MainController.releaseCrossStackMateArc(this);
      return;
    }
    if (!isWithinReadZoom()) {
      // Coverage-only zoom: drop read highlights; coverage hover may remain.
      hoveredRead = null;
      clearCrossStackTargetHighlight();
      MainController.releaseCrossStackMateArc(this);
      if (coverageHover != null) {
        drawCoverageHover(coverageHover, lastMouseX, lastMouseY);
      }
      return;
    }
    if (selectedRead == null && hoveredRead == null && !hasExternalLinkedRead
        && coverageHover == null && hoveredVariant == null) {
      clearCrossStackTargetHighlight();
      MainController.releaseCrossStackMateArc(this);
      return;
    }

    boolean selectedCrossStackLinkDrawn = false;

    double sampleH           = sampleRegistry.getSampleHeight();
    double coverageFractionH = Math.max(MIN_COVERAGE_HEIGHT,
        Math.min(MAX_COVERAGE_HEIGHT, sampleH * Settings.get().getCoverageFraction()));

    List<TrackViewportRegistry.VisibleTrackSlot> visibleSlots = sampleRegistry.getVisibleTrackSlotsForChecks();
    for (TrackViewportRegistry.VisibleTrackSlot visibleSlot : visibleSlots) {
      int slot = visibleSlot.slot();
      int i = visibleSlot.trackIndex();
      SampleTrack track = sampleRegistry.getSampleTracks().get(i);
      if (!track.isVisible()) continue;
      double sampleY = slot * sampleH - sampleRegistry.getScrollBarPosition();

      for (Sample sample : track.getSamples()) {
        if (!sample.visible || sample.getDataType() != Sample.DataType.BAM) continue;
        AlignmentFile bamFile = sample.getBamFile();
        if (bamFile == null) continue;
        List<BAMRecord> reads = bamFile.getCachedReads(drawStack);
        if (reads == null || reads.isEmpty()) continue;

        ReadLayout layout = ReadLayout.compute(sampleY, sampleH, coverageFractionH, bamFile, sample, drawStack);
        double clipTop = sampleY + coverageFractionH;
        double clipBottom = sampleY + sampleH;
        double canvasW = getWidth();

        // ── Selected read: dashed mate link + split-read arcs ─────────────────
        if (selectedRead != null && reads.contains(selectedRead) && selectedRead.readName != null) {
          double selectedY = drawReads.calcReadScreenY(selectedRead, layout.readsY(), layout.readsH(),
              layout.readHeight(), layout.gap(), layout.butterfly(), layout.hp2Start(),
              layout.scrollOffset(), layout.scrollOffsetTop(), layout.scrollOffsetBottom());
          double selectedH = layout.readHeight() >= 3 ? layout.readHeight() - layout.gap() : layout.readHeight();
          double selectedAnchorX = drawReads.calcReadArcAnchorX(selectedRead);
          double selectedMidY    = selectedY + selectedH * 0.5;

          // First try cross-stack connector for the paired-end mate (uses matePos/mateRefID).
          // Prefer split-read cross-stack links (SA tag, blue) over matepair links (orange).
          if (!selectedCrossStackLinkDrawn && drawSplitConnectorToOtherSplit(selectedRead, selectedY, selectedH)) {
            selectedCrossStackLinkDrawn = true;
          }
          // Fall back to paired-end mate cross-stack connector.
          if (!selectedCrossStackLinkDrawn && drawMateConnectorToOtherSplit(selectedRead, selectedY, selectedH)) {
            selectedCrossStackLinkDrawn = true;
          }

          // On-screen arcs to every visible related read.
          // Blue if either endpoint is a supplementary (split-read connection).
          // Yellow if both ends are non-supplementary (paired-end mate).
          for (BAMRecord r : reads) {
            if (r == selectedRead || !selectedRead.readName.equals(r.readName)) continue;
            Color arcColor = (r.isSupplementary() || selectedRead.isSupplementary())
                ? Color.rgb(80, 160, 255, 0.95)
                : Color.rgb(255, 210, 80, 0.95);
            double rY = drawReads.calcReadScreenY(r, layout.readsY(), layout.readsH(),
                layout.readHeight(), layout.gap(), layout.butterfly(), layout.hp2Start(),
                layout.scrollOffset(), layout.scrollOffsetTop(), layout.scrollOffsetBottom());
            double rH = layout.readHeight() >= 3 ? layout.readHeight() - layout.gap() : layout.readHeight();
            drawDashedArc(selectedAnchorX, selectedMidY,
                drawReads.calcReadArcAnchorX(r), rY + rH * 0.5, arcColor);
          }

          // Intra-read arcs: between consecutive parts of the same read.
          // For spliced reads (CIGAR N ops): arcs over each intron gap.
          // For any read with an SA tag: arcs to each split-part position on the same
          // chromosome that lies outside the current viewport (on-screen parts are
          // covered by the readName loop above).
          Color splitArcColor = Color.rgb(80, 160, 255, 0.95);

          double[] exonMidXs = drawReads.getExonMidXs(selectedRead);
          if (exonMidXs.length > 1) {
            for (int ei = 0; ei < exonMidXs.length - 1; ei++) {
              drawDashedArc(exonMidXs[ei], selectedMidY, exonMidXs[ei + 1], selectedMidY, splitArcColor);
            }
          }

          // SA-tag arcs: off-screen split parts on the same chromosome.
          if (selectedRead.saTag != null && !selectedRead.saTag.isEmpty()) {
            String viewChrom = normalizeChrom(drawStack.getChromosome() != null ? drawStack.getChromosome() : "");
            for (String saEntry : selectedRead.saTag.split(";")) {
              if (saEntry.isEmpty()) continue;
              String[] f = saEntry.split(",");
              if (f.length < 2) continue;
              if (!normalizeChrom(f[0]).equals(viewChrom)) continue;
              int saPos;
              try { saPos = Integer.parseInt(f[1]); } catch (NumberFormatException e) { continue; }
              // Skip positions inside the current viewport — on-screen supplementary reads
              // are handled by the readName loop above with the correct row Y.
              if (saPos >= drawStack.getViewStart() && saPos <= drawStack.getViewEnd()) continue;
              double saScreenX = (saPos - drawStack.getViewStart()) * drawStack.getPixelSize();
              saScreenX = Math.max(4, Math.min(getWidth() - 4, saScreenX));
              drawDashedArc(selectedAnchorX, selectedMidY, saScreenX, selectedMidY, splitArcColor);
            }
          }
        }

        // ── Hovered read: standard white outline + mate highlights ────────────
        if (hoveredRead != null && reads.contains(hoveredRead)) {
          drawReads.drawHighlight(reactiveGc, hoveredRead, layout.readsY(), layout.readsH(),
              layout.readHeight(), layout.gap(), layout.butterfly(), layout.hp2Start(),
              layout.scrollOffset(), layout.scrollOffsetTop(), layout.scrollOffsetBottom(),
              clipTop, clipBottom, canvasW);

          if (hoveredRead.readName != null) {
            for (BAMRecord related : reads) {
              if (related == hoveredRead) continue;
              if (!hoveredRead.readName.equals(related.readName)) continue;
              // Yellow outline for paired-end mate; blue for supplementary split parts
              Color outlineColor = related.isSupplementary()
                  ? Color.rgb(80, 160, 255, 0.95)
                  : Color.color(1.0, 0.85, 0.0);
              drawReads.drawHighlightColored(reactiveGc, related, layout.readsY(), layout.readsH(),
                  layout.readHeight(), layout.gap(), layout.butterfly(), layout.hp2Start(),
                  layout.scrollOffset(), layout.scrollOffsetTop(), layout.scrollOffsetBottom(),
                  clipTop, clipBottom, canvasW, outlineColor);
            }
          }

          // Per-base tooltip for whichever read is under the cursor
          if (lastMouseX >= 0 && drawStack.getPixelSize() >= 6) {
            // Find screen Y of this read for the base highlight
            double readY = drawReads.calcReadScreenY(hoveredRead, layout.readsY(), layout.readsH(),
                layout.readHeight(), layout.gap(), layout.butterfly(), layout.hp2Start(),
                layout.scrollOffset(), layout.scrollOffsetTop(), layout.scrollOffsetBottom());
            double readH = layout.readHeight() >= 3 ? layout.readHeight() - layout.gap() : layout.readHeight();
            drawBaseHighlight(hoveredRead, lastMouseX, readY, readH);
            drawBaseTooltip(hoveredRead, lastMouseX, lastMouseY, bamFile.getReadColorMode());
          }
        }

        // ── Cross-stack linked read propagated from another stack ─────────────
        if (hasExternalLinkedRead) {
          for (BAMRecord related : reads) {
            if (externalLinkedReadName.equals(related.readName)) {
              drawReads.drawHighlightColored(reactiveGc, related, layout.readsY(), layout.readsH(),
                  layout.readHeight(), layout.gap(), layout.butterfly(), layout.hp2Start(),
                  layout.scrollOffset(), layout.scrollOffsetTop(), layout.scrollOffsetBottom(),
                  clipTop, clipBottom, canvasW, Color.rgb(255, 190, 90, 0.95));
            }
          }
        }
      }
    }

    if (!selectedCrossStackLinkDrawn) {
      clearCrossStackTargetHighlight();
      MainController.releaseCrossStackMateArc(this);
    }

    if (coverageHover != null) {
      drawCoverageHover(coverageHover, lastMouseX, lastMouseY);
    }
  }

  private boolean hasCoverageHoverTarget(double mx, double my) {
    if (isScrollbarOverrideActive()) return false;
    return findCoverageHoverInfo(mx, my) != null;
  }

  /**
   * True when the pointer is in the upper coverage band of a visible BAM sample.
   * Used to suppress VCF variant hover/click while coverage owns that region.
   */
  private boolean isMouseInCoverageSection(double mx, double my) {
    if (isScrollbarOverrideActive()) return false;
    if (mx < 0 || my < 0) return false;
    if (!canDrawCoverageData()) return false;

    double sampleH = sampleRegistry.getSampleHeight();
    if (sampleH <= 0) return false;
    boolean coverageOnly = isCoverageOnlyLayout();
    double coverageFractionH = Math.max(MIN_COVERAGE_HEIGHT,
        Math.min(MAX_COVERAGE_HEIGHT, sampleH * Settings.get().getCoverageFraction()));
    double covH = coverageOnly ? sampleH : coverageFractionH;

    List<TrackViewportRegistry.VisibleTrackSlot> visibleSlots = sampleRegistry.getVisibleTrackSlotsForChecks();
    for (TrackViewportRegistry.VisibleTrackSlot visibleSlot : visibleSlots) {
      int slot = visibleSlot.slot();
      SampleTrack track = sampleRegistry.getSampleTracks().get(visibleSlot.trackIndex());
      if (!track.isVisible()) continue;

      boolean hasBam = false;
      for (Sample sample : track.getSamples()) {
        if (sample.visible && sample.getDataType() == Sample.DataType.BAM) {
          hasBam = true;
          break;
        }
      }
      if (!hasBam) continue;

      double sampleY = slot * sampleH - sampleRegistry.getScrollBarPosition();
      if (my >= sampleY && my < sampleY + covH) {
        return true;
      }
    }
    return false;
  }

  /**
   * Stable coverage-hover identity for mouse-move short-circuiting.
   * Does not allocate tooltip payloads — only sample index + pixel column.
   */
  private long coverageHoverKey(double mx, double my) {
    if (isScrollbarOverrideActive() || mx < 0 || my < 0) {
      return -1L;
    }
    // Match canDrawCoverageData — ignore stale rows when coverage is not painted.
    if (!canDrawCoverageData()) {
      return -1L;
    }
    if (!coverageDrawer.hasData()) {
      return -1L;
    }
    int genomicPos = (int) Math.floor(drawStack.getViewStart() + mx * drawStack.scale);
    int px = (int) Math.floor(chromPosToScreenPos.apply((double) genomicPos));
    if (px < 0 || px >= (int) Math.ceil(getWidth())) {
      return -1L;
    }

    double sampleH = sampleRegistry.getSampleHeight();
    boolean coverageOnly = isCoverageOnlyLayout();
    double coverageFractionH = Math.max(MIN_COVERAGE_HEIGHT,
        Math.min(MAX_COVERAGE_HEIGHT, sampleH * Settings.get().getCoverageFraction()));
    double covH = coverageOnly ? sampleH : coverageFractionH;

    List<TrackViewportRegistry.VisibleTrackSlot> visibleSlots =
        sampleRegistry.getVisibleTrackSlotsForChecks();
    for (TrackViewportRegistry.VisibleTrackSlot visibleSlot : visibleSlots) {
      int slot = visibleSlot.slot();
      int i = visibleSlot.trackIndex();
      SampleTrack track = sampleRegistry.getSampleTracks().get(i);
      if (!track.isVisible()) {
        continue;
      }
      double sampleY = slot * sampleH - sampleRegistry.getScrollBarPosition();
      if (my < sampleY || my >= sampleY + covH) {
        continue;
      }
      for (Sample sample : track.getSamples()) {
        if (!sample.visible || sample.getDataType() != Sample.DataType.BAM) {
          continue;
        }
        CoverageDrawer.SampleRow row = coverageDrawer.getRow(sample);
        if (row == null || px >= row.coverage.length) {
          continue;
        }
        double cov = row.coverage[px];
        if (cov < 0.5) {
          continue;
        }
        double scale = row.maxCoverage > 0 ? (covH - 14) / row.maxCoverage : 0;
        if (scale <= 0) {
          continue;
        }
        double covBarH = Math.max(1.5, cov * scale);
        double covBottom = sampleY + covH - 1;
        double covBarTop = covBottom - covBarH;
        if (my < covBarTop || my > covBottom) {
          continue;
        }
        int sampleIndex = row.sampleIndex;
        return (((long) sampleIndex) << 32) | (px & 0xffffffffL);
      }
    }
    return -1L;
  }

  private CoverageHoverInfo findCoverageHoverInfo(double mx, double my) {
    if (isScrollbarOverrideActive()) return null;
    if (mx < 0 || my < 0) return null;
    // Match canDrawCoverageData — ignore stale rows when coverage is not painted.
    if (!canDrawCoverageData()) return null;
    if (!coverageDrawer.hasData()) return null;

    int genomicPos = (int) Math.floor(drawStack.getViewStart() + mx * drawStack.scale);
    int px = (int) Math.floor(chromPosToScreenPos.apply((double) genomicPos));
    if (px < 0 || px >= (int) Math.ceil(getWidth())) return null;

    double sampleH = sampleRegistry.getSampleHeight();
    boolean coverageOnly = isCoverageOnlyLayout();
    double coverageFractionH = Math.max(MIN_COVERAGE_HEIGHT,
        Math.min(MAX_COVERAGE_HEIGHT, sampleH * Settings.get().getCoverageFraction()));
    double covH = coverageOnly ? sampleH : coverageFractionH;

    CoverageHoverInfo best = null;
    double bestCov = -1;
     List<TrackViewportRegistry.VisibleTrackSlot> visibleSlots = sampleRegistry.getVisibleTrackSlotsForChecks();
      for (TrackViewportRegistry.VisibleTrackSlot visibleSlot : visibleSlots) {
      int slot = visibleSlot.slot();
      int i = visibleSlot.trackIndex();
      SampleTrack track = sampleRegistry.getSampleTracks().get(i);
      if (!track.isVisible()) continue;

      double sampleY = slot * sampleH - sampleRegistry.getScrollBarPosition();
      if (my < sampleY || my >= sampleY + covH) continue;

      for (Sample sample : track.getSamples()) {
        if (!sample.visible || sample.getDataType() != Sample.DataType.BAM) continue;
        CoverageDrawer.SampleRow row = coverageDrawer.getRow(sample);
        if (row == null || px >= row.coverage.length) continue;

        double cov = row.coverage[px];
        if (cov < 0.5) continue;
        double scale = row.maxCoverage > 0 ? (covH - 14) / row.maxCoverage : 0;
        if (scale <= 0) continue;
        double covBarH = Math.max(1.5, cov * scale);
        double covBottom = sampleY + covH - 1;
        double covBarTop = covBottom - covBarH;
        if (my < covBarTop || my > covBottom) continue;

        // Collect signal data if available
        double signalAvg = 0, signalMin = 0, signalMax = 0;
        int signalCount = row.signalCount != null ? row.signalCount[px] : 0;
        if (signalCount > 0) {
          signalAvg = row.signalSum[px] / signalCount;
          signalMin = row.signalMin[px];
          signalMax = row.signalMax[px];
        }

        // Collect modification data if available
        java.util.Map<Character, Double> modCounts = new java.util.HashMap<>();
        java.util.Map<Character, Double> modAvgProbs = new java.util.HashMap<>();
        if (row.modTypeCounts != null) {
          for (java.util.Map.Entry<Character, double[]> entry : row.modTypeCounts.entrySet()) {
            char modKey = entry.getKey();
            double count = entry.getValue()[px];
            if (count > 0) {
              modCounts.put(modKey, count);
              double[] probSums = row.modTypeProbSums.get(modKey);
              double avgProb = probSums[px] / count;
              modAvgProbs.put(modKey, avgProb);
            }
          }
        }

        CoverageHoverInfo info = new CoverageHoverInfo(
            row,
            sampleY,
            covH,
            covBottom,
            genomicPos,
            px,
            cov,
            row.strandCovFwd(px),
            row.strandCovRev(px),
            row.mmA[px],
            row.mmC[px],
            row.mmG[px],
            row.mmT[px],
            row.strandMm(row.mmAFwd, px),
            row.strandMm(row.mmARev, px),
            row.strandMm(row.mmCFwd, px),
            row.strandMm(row.mmCRev, px),
            row.strandMm(row.mmGFwd, px),
            row.strandMm(row.mmGRev, px),
            row.strandMm(row.mmTFwd, px),
            row.strandMm(row.mmTRev, px),
            signalAvg,
            signalMin,
            signalMax,
            signalCount,
            modCounts,
            modAvgProbs);
        if (best == null || cov > bestCov) {
          best = info;
          bestCov = cov;
        }
      }
    }
    return best;
  }

  private boolean isScrollbarOverrideActive() {
    return readScrollbarComponent.hasHoverOrDrag() || readScrollbarComponent.isOver(lastMouseX, lastMouseY);
  }

  private void drawCoverageHover(CoverageHoverInfo hover, double mx, double my) {
    if (hover == null) return;

    double scale = hover.row().maxCoverage > 0
        ? (hover.coverageHeight() - 14) / hover.row().maxCoverage
        : 0;
    double covBarH = Math.max(1.5, hover.coverage() * scale);
    double covBarTop = hover.coverageBottom() - covBarH;
    double bw = Math.max(1.0, drawStack.getPixelSize());
    double bx = (hover.genomicPos() - drawStack.getViewStart()) * drawStack.getPixelSize();

    reactiveGc.setStroke(Color.WHITE);
    reactiveGc.setLineWidth(1.3);
    reactiveGc.strokeRect(bx + 0.5, covBarTop - 1, Math.max(1.0, bw) - 1, covBarH + 2);
    reactiveGc.setLineWidth(1.0);

    drawCoverageTooltip(hover, mx, my);
  }

  private void drawCoverageTooltip(CoverageHoverInfo hover, double mx, double my) {
    List<TooltipLine> lines = new ArrayList<>();
    String chrom = drawStack.getChromosome() != null ? drawStack.getChromosome() : "";
    int covRounded = (int) Math.round(hover.coverage());
    int covFwd = (int) Math.round(hover.coverageFwd());
    int covRev = (int) Math.round(hover.coverageRev());
    lines.add(new TooltipLine(
        chrom + ":" + hover.genomicPos() + "  cov=" + covRounded, Color.WHITE, true));
    if (covFwd + covRev > 0) {
      lines.add(new TooltipLine(
          String.format(Locale.ROOT, "strand  \u25B8%d  \u25C2%d", covFwd, covRev),
          Color.rgb(200, 200, 200)));
    }

    // Determine active color mode and data type
    ReadColorMode colorMode = hover.row().sample.getBamFile() != null
        ? hover.row().sample.getBamFile().getReadColorMode()
        : ReadColorMode.STRAND;
    CoverageDataType dataType = colorMode.getDataType();

    char refBase = '?';
    ReferenceGenomeService refSvc = ServiceRegistry.getInstance().getReferenceGenomeService();
    if (refSvc.hasGenome()) {
      String ref = refSvc.getBases(drawStack.getChromosome(), hover.genomicPos(), hover.genomicPos());
      if (ref != null && ref.length() == 1) {
        refBase = Character.toUpperCase(ref.charAt(0));
        lines.add(new TooltipLine("ref=" + refBase, Color.rgb(210, 210, 210)));
      }
    }

    AltCount dominantAlt = null;

    if ((dataType == CoverageDataType.SIGNAL || dataType == CoverageDataType.QUALITY)
        && hover.signalCount() > 0) {
      String modeLabel = colorMode.getLabel();
      lines.add(new TooltipLine(
          String.format(Locale.ROOT, "%s avg: %.1f", modeLabel, hover.signalAvg()), Color.WHITE));
      lines.add(new TooltipLine(
          String.format(Locale.ROOT, "min: %.1f, max: %.1f", hover.signalMin(), hover.signalMax()),
          Color.WHITE));
      lines.add(new TooltipLine(
          String.format(Locale.ROOT, "samples: %d", hover.signalCount()), Color.WHITE));
    } else if (dataType == CoverageDataType.MODIFICATION && !hover.modTypeCounts().isEmpty()) {
      lines.add(new TooltipLine("Base modifications:", Color.rgb(210, 210, 210)));
      List<java.util.Map.Entry<Character, Double>> modEntries = new ArrayList<>(hover.modTypeCounts().entrySet());
      modEntries.sort(Comparator.comparingDouble(java.util.Map.Entry<Character, Double>::getValue).reversed());

      for (java.util.Map.Entry<Character, Double> entry : modEntries) {
        char modKey = entry.getKey();
        double count = entry.getValue();
        double avgProb = hover.modTypeAvgProbs().getOrDefault(modKey, 0.0);
        String modName = getModificationName(modKey);
        double af = hover.coverage() > 0 ? count / hover.coverage() : 0;
        lines.add(new TooltipLine(String.format(Locale.ROOT, "%s: %.0f (%.1f%%, p=%.2f)",
            modName, count, af * 100.0, avgProb), Color.WHITE));
      }
    } else {
      double cov = Math.max(0.0, hover.coverage());
      List<AltCount> alts = new ArrayList<>(4);
      if (hover.mmA() > 0) alts.add(new AltCount('A', hover.mmA(), hover.mmAFwd(), hover.mmARev()));
      if (hover.mmC() > 0) alts.add(new AltCount('C', hover.mmC(), hover.mmCFwd(), hover.mmCRev()));
      if (hover.mmG() > 0) alts.add(new AltCount('G', hover.mmG(), hover.mmGFwd(), hover.mmGRev()));
      if (hover.mmT() > 0) alts.add(new AltCount('T', hover.mmT(), hover.mmTFwd(), hover.mmTRev()));
      alts.sort(Comparator.comparingDouble(AltCount::count).reversed());

      if (alts.isEmpty()) {
        lines.add(new TooltipLine("No mismatches", Color.rgb(180, 180, 180)));
      } else {
        dominantAlt = alts.get(0);
        for (AltCount alt : alts) {
          double af = cov > 0 ? alt.count() / cov : 0;
          String change = (refBase == '?')
              ? ("alt " + alt.altBase())
              : (refBase + ">" + alt.altBase());
          Color alleleColor = mismatchColor(alt.altBase());
          lines.add(new TooltipLine(String.format(Locale.ROOT, "%s  %.0f (%.1f%%)",
              change, alt.count(), af * 100.0), alleleColor, true));

          int fwd = (int) Math.round(alt.fwd());
          int rev = (int) Math.round(alt.rev());
          if (fwd + rev > 0) {
            StrandReliability reliability = classifyStrandReliability(fwd, rev);
            lines.add(new TooltipLine(
                String.format(Locale.ROOT, "  \u25B8%d  \u25C2%d  %s  %s",
                    fwd, rev, strandBalanceBar(fwd, rev), reliabilityLabel(reliability)),
                reliabilityColor(reliability)));
          }
        }
        String aaChange = computeAaChangeAtPosition(hover.genomicPos(), dominantAlt.altBase());
        if (aaChange != null) {
          lines.add(new TooltipLine("AA: " + aaChange, Color.rgb(255, 220, 120)));
        }
      }
    }

    reactiveGc.setFont(AppFonts.getFont("System", FontWeight.BOLD, 11));
    double padX = 6;
    double padY = 4;
    double lineH = 15;
    double barReserve = dominantAlt != null ? 10 : 0;
    int maxLen = 0;
    for (TooltipLine line : lines) {
      maxLen = Math.max(maxLen, line.text().length());
    }
    double boxW = Math.max(120, maxLen * 7.0 + 2 * padX + 8);
    double boxH = lines.size() * lineH + 2 * padY + barReserve;
    double bx = mx + 12;
    double by = my + 12;
    if (bx + boxW > getWidth()) bx = mx - boxW - 8;
    if (by + boxH > getHeight()) by = my - boxH - 8;

    Color borderColor = Color.rgb(230, 230, 230, 0.95);
    if (dominantAlt != null) {
      StrandReliability top = classifyStrandReliability(
          (int) Math.round(dominantAlt.fwd()), (int) Math.round(dominantAlt.rev()));
      borderColor = reliabilityColor(top);
    }

    reactiveGc.setFill(Color.rgb(20, 20, 20, 0.90));
    reactiveGc.fillRect(bx, by, boxW, boxH);
    reactiveGc.setStroke(borderColor);
    reactiveGc.setLineWidth(1.5);
    reactiveGc.strokeRect(bx + 0.5, by + 0.5, boxW - 1, boxH - 1);
    reactiveGc.setLineWidth(1.0);

    double contentTop = by + padY;
    if (dominantAlt != null && dominantAlt.fwd() + dominantAlt.rev() > 0) {
      drawStrandReliabilityBar(bx + padX, contentTop, boxW - 2 * padX, 5,
          dominantAlt.fwd(), dominantAlt.rev());
      contentTop += barReserve;
    }

    for (int i = 0; i < lines.size(); i++) {
      TooltipLine line = lines.get(i);
      reactiveGc.setFont(AppFonts.getFont("System",
          line.bold() ? FontWeight.BOLD : FontWeight.NORMAL, 11));
      reactiveGc.setFill(line.color());
      reactiveGc.fillText(line.text(), bx + padX, contentTop + (i + 1) * lineH - 3);
    }
  }

  private static Color mismatchColor(char base) {
    return switch (Character.toUpperCase(base)) {
      case 'A' -> DrawColors.MISMATCH_A;
      case 'C' -> DrawColors.MISMATCH_C;
      case 'G' -> DrawColors.MISMATCH_G;
      case 'T' -> DrawColors.MISMATCH_T;
      default -> DrawColors.MISMATCH_OTHER;
    };
  }

  private static StrandReliability classifyStrandReliability(int fwd, int rev) {
    int total = fwd + rev;
    if (total <= 0) return StrandReliability.UNKNOWN;
    if (fwd == 0 || rev == 0) {
      return total >= 3 ? StrandReliability.STRAND_BIAS : StrandReliability.WEAK_STRAND;
    }
    double minorityFrac = Math.min(fwd, rev) / (double) total;
    if (minorityFrac < 0.15 && total >= 8) return StrandReliability.STRAND_BIAS;
    if (minorityFrac < 0.25) return StrandReliability.WEAK_STRAND;
    return StrandReliability.BALANCED;
  }

  private static String reliabilityLabel(StrandReliability reliability) {
    return switch (reliability) {
      case BALANCED -> "OK";
      case WEAK_STRAND -> "weak";
      case STRAND_BIAS -> "bias";
      case UNKNOWN -> "";
    };
  }

  private static Color reliabilityColor(StrandReliability reliability) {
    return switch (reliability) {
      case BALANCED -> Color.rgb(120, 210, 130);
      case WEAK_STRAND -> Color.rgb(230, 190, 80);
      case STRAND_BIAS -> Color.rgb(230, 110, 100);
      case UNKNOWN -> Color.rgb(200, 200, 200);
    };
  }

  /** Compact unicode bar showing forward vs reverse allele support. */
  private static String strandBalanceBar(int fwd, int rev) {
    int total = fwd + rev;
    if (total <= 0) return "";
    int cells = 8;
    int fwdCells = (int) Math.round(cells * (fwd / (double) total));
    fwdCells = Math.max(0, Math.min(cells, fwdCells));
    int revCells = cells - fwdCells;
    return "\u25A0".repeat(fwdCells) + "\u25A1".repeat(revCells);
  }

  private void drawStrandReliabilityBar(double x, double y, double width, double height,
                                        double fwd, double rev) {
    double total = fwd + rev;
    if (total <= 0 || width <= 0) return;
    double fwdW = width * (fwd / total);
    double revW = width - fwdW;
    reactiveGc.setFill(DrawColors.READ_FORWARD);
    reactiveGc.fillRect(x, y, Math.max(0, fwdW), height);
    reactiveGc.setFill(DrawColors.READ_REVERSE);
    reactiveGc.fillRect(x + fwdW, y, Math.max(0, revW), height);
    reactiveGc.setStroke(Color.rgb(240, 240, 240, 0.7));
    reactiveGc.strokeRect(x + 0.5, y + 0.5, width - 1, height - 1);
  }

  private boolean setExternalMateHighlightFrom(TrackBodyCanvas owner, String readName) {
    if (owner == null || readName == null || readName.isEmpty()) return false;
    boolean changed = owner != externalLinkedOwner || !readName.equals(externalLinkedReadName);
    externalLinkedOwner = owner;
    externalLinkedReadName = readName;
    return changed;
  }

  private boolean clearExternalMateHighlightFrom(TrackBodyCanvas owner) {
    if (owner != null && owner == externalLinkedOwner) {
      externalLinkedOwner = null;
      externalLinkedReadName = null;
      return true;
    }
    return false;
  }

  private void clearCrossStackTargetHighlight() {
    if (lastCrossStackTargetCanvas != null) {
      boolean changed = lastCrossStackTargetCanvas.clearExternalMateHighlightFrom(this);
      lastCrossStackTargetCanvas = null;
      if (changed) {
        update.set(!update.get());
      }
    }
  }

  /** Returns target-stack anchor point (x,y in target canvas coordinates) for selected readName. */
  private Point2D findCrossStackReadAnchor(TrackBodyCanvas targetCanvas, BAMRecord selected, int preferredPos) {
    if (selected.readName == null || selected.readName.isEmpty()) return null;

    double sampleH = targetCanvas.sampleRegistry.getSampleHeight();
    double coverageFractionH = Math.max(MIN_COVERAGE_HEIGHT,
        Math.min(MAX_COVERAGE_HEIGHT, sampleH * Settings.get().getCoverageFraction()));

    BAMRecord best = null;
    ReadLayout bestLayout = null;
    double bestSampleY = 0;
    double bestDist = Double.MAX_VALUE;

    List<TrackViewportRegistry.VisibleTrackSlot> targetVisibleSlots = targetCanvas.sampleRegistry.getVisibleTrackSlotsForChecks();
     for (TrackViewportRegistry.VisibleTrackSlot visibleSlot : targetVisibleSlots) {
      int slot = visibleSlot.slot();
      int i = visibleSlot.trackIndex();
      SampleTrack track = targetCanvas.sampleRegistry.getSampleTracks().get(i);
      if (!track.isVisible()) continue;
      double sampleY = slot * sampleH - targetCanvas.sampleRegistry.getScrollBarPosition();

      for (Sample sample : track.getSamples()) {
        if (!sample.visible || sample.getDataType() != Sample.DataType.BAM) continue;
        AlignmentFile bamFile = sample.getBamFile();
        if (bamFile == null) continue;
        List<BAMRecord> reads = bamFile.getCachedReads(targetCanvas.drawStack);
        if (reads == null || reads.isEmpty()) continue;

        ReadLayout layout = ReadLayout.compute(sampleY, sampleH, coverageFractionH,
            bamFile, sample, targetCanvas.drawStack);

        for (BAMRecord r : reads) {
          if (!selected.readName.equals(r.readName)) continue;
          double mid = (r.pos + r.end) * 0.5;
          double dist = Math.abs(mid - preferredPos);
          if (dist < bestDist) {
            bestDist = dist;
            best = r;
            bestLayout = layout;
            bestSampleY = sampleY;
          }
        }
      }
    }

    if (best == null || bestLayout == null) return null;

    double x = targetCanvas.drawReads.calcReadArcAnchorX(best);
    x = Math.max(2.0, Math.min(targetCanvas.getWidth() - 2.0, x));

    double y = targetCanvas.drawReads.calcReadScreenY(best, bestLayout.readsY(), bestLayout.readsH(),
        bestLayout.readHeight(), bestLayout.gap(), bestLayout.butterfly(), bestLayout.hp2Start(),
        bestLayout.scrollOffset(), bestLayout.scrollOffsetTop(), bestLayout.scrollOffsetBottom());
    double h = bestLayout.readHeight() >= 3 ? bestLayout.readHeight() - bestLayout.gap() : bestLayout.readHeight();
    double cy = y + h * 0.5;
    cy = Math.max(bestSampleY + coverageFractionH + 2.0, Math.min(bestSampleY + sampleH - 2.0, cy));

    return new Point2D(x, cy);
  }

  /**
   * Draw dashed blue connector from selected read to a supplementary split part
   * that is visible in another stack panel (resolved from SA tag).
   */
  private boolean drawSplitConnectorToOtherSplit(BAMRecord selected, double selectedY, double selectedH) {
    if (selected.readName == null || selected.readName.isEmpty()) return false;
    if (selected.saTag == null || selected.saTag.isEmpty()) return false;

    List<DrawStack> stacks = drawStackManager.getStacks();
    int thisIdx = stacks.indexOf(drawStack);
    if (thisIdx < 0) return false;

    DrawStack targetStack = null;
    int targetPos = -1;

    outer:
    for (String saEntry : selected.saTag.split(";")) {
      if (saEntry == null || saEntry.isEmpty()) continue;
      String[] f = saEntry.split(",");
      if (f.length < 2) continue;

      String saChrom = normalizeChrom(f[0]);
      int saPos;
      try {
        saPos = Integer.parseInt(f[1]);
      } catch (NumberFormatException e) {
        continue;
      }

      for (int i = 0; i < stacks.size(); i++) {
        if (i == thisIdx) continue;
        DrawStack ds = stacks.get(i);
        if (ds == null || ds.sampleTrackCanvas == null) continue;
        if (!normalizeChrom(ds.getChromosome()).equals(saChrom)) continue;
        if (saPos < ds.getViewStart() || saPos > ds.getViewEnd()) continue;
        targetStack = ds;
        targetPos = saPos;
        break outer;
      }
    }

    if (targetStack == null || targetPos < 0 || targetStack.sampleTrackCanvas == null) return false;

    TrackBodyCanvas targetCanvas = targetStack.sampleTrackCanvas;
    if (lastCrossStackTargetCanvas != null && lastCrossStackTargetCanvas != targetCanvas) {
      boolean cleared = lastCrossStackTargetCanvas.clearExternalMateHighlightFrom(this);
      if (cleared) update.set(!update.get());
    }
    boolean changed = targetCanvas.setExternalMateHighlightFrom(this, selected.readName);
    lastCrossStackTargetCanvas = targetCanvas;
    if (changed) update.set(!update.get());

    double x1 = drawReads.calcReadArcAnchorX(selected);
    double y1 = selectedY + selectedH * 0.5;

    Point2D targetAnchor = findCrossStackReadAnchor(targetCanvas, selected, targetPos);
    double targetX;
    double targetY;
    if (targetAnchor != null) {
      targetX = targetAnchor.getX();
      targetY = targetAnchor.getY();
    } else {
      targetX = (targetPos - targetStack.getViewStart()) * targetStack.getPixelSize();
      targetX = Math.max(2.0, Math.min(targetCanvas.getWidth() - 2.0, targetX));
      Point2D sourceScene = localToScene(x1, y1);
      if (sourceScene == null) return false;
      Point2D targetLocalYPoint = targetCanvas.sceneToLocal(sourceScene);
      if (targetLocalYPoint == null || !Double.isFinite(targetLocalYPoint.getY())) return false;
      targetY = Math.max(2.0, Math.min(targetCanvas.getHeight() - 2.0, targetLocalYPoint.getY()));
    }

    return MainController.drawCrossStackMateArc(this,
        this, x1, y1,
        targetCanvas, targetX, targetY,
        Color.rgb(80, 160, 255, 0.95));
  }

  /** Draw dashed arc between two screen points with the given color. */
  private void drawDashedArc(double x1, double y1, double x2, double y2, Color color) {
    double midX = (x1 + x2) * 0.5;
    double archHeight = Math.max(18.0, Math.abs(x2 - x1) * 0.18);
    double ctrlY = Math.min(y1, y2) - archHeight;

    reactiveGc.setStroke(color);
    reactiveGc.setLineWidth(1.3);
    reactiveGc.setLineDashes(6, 4);
    reactiveGc.beginPath();
    reactiveGc.moveTo(x1, y1);
    reactiveGc.quadraticCurveTo(midX, ctrlY, x2, y2);
    reactiveGc.stroke();
    reactiveGc.setLineDashes(0);
  }

  /**
   * Draw dashed connector from selected read to split edge when mate is visible
   * in another stack (e.g. translocation view in side-by-side split).
   */
  private boolean drawMateConnectorToOtherSplit(BAMRecord selected, double selectedY, double selectedH) {
    if (selected.matePos < 0) return false;

    String mateChrom = resolveMateChromName(selected);
    if (mateChrom == null || mateChrom.isEmpty()) return false;

    List<DrawStack> stacks = drawStackManager.getStacks();
    int thisIdx = stacks.indexOf(drawStack);
    if (thisIdx < 0) return false;

    int targetIdx = -1;
    DrawStack targetStack = null;
    for (int i = 0; i < stacks.size(); i++) {
      if (i == thisIdx) continue;
      DrawStack ds = stacks.get(i);
      String dsChrom = normalizeChrom(ds.getChromosome());
      if (!dsChrom.equals(normalizeChrom(mateChrom))) continue;
      if (selected.matePos >= ds.getViewStart() && selected.matePos <= ds.getViewEnd()) {
        targetIdx = i;
        targetStack = ds;
        break;
      }
    }
    if (targetIdx < 0 || targetStack == null || targetStack.sampleTrackCanvas == null) return false;

    TrackBodyCanvas targetCanvas = targetStack.sampleTrackCanvas;
    if (lastCrossStackTargetCanvas != null && lastCrossStackTargetCanvas != targetCanvas) {
      boolean cleared = lastCrossStackTargetCanvas.clearExternalMateHighlightFrom(this);
      if (cleared) update.set(!update.get());
    }
    boolean changed = targetCanvas.setExternalMateHighlightFrom(this, selected.readName);
    lastCrossStackTargetCanvas = targetCanvas;
    if (changed) update.set(!update.get());

    double x1 = drawReads.calcReadArcAnchorX(selected);
    double y1 = selectedY + selectedH * 0.5;

    Point2D targetAnchor = findCrossStackReadAnchor(targetCanvas, selected, selected.matePos);
    double targetX;
    double targetY;
    if (targetAnchor != null) {
      targetX = targetAnchor.getX();
      targetY = targetAnchor.getY();
    } else {
      targetX = (selected.matePos - targetStack.getViewStart()) * targetStack.getPixelSize();
      targetX = Math.max(2.0, Math.min(targetCanvas.getWidth() - 2.0, targetX));
      Point2D sourceScene = localToScene(x1, y1);
      if (sourceScene == null) return false;
      Point2D targetLocalYPoint = targetCanvas.sceneToLocal(sourceScene);
      if (targetLocalYPoint == null || !Double.isFinite(targetLocalYPoint.getY())) return false;
      targetY = Math.max(2.0, Math.min(targetCanvas.getHeight() - 2.0, targetLocalYPoint.getY()));
    }

    return MainController.drawCrossStackMateArc(this,
        this, x1, y1,
        targetCanvas, targetX, targetY);
  }

  private static String normalizeChrom(String chrom) {
    if (chrom == null) return "";
    return org.baseplayer.utils.ChromosomeNames.strip(chrom);
  }

  // ── Helpers ───────────────────────────────────────────────────────────────────

  /**
   * Resolves the chromosome name of a read's mate from the BAM reference list.
   * Returns the internal (unprefixed) name, or {@code null}.
   */
  private String resolveMateChromName(BAMRecord read) {
    if (read.mateRefID < 0) return null;
    if (read.mateRefID == read.refID) return drawStack.getChromosome();
    for (SampleTrack track : sampleRegistry.getSampleTracks()) {
      for (Sample sample : track.getSamples()) {
        if (sample.getBamFile() == null) continue;
        String[] refNames = sample.getBamFile().getReader().getRefNames();
        if (read.mateRefID < refNames.length) {
          return org.baseplayer.utils.ChromosomeNames.strip(refNames[read.mateRefID]);
        }
      }
    }
    return null;
  }

  /**
   * Draw a bright highlight rectangle over the single base under the cursor.
   */
  private void drawBaseHighlight(BAMRecord read, double mx, double readY, double readH) {
    int genomicPos = (int) (drawStack.getViewStart() + mx * drawStack.scale);
    if (genomicPos < read.pos || genomicPos >= read.end) return;
    double bx = (genomicPos - drawStack.getViewStart()) * drawStack.getPixelSize();
    double bw = Math.max(1, drawStack.getPixelSize());
    reactiveGc.setStroke(Color.WHITE);
    reactiveGc.setLineWidth(1.5);
    reactiveGc.strokeRect(bx, readY - 1, bw, readH + 2);
    reactiveGc.setLineWidth(1);
  }

  /**
   * Draw a small tooltip near the cursor showing the per-base value for the
   * given read at the genomic position under the mouse. The value depends on
   * the active {@link ReadColorMode}: signal-tag value for UC/UD/UL modes,
   * or Phred quality score for STRAND.
   */
  private void drawBaseTooltip(BAMRecord read, double mx, double my, ReadColorMode mode) {
    int genomicPos = (int) (drawStack.getViewStart() + mx * drawStack.scale);
    if (genomicPos < read.pos || genomicPos >= read.end) return;

    String label;
    switch (mode) {
      case UC_TAG, UD_TAG, UL_TAG -> {
        short[] sig = read.signalTag;
        if (sig == null) return;
        int idx;
        if (read.urTag != null && read.urTag.length >= 2) {
          idx = read.isReverseStrand() ? (read.urTag[1] - genomicPos)
                                       : (genomicPos - read.urTag[0]);
        } else {
          idx = read.genomicPosToReadIndex(genomicPos);
        }
        if (idx < 0 || idx >= sig.length) return;
        String tagName = mode == ReadColorMode.UC_TAG ? "uc"
                       : mode == ReadColorMode.UD_TAG ? "ud" : "ul";
        label = tagName + "=" + sig[idx];
      }
      default -> {
        // STRAND (and other modes): show base quality if available
        byte[] qual = read.qualities;
        int idx = read.genomicPosToReadIndex(genomicPos);
        if (idx < 0) return;
        if (qual != null && idx < qual.length) {
          int q = qual[idx] & 0xFF;
          label = "Q=" + q;
        } else {
          label = "Base=" + Character.toUpperCase(read.getBaseAtReadIndex(idx));
        }
      }
    }

    // Optional second line: amino-acid change if the base is a mismatch and is
    // inside a coding region.
    String aaChange = computeAaChange(read, genomicPos);

    reactiveGc.setFont(AppFonts.getFont("System", FontWeight.BOLD, 11));
    double padX = 4, padY = 3;
    int    maxLen = aaChange != null ? Math.max(label.length(), aaChange.length()) : label.length();
    double textW  = maxLen * 7.0; // rough width estimate
    double boxW   = textW + 2 * padX;
    double lineH  = 14;
    int    lines  = aaChange != null ? 2 : 1;
    double boxH   = lineH * lines + 2 * padY;
    double bx = mx + 12;
    double by = my + 12;
    if (bx + boxW > getWidth())  bx = mx - boxW - 8;
    if (by + boxH > getHeight()) by = my - boxH - 8;
    reactiveGc.setFill(Color.rgb(20, 20, 20, 0.85));
    reactiveGc.fillRect(bx, by, boxW, boxH);
    reactiveGc.setStroke(Color.rgb(220, 220, 220, 0.9));
    reactiveGc.setLineWidth(1);
    reactiveGc.strokeRect(bx + 0.5, by + 0.5, boxW - 1, boxH - 1);
    reactiveGc.setFill(Color.WHITE);
    reactiveGc.fillText(label, bx + padX, by + padY + lineH - 3);
    if (aaChange != null) {
      reactiveGc.setFill(Color.rgb(255, 220, 120));
      reactiveGc.fillText(aaChange, bx + padX, by + padY + 2 * lineH - 3);
    }
  }

  /**
   * If the base at {@code genomicPos} on {@code read} is a mismatch and falls inside
   * a coding (CDS) exon of some transcript, returns a short HGVS-like protein change
   * string (e.g. {@code "p.Arg273His"}). Returns {@code null} otherwise.
   *
   * Only handles single-base substitutions whose codon is fully contained within
   * a single CDS-portion of an exon (no codon spanning exon junctions).
   */
  private String computeAaChange(BAMRecord read, int genomicPos) {
    int[] mm = read.mismatches;
    if (mm == null || mm.length < 3) return null;

    // Find a mismatch entry at this genomic position.
    char readBase = 0;
    for (int i = 0; i + 2 < mm.length; i += 3) {
      if (mm[i] == genomicPos) {
        readBase = (char) mm[i + 1];
        break;
      }
    }
    if (readBase == 0) return null; // not a mismatch

    return computeAaChangeAtPosition(genomicPos, readBase);
  }

  private String computeAaChangeAtPosition(int genomicPos, char altBase) {
    if (altBase == 0) return null;

    if (!AnnotationData.isGenesLoaded()) return null;
    List<Gene> genes = AnnotationData.getGenesByChrom().get(drawStack.getChromosome());
    if (genes == null) return null;

    ReferenceGenomeService refSvc = ServiceRegistry.getInstance().getReferenceGenomeService();
    if (!refSvc.hasGenome()) return null;

    for (Gene gene : genes) {
      if (genomicPos < gene.start() || genomicPos > gene.end()) continue;
      for (Transcript tx : gene.transcripts()) {
        if (!tx.hasCDS()) continue;
        if (genomicPos < tx.cdsStart() || genomicPos > tx.cdsEnd()) continue;
        String change = aaChangeForTranscript(tx, gene, genomicPos, altBase, refSvc);
        if (change != null) return change;
      }
    }
    return null;
  }

  private String aaChangeForTranscript(Transcript tx, Gene gene, int genomicPos,
                                       char readBase, ReferenceGenomeService refSvc) {
    boolean isReverse = "-".equals(gene.strand());
    List<long[]> exons = tx.exons();
    if (exons == null || exons.isEmpty()) return null;

    // Find the exon containing genomicPos (must overlap CDS).
    long exonStart = -1, exonEnd = -1;
    for (long[] ex : exons) {
      if (genomicPos >= ex[0] && genomicPos <= ex[1]) {
        exonStart = ex[0];
        exonEnd   = ex[1];
        break;
      }
    }
    if (exonStart < 0) return null;

    long cdsStart = tx.cdsStart(), cdsEnd = tx.cdsEnd();
    long regionStart = Math.max(exonStart, cdsStart);
    long regionEnd   = Math.min(exonEnd,   cdsEnd);
    if (genomicPos < regionStart || genomicPos > regionEnd) return null;

    // Cumulative CDS length up to (not including) this exon, in 5'→3' transcript order.
    long cdsOffset = 0;
    if (isReverse) {
      for (long[] ex : exons) {
        if (ex[0] > exonEnd) {
          long s = Math.max(ex[0], cdsStart), e = Math.min(ex[1], cdsEnd);
          if (e >= s) cdsOffset += e - s + 1;
        }
      }
    } else {
      for (long[] ex : exons) {
        if (ex[1] < exonStart) {
          long s = Math.max(ex[0], cdsStart), e = Math.min(ex[1], cdsEnd);
          if (e >= s) cdsOffset += e - s + 1;
        }
      }
    }

    // 1-based position within the full CDS.
    long cdsPosition = isReverse
        ? cdsOffset + (regionEnd - genomicPos + 1)
        : cdsOffset + (genomicPos - regionStart + 1);
    int aaNum         = (int) ((cdsPosition - 1) / 3) + 1;
    int posInCodon    = (int) ((cdsPosition - 1) % 3); // 0..2 in mRNA order

    // Genomic span covering the full codon. If it doesn't fit within this exon's
    // CDS portion, skip (codon crosses an exon junction — too complex to handle here).
    long codonGenomicLow, codonGenomicHigh;
    if (isReverse) {
      codonGenomicLow  = genomicPos - (2 - posInCodon);
      codonGenomicHigh = genomicPos + posInCodon;
    } else {
      codonGenomicLow  = genomicPos - posInCodon;
      codonGenomicHigh = genomicPos + (2 - posInCodon);
    }
    if (codonGenomicLow < regionStart || codonGenomicHigh > regionEnd) return null;

    String refGenomic = refSvc.getBases(drawStack.getChromosome(), (int) codonGenomicLow, (int) codonGenomicHigh);
    if (refGenomic == null || refGenomic.length() != 3) return null;

    String refCodon, altCodon;
    if (isReverse) {
      refCodon = reverseComplement(refGenomic);
      altCodon = replaceCharAt(refCodon, posInCodon, complementBase(readBase));
    } else {
      refCodon = refGenomic.toUpperCase();
      altCodon = replaceCharAt(refCodon, posInCodon, Character.toUpperCase(readBase));
    }

    char refAA = AminoAcids.translateCodon(refCodon);
    char altAA = AminoAcids.translateCodon(altCodon);
    if (refAA == '?' || altAA == '?') return null;

    String refThree = AminoAcids.getThreeLetter(refAA);
    String altThree = AminoAcids.getThreeLetter(altAA);
    String prefix   = gene.name() != null ? gene.name() + " " : "";
    String suffix   = (refAA == altAA) ? " (=)" : "";
    return prefix + "p." + refThree + aaNum + altThree + suffix;
  }

  private static String replaceCharAt(String s, int idx, char c) {
    char[] arr = s.toCharArray();
    arr[idx] = c;
    return new String(arr);
  }

  private static char complementBase(char b) {
    return switch (Character.toUpperCase(b)) {
      case 'A' -> 'T';
      case 'T' -> 'A';
      case 'G' -> 'C';
      case 'C' -> 'G';
      default  -> 'N';
    };
  }

  private static String reverseComplement(String s) {
    StringBuilder sb = new StringBuilder(s.length());
    for (int i = s.length() - 1; i >= 0; i--) sb.append(complementBase(s.charAt(i)));
    return sb.toString();
  }

  /**
   * Get human-readable name for a modification code.
   */
  private String getModificationName(char modCode) {
    return switch (modCode) {
      case 'm' -> "5mC";
      case 'h' -> "5hmC";
      case 'f' -> "5fC";
      case 'c' -> "5caC";
      case 'g' -> "5hmU";
      case 'e' -> "5fU";
      case 'b' -> "5caU";
      case 'a' -> "6mA";
      case 'o' -> "8oxoG";
      case 'n' -> "Xanthosine";
      default -> String.valueOf(modCode);
    };
  }
  
  // ── Variant Management ────────────────────────────────────────────────────────
  
  /**
   * Set the variant list for this canvas.
   * This should be called when VCF data is loaded for the current genomic region.
   */
  public void setVariantList(VariantList variantList) {
    this.variantList = variantList;
    variantDrawer.markIndexDirty();
  }
  
  /**
   * Get the current variant list.
   */
  public VariantList getVariantList() {
    return variantList;
  }
  
  /**
   * Clear the variant list (e.g., when navigating to a new region).
   */
  public void clearVariantList() {
    variantList = null;
    variantDrawer.clearHits();
    variantInfoPopup.hide();
  }
  
  /**
   * Mark the variant drawing index as dirty.
   * Call this when sample visibility changes (filtering, scrolling).
   */
  public void invalidateVariantIndex() {
    variantDrawer.markIndexDirty();
  }
  
  /**
   * Get the variant drawer (for testing/debugging).
   */
  public VariantDrawer getVariantDrawer() {
    return variantDrawer;
  }

  // ── Feature track API (feature body instance) ────────────────────────────────

  public void notifyRegionChanged() {
    notifyRegionChanged(false);
  }

  public void forceNotifyRegionChanged() {
    notifyRegionChanged(true);
  }

  private void notifyRegionChanged(boolean forceFetchForVisibleTracks) {
    if (isSampleBody()) {
      notifySampleBigWigRegionChanged(forceFetchForVisibleTracks);
      return;
    }
    if (featureRegistry == null || drawStack == null) {
      return;
    }

    // During zoom/chrom-switch animation tracks ignore onRegionChanged. Do not
    // advance lastNotified* here or the post-animation draw will skip the retry.
    if (drawStack.nav != null && drawStack.nav.animationRunning) {
      return;
    }

    String chrom = drawStack.getChromosome();
    long start = (long) drawStack.getViewStart();
    long end = (long) drawStack.getViewEnd();
    if (!forceFetchForVisibleTracks
        && chrom != null
        && chrom.equals(lastNotifiedChrom)
        && start == lastNotifiedStart
        && end == lastNotifiedEnd) {
      return;
    }

    lastNotifiedChrom = chrom;
    lastNotifiedStart = start;
    lastNotifiedEnd = end;
    for (Track track : featureRegistry.getFeatureTracks()) {
      if (track.isVisible()) {
        track.onRegionChanged(chrom, start, end, drawStack);
      }
    }
  }

  public void addTrack(Track track) {
    if (featureRegistry == null) {
      throw new IllegalStateException("addTrack is only supported on the feature body canvas");
    }
    featureRegistry.addFeatureTrack(track);
    featureRegistry.includeNewTracksAtEndAndResetRowHeight();
    org.baseplayer.project.ProjectSessionState.get().markDirty();

    if (track instanceof AbstractUcscTrack ucscTrack) {
      ucscTrack.setOnDataLoaded(() -> GenomicCanvas.update.set(!GenomicCanvas.update.get()));
      if (drawStack != null && track.isVisible()) {
        String chrom = drawStack.getChromosome();
        if (chrom != null) {
          ucscTrack.onRegionChanged(
              chrom, (long) drawStack.getViewStart(), (long) drawStack.getViewEnd(), drawStack);
        }
      }
    }
    if (track instanceof BedTrack bedTrack) {
      bedTrack.setOnDataLoaded(() -> GenomicCanvas.update.set(!GenomicCanvas.update.get()));
      if (drawStack != null && track.isVisible()) {
        String chrom = drawStack.getChromosome();
        if (chrom != null) {
          bedTrack.onRegionChanged(
              chrom, (long) drawStack.getViewStart(), (long) drawStack.getViewEnd(), drawStack);
        }
      }
    }
    if (track instanceof MotifTrack motifTrack) {
      motifTrack.setOnDataLoaded(() -> GenomicCanvas.update.set(!GenomicCanvas.update.get()));
      if (drawStack != null && track.isVisible()) {
        String chrom = drawStack.getChromosome();
        if (chrom != null) {
          motifTrack.onRegionChanged(
              chrom, (long) drawStack.getViewStart(), (long) drawStack.getViewEnd(), drawStack);
        }
      }
    }
    if (track instanceof BigWigTrack bigWigTrack) {
      bigWigTrack.setOnDataLoaded(() -> GenomicCanvas.update.set(!GenomicCanvas.update.get()));
      if (drawStack != null && track.isVisible()) {
        String chrom = drawStack.getChromosome();
        if (chrom != null) {
          bigWigTrack.onRegionChanged(
              chrom, (long) drawStack.getViewStart(), (long) drawStack.getViewEnd(), drawStack);
        }
      }
    }

    GenomicCanvas.update.set(!GenomicCanvas.update.get());
  }

  public void removeTrack(Track track) {
    if (featureRegistry == null) {
      return;
    }
    featureRegistry.removeFeatureTrack(track);
    org.baseplayer.project.ProjectSessionState.get().markDirty();
    GenomicCanvas.update.set(!GenomicCanvas.update.get());
  }

  public List<Track> getTracks() {
    if (featureRegistry == null) {
      return List.of();
    }
    return new ArrayList<>(featureRegistry.getFeatureTracks());
  }

  private void setupFeatureContextMenu() {
    featureContextMenu = new ContextMenu();

    MenuItem addBedFile = new MenuItem("Add BED file...");
    addBedFile.setOnAction(e -> showAddFileDialog("BED", "*.bed", "*.bed.gz"));

    MenuItem addBigWigFile = new MenuItem("Add BigWig file...");
    addBigWigFile.setOnAction(e -> showAddFileDialog("BigWig", "*.bw", "*.bigwig", "*.bigWig"));

    MenuItem addJasparFile = new MenuItem("Add JASPAR / PFM file...");
    addJasparFile.setOnAction(
        e -> showAddFileDialog("JASPAR", "*.txt", "*.pfm", "*.jaspar"));

    MenuItem removeAll = new MenuItem("Remove all tracks");
    removeAll.setOnAction(e -> new ArrayList<>(getTracks()).forEach(this::removeTrack));

    featureContextMenu.getItems().addAll(
        addBedFile,
        addBigWigFile,
        addJasparFile,
        new SeparatorMenuItem(),
        removeAll);

    getReactiveCanvas().setOnContextMenuRequested(
        e -> featureContextMenu.show(getReactiveCanvas(), e.getScreenX(), e.getScreenY()));
  }

  private void setupFeatureMouseHandlers() {
    Canvas reactive = getReactiveCanvas();

    reactive.setOnMouseMoved(e -> {
      if (isDragging() || drawStack.nav.animationRunning) {
        return;
      }
      lastMouseX = e.getX();
      lastMouseY = e.getY();
      if (updateFeatureHoverState(lastMouseX, lastMouseY)) {
        requestReactive();
      }
    });

    reactive.setOnMouseExited(e -> {
      lastMouseX = -1;
      lastMouseY = -1;
      if (hoveredFeatureBar != null) {
        hoveredFeatureBar = null;
        hoveredFeatureSlotIndex = -1;
        reactive.setCursor(Cursor.DEFAULT);
        requestReactive();
      }
    });

    reactive.setOnMouseClicked(e -> {
      if (e.isConsumed() || isDragging()
          || e.getClickCount() != 1
          || e.getButton() != MouseButton.PRIMARY) {
        return;
      }

      TrackViewportRegistry.VisibleTrackSlot clickedSlot = getVisibleSlotAtY(e.getY());
      if (clickedSlot == null) {
        return;
      }

      Track clickedTrack = resolveFeatureTrack(clickedSlot);
      if (clickedTrack == null || !clickedTrack.isVisible() || !clickedTrack.supportsClick()) {
        return;
      }

      double rowHeight = viewportRegistry.getTrackRowHeightPixels();
      double rowTopY =
          clickedSlot.slotIndex() * rowHeight - viewportRegistry.getVerticalScrollOffsetPixels();
      boolean handled = clickedTrack.handleClick(
          e.getX(), e.getY() - rowTopY,
          getWidth(), rowHeight,
          drawStack.getChromosome(), drawStack.getViewStart(), drawStack.getViewEnd(),
          getScene().getWindow(), e.getScreenX(), e.getScreenY());
      if (handled) {
        e.consume();
      }
    });
  }

  /** Updates feature hover state; returns true when the reactive layer should refresh. */
  private boolean updateFeatureHoverState(double mouseX, double mouseY) {
    TrackViewportRegistry.VisibleTrackSlot slot = getVisibleSlotAtY(mouseY);
    FeatureBarHover hit = null;
    double rowTopY = 0;
    int slotIndex = -1;
    if (slot != null) {
      Track track = resolveFeatureTrack(slot);
      if (track != null && track.isVisible()) {
        double rowHeight = viewportRegistry.getTrackRowHeightPixels();
        rowTopY =
            slot.slotIndex() * rowHeight - viewportRegistry.getVerticalScrollOffsetPixels();
        double localY = mouseY - rowTopY;
        String chrom = drawStack.getChromosome();
        double viewStart = drawStack.getViewStart();
        double viewEnd = drawStack.getViewEnd();
        if (track instanceof BedTrack bed) {
          BedTrack.BedHit bedHit = bed.hitTest(
              mouseX, localY, getWidth(), rowHeight,
              chrom, viewStart, viewEnd, 1.0);
          if (bedHit != null) {
            hit = new FeatureBarHover(
                bedHit.feature(),
                bedHit.x1(), bedHit.y1(), bedHit.width(), bedHit.height(),
                bedHit.feature().name());
          }
        } else if (track instanceof MotifTrack motif) {
          MotifTrack.MotifHit motifHit = motif.hitTest(
              mouseX, localY, getWidth(), rowHeight,
              chrom, viewStart, viewEnd);
          if (motifHit != null) {
            var mh = motifHit.hit();
            hit = new FeatureBarHover(
                mh.motifId() + ":" + mh.start1Based() + ":" + mh.strand(),
                motifHit.x1(), motifHit.y1(), motifHit.width(), motifHit.height(),
                mh.motifName());
          }
        }
        slotIndex = slot.slotIndex();
      }
    }

    boolean changed = !featureBarHoversEqual(hit, hoveredFeatureBar)
        || slotIndex != hoveredFeatureSlotIndex
        || (hit != null && Math.abs(rowTopY - hoveredFeatureRowTopY) > 0.5);
    hoveredFeatureBar = hit;
    hoveredFeatureSlotIndex = slotIndex;
    hoveredFeatureRowTopY = rowTopY;
    getReactiveCanvas().setCursor(hit != null ? Cursor.HAND : Cursor.DEFAULT);
    return changed;
  }

  private static boolean featureBarHoversEqual(FeatureBarHover a, FeatureBarHover b) {
    if (a == b) {
      return true;
    }
    if (a == null || b == null) {
      return false;
    }
    return java.util.Objects.equals(a.key(), b.key())
        && Math.abs(a.x1() - b.x1()) < 0.5
        && Math.abs(a.y1() - b.y1()) < 0.5
        && Math.abs(a.width() - b.width()) < 0.5
        && Math.abs(a.height() - b.height()) < 0.5;
  }

  /** White outline on the reactive layer — same language as BAM read hover. */
  private void drawFeatureBarHoverHighlight() {
    if (hoveredFeatureBar == null || reactiveGc == null) {
      return;
    }
    double x = hoveredFeatureBar.x1();
    double y = hoveredFeatureRowTopY + hoveredFeatureBar.y1();
    double w = hoveredFeatureBar.width();
    double h = hoveredFeatureBar.height();
    reactiveGc.setFill(Color.rgb(255, 255, 255, 0.12));
    reactiveGc.fillRect(x, y, Math.max(1, w), Math.max(1, h));
    reactiveGc.setStroke(Color.WHITE);
    reactiveGc.setLineWidth(1.5);
    reactiveGc.strokeRect(x + 0.5, y + 0.5, Math.max(1, w - 1), Math.max(1, h - 1));
    reactiveGc.setLineWidth(1.0);
    String name = hoveredFeatureBar.name();
    if (name != null && !name.isEmpty() && w >= 6) {
      reactiveGc.setFont(AppFonts.getUIFont(BedTrack.FEATURE_NAME_FONT_SIZE));
      reactiveGc.setFill(Color.rgb(12, 12, 16, 0.8));
      double labelW = Math.min(getWidth() - x - 4, Math.max(40, name.length() * 7.0 + 10));
      double labelH = 16;
      double labelY = Math.max(2, y - labelH - 2);
      reactiveGc.fillRoundRect(x, labelY, labelW, labelH, 3, 3);
      reactiveGc.setFill(Color.WHITE);
      reactiveGc.fillText(name, x + 4, labelY + 12);
    }
  }

  private TrackViewportRegistry.VisibleTrackSlot getVisibleSlotAtY(double y) {
    double rowHeight = viewportRegistry.getTrackRowHeightPixels();
    if (rowHeight <= 0) {
      return null;
    }
    for (TrackViewportRegistry.VisibleTrackSlot slot : getVisibleTrackSlotsForDrawing()) {
      double rowTopY =
          slot.slotIndex() * rowHeight - viewportRegistry.getVerticalScrollOffsetPixels();
      if (y >= rowTopY && y < rowTopY + rowHeight) {
        return slot;
      }
    }
    return null;
  }

  private void showAddFileDialog(String type, String... extensions) {
    FileChooser chooser = new FileChooser();
    chooser.setTitle("Add " + type + " Track");

    String fileType = switch (type) {
      case "BigWig" -> "BIGWIG";
      case "JASPAR" -> "JASPAR";
      default -> type.toUpperCase();
    };
    java.io.File lastDir = UserPreferences.getLastDirectory(fileType);
    if (lastDir != null) {
      try {
        chooser.setInitialDirectory(lastDir);
      } catch (IllegalArgumentException e) {
        System.err.println("Last directory not accessible: " + lastDir + ". Using default.");
      }
    }

    String filterLabel = type.equals("JASPAR") ? "JASPAR / PFM" : type;
    chooser.getExtensionFilters().add(
        new FileChooser.ExtensionFilter(filterLabel + " files", extensions));

    java.io.File file = chooser.showOpenDialog(getScene().getWindow());
    if (file == null) {
      return;
    }

    UserPreferences.setLastDirectory(fileType, file.getParentFile());
    try {
      Track track = switch (type) {
        case "BED" -> BedTrackOpen.openInteractive(
                file.toPath(),
                getScene() != null ? getScene().getWindow() : null)
            .orElse(null);
        case "BigWig" -> new BigWigTrack(file.toPath());
        case "JASPAR" -> MotifTrackOpen.openInteractive(
                file.toPath(),
                getScene() != null ? getScene().getWindow() : null)
            .orElse(null);
        default -> null;
      };
      if (track != null) {
        addTrack(track);
      }
    } catch (IOException ex) {
      System.err.println("Failed to load track file: " + ex.getMessage());
    }
  }
}
