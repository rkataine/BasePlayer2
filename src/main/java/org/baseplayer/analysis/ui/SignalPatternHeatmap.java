package org.baseplayer.analysis.ui;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.baseplayer.MainApp;
import org.baseplayer.analysis.groupstat.GroupStatResult;
import org.baseplayer.analysis.pattern.SamplePatternEngine;
import org.baseplayer.annotation.CosmicGenes;
import org.baseplayer.annotation.GeneSetEntry;
import org.baseplayer.annotation.GeneSetIndex;
import org.baseplayer.components.HelpInfoButton;
import org.baseplayer.components.InfoModal;
import org.baseplayer.controllers.commands.NavigationCommands;
import org.baseplayer.samples.SampleGroup;
import org.baseplayer.samples.SampleTrack;
import org.baseplayer.services.SampleRegistry;
import org.baseplayer.services.ServiceRegistry;
import org.baseplayer.ui.theme.AppTheme;
import org.baseplayer.utils.GeneColors;
import org.baseplayer.variant.annotation.VariantEffect;
import org.baseplayer.variant.annotation.VariantEffectVisuals;

import javafx.application.Platform;
import javafx.geometry.Bounds;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Cursor;
import javafx.scene.Scene;
import javafx.scene.canvas.Canvas;
import javafx.scene.canvas.GraphicsContext;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Spinner;
import javafx.scene.control.SpinnerValueFactory;
import javafx.scene.control.Tooltip;
import javafx.scene.input.MouseEvent;
import javafx.scene.input.ScrollEvent;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.paint.Color;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.stage.StageStyle;
import javafx.stage.Window;
import javafx.util.Duration;

/**
 * Features×samples heatmap for Pattern Discovery or Group comparison results.
 * Columns follow dendrogram / cohort leaf order; annotation strips show Sample
 * Groups and Pattern / Cohort clusters.
 *
 * <p>Canvas is content-sized so every sample gets a readable column width;
 * pan via {@link ScrollPane}, zoom via Ctrl/Cmd+wheel or toolbar, click genes
 * to navigate.
 */
public final class SignalPatternHeatmap {

  private static final int DEFAULT_MAX_ROWS = 200;
  private static final double Z_CLIP = 2.5;
  private static final double LABEL_MARGIN = 88;
  private static final double FEATURE_TREE_W = 48;
  private static final double SAMPLE_TREE_H = 48;
  private static final double RIGHT_MARGIN = 16;
  private static final double TOP_MARGIN = 12;
  private static final double BOTTOM_MARGIN = 72;
  private static final double ANNOT_H = 12;
  private static final double ANNOT_GAP = 3;
  private static final double LEGEND_H = 18;
  /** Space under the color bar for −2.5 / 0 / +2.5 (or low/high) labels. */
  private static final double LEGEND_LABEL_H = 14;
  private static final double LEGEND_TO_ANNOT_GAP = 6;
  private static final double BASE_COL_W = 16;
  private static final double BASE_ROW_H = 12;
  private static final double ZOOM_MIN = 0.05;
  private static final double ZOOM_MAX = 4.0;
  private static final double ZOOM_STEP = 1.15;
  /** Width of one shared pathway/complex membership column (after gene labels). */
  private static final double SET_COL_W = 10;
  private static final double SET_COL_GAP = 1;
  private static final double SET_BLOCK_GAP = 6;
  /** Cap columns so the left chrome stays readable. */
  private static final int MAX_SET_COLUMNS = 12;
  private static final double SET_LEGEND_ROW_H = 14;

  private static final Color[] PATTERN_PALETTE = {
      Color.web("#e41a1c"),
      Color.web("#377eb8"),
      Color.web("#4daf4a"),
      Color.web("#984ea3"),
      Color.web("#ff7f00"),
      Color.web("#a65628"),
      Color.web("#f781bf"),
      Color.web("#999999"),
      Color.web("#66c2a5"),
      Color.web("#fc8d62"),
      Color.web("#8da0cb"),
      Color.web("#e78ac3")
  };

  /** Distinct colors for shared-set membership columns / legend. */
  private static final Color[] SET_PALETTE = {
      Color.web("#1b9e77"),
      Color.web("#d95f02"),
      Color.web("#7570b3"),
      Color.web("#e7298a"),
      Color.web("#66a61e"),
      Color.web("#e6ab02"),
      Color.web("#a6761d"),
      Color.web("#666666"),
      Color.web("#1f78b4"),
      Color.web("#b2df8a"),
      Color.web("#fb9a99"),
      Color.web("#cab2d6")
  };

  private final SamplePatternEngine.Result result;
  private final Map<String, GroupStatResult.Row> markerByUnit;
  private final String clusterBarLabel;
  private final String windowTitle;
  private final Stage stage;
  private final Canvas canvas = new Canvas(900, 640);
  private final ScrollPane scroll = new ScrollPane();
  private final Label statusLabel = new Label();
  private final Spinner<Integer> maxRowsSpinner = new Spinner<>();
  private final Tooltip hoverTip = new Tooltip();

  private int plotRows;
  /** Feature indices (into selectedFeatures / matrix cols) for each plotted row. */
  private int[] rowFeatureIndex = new int[0];
  private SamplePatternEngine.Dendrogram rowDendrogram;
  private double heatX;
  private double heatY;
  private double heatW;
  private double heatH;
  private double colW;
  private double rowH;
  private double sampleTreeY = -1;
  private double featureTreeX = -1;
  private double setAnnotX = -1;
  private double setAnnotW = 0;
  private double groupsAnnotY = -1;
  private double patternAnnotY = -1;
  private double zoom = 1.0;
  private String stickyStatus;
  /** Shared sets (≥2 plotted genes) drawn as membership columns after gene labels. */
  private List<GeneSetIndex.SharedSetHit> sharedSetColumns = List.of();
  /** Per plotted row: which set-column indices include that gene. */
  private boolean[][] rowInSharedSet = new boolean[0][0];

  public SignalPatternHeatmap(SamplePatternEngine.Result result) {
    this(result, "Pattern heatmap", "Pattern", null);
  }

  public SignalPatternHeatmap(
      SamplePatternEngine.Result result, String title, String clusterBarLabel) {
    this(result, title, clusterBarLabel, null);
  }

  public SignalPatternHeatmap(
      SamplePatternEngine.Result result, String title, String clusterBarLabel, Window owner) {
    if (result == null || !result.hasHeatmapData()) {
      throw new IllegalArgumentException("Result has no heatmap data");
    }
    this.result = SamplePatternEngine.ensureDendrograms(result);
    this.clusterBarLabel =
        clusterBarLabel != null && !clusterBarLabel.isBlank() ? clusterBarLabel : "Pattern";
    this.windowTitle = title != null && !title.isBlank() ? title : "Heatmap";
    this.markerByUnit = this.result.markers() != null
        ? this.result.markers().indexByUnit()
        : Map.of();

    // Independent stage (no initOwner): owned children steal focus from MainApp on
    // Linux/GTK and File/Tools menus stop opening until the child is closed.
    stage = new Stage(StageStyle.DECORATED);
    stage.initModality(Modality.NONE);
    stage.setResizable(true);
    stage.setTitle(windowTitle);
    stage.setMinWidth(640);
    stage.setMinHeight(480);

    Window host = owner != null ? owner : MainApp.stage;
    if (host != null) {
      host.showingProperty().addListener((obs, wasShowing, isShowing) -> {
        if (!isShowing && stage.isShowing()) {
          stage.hide();
        }
      });
    }
    stage.setOnShown(e -> org.baseplayer.ui.WindowSuspender.register(stage));
    stage.setOnHidden(e -> org.baseplayer.ui.WindowSuspender.unregister(stage));

    int featureCount = result.selectedFeatures().size();
    int initialRows = Math.min(DEFAULT_MAX_ROWS, featureCount);
    maxRowsSpinner.setValueFactory(
        new SpinnerValueFactory.IntegerSpinnerValueFactory(10, Math.max(10, featureCount), initialRows, 10));
    maxRowsSpinner.setEditable(true);
    maxRowsSpinner.setPrefWidth(90);
    maxRowsSpinner.valueProperty().addListener((o, a, b) -> {
      stickyStatus = null;
      if (stage.isShowing()) {
        Platform.runLater(this::fitToViewport);
      } else {
        redraw();
      }
    });

    hoverTip.setShowDelay(Duration.millis(80));
    hoverTip.setHideDelay(Duration.millis(80));
    Tooltip.install(canvas, hoverTip);

    buildUi();
    canvas.addEventHandler(MouseEvent.MOUSE_MOVED, this::onMouseMoved);
    canvas.addEventHandler(MouseEvent.MOUSE_EXITED, e -> {
      hoverTip.setText("");
      canvas.setCursor(Cursor.DEFAULT);
    });
    canvas.addEventHandler(MouseEvent.MOUSE_CLICKED, this::onMouseClicked);
    canvas.addEventFilter(ScrollEvent.SCROLL, this::onScrollZoom);
  }

  public void show() {
    stage.show();
    stage.toFront();
    // Viewport size is only valid after the stage is laid out.
    Platform.runLater(this::fitToViewport);
  }

  /** Bring {@code window} to the front so a native FileChooser stacks above it. */
  public static void raiseWindow(Window window) {
    org.baseplayer.ui.WindowSuspender.raiseWindow(window);
  }

  private void buildUi() {
    Label rowsLabel = new Label("Plot features");
    rowsLabel.getStyleClass().add("section-header");

    Button zoomOut = new Button("−");
    Button zoomFit = new Button("Fit");
    Button zoomIn = new Button("+");
    zoomOut.setFocusTraversable(false);
    zoomFit.setFocusTraversable(false);
    zoomIn.setFocusTraversable(false);
    Tooltip.install(zoomOut, new Tooltip("Zoom out (Ctrl/Cmd+wheel)"));
    Tooltip.install(zoomFit, new Tooltip("Fit all samples and features to the window"));
    Tooltip.install(zoomIn, new Tooltip("Zoom in (Ctrl/Cmd+wheel)"));
    zoomOut.setOnAction(e -> applyZoom(zoom / ZOOM_STEP, null, null));
    zoomFit.setOnAction(e -> fitToViewport());
    zoomIn.setOnAction(e -> applyZoom(zoom * ZOOM_STEP, null, null));

    HBox toolbar = new HBox(8, rowsLabel, maxRowsSpinner, zoomOut, zoomFit, zoomIn);
    toolbar.setAlignment(Pos.CENTER_LEFT);

    statusLabel.getStyleClass().add("value-label");
    statusLabel.setWrapText(true);

    Button help = HelpInfoButton.create(
        windowTitle + " — about",
        windowTitle,
        this::helpSections);
    help.setTooltip(new Tooltip("What this heatmap shows"));

    Region spacer = new Region();
    HBox.setHgrow(spacer, Priority.ALWAYS);
    HBox top = new HBox(12, toolbar, spacer, statusLabel, help);
    top.setAlignment(Pos.CENTER_LEFT);
    top.setPadding(new Insets(0, 0, 8, 0));

    scroll.setContent(canvas);
    scroll.setFitToWidth(false);
    scroll.setFitToHeight(false);
    scroll.setPannable(true);
    scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.AS_NEEDED);
    scroll.setVbarPolicy(ScrollPane.ScrollBarPolicy.AS_NEEDED);
    scroll.setMinSize(0, 0);

    BorderPane root = new BorderPane();
    root.setPadding(new Insets(12));
    root.getStyleClass().addAll("root-pane", "dialog-surface", "filter-panel");
    root.setTop(top);
    root.setCenter(scroll);

    Scene scene = new Scene(root, 960, 720);
    applyTheme(scene);
    scene.setFill(AppTheme.chrome().panel());
    stage.setScene(scene);
  }

  private static void applyTheme(Scene scene) {
    AppTheme.setDark(MainApp.darkMode);
    scene.getStylesheets().clear();
    if (MainApp.darkMode) {
      scene.getStylesheets().add(MainApp.getResource("theme-dark.css").toExternalForm());
    } else {
      scene.getStylesheets().add(MainApp.getResource("theme-light.css").toExternalForm());
    }
    scene.getStylesheets().add(MainApp.getResource("application.css").toExternalForm());
  }

  private void onScrollZoom(ScrollEvent e) {
    if (!(e.isControlDown() || e.isMetaDown())) {
      return;
    }
    e.consume();
    double factor = e.getDeltaY() > 0 ? ZOOM_STEP : 1.0 / ZOOM_STEP;
    applyZoom(zoom * factor, e.getX(), e.getY());
  }

  /** Scale so the full heatmap fits in the current ScrollPane viewport (at most 100%). */
  private void fitToViewport() {
    stickyStatus = null;
    zoom = computeFitZoom();
    redraw();
    scroll.setHvalue(0);
    scroll.setVvalue(0);
  }

  private double computeFitZoom() {
    commitSpinner(maxRowsSpinner);
    Integer maxRows = maxRowsSpinner.getValue();
    int featureCount = result.selectedFeatures().size();
    int rows = Math.max(1, Math.min(maxRows != null ? maxRows : DEFAULT_MAX_ROWS, featureCount));
    int nSamples = Math.max(1, result.tracks().size());

    boolean showGroups = hasAnySampleGroup(result.tracks());
    int annotRows = 1 + (showGroups ? 1 : 0);
    double annotBlock = annotRows * ANNOT_H + (annotRows - 1) * ANNOT_GAP + 6;
    // Shared-set column count unknown until redraw; reserve up to MAX for fit estimate.
    double setChrome = GeneSetIndex.isAvailable()
        ? MAX_SET_COLUMNS * (SET_COL_W + SET_COL_GAP) + SET_BLOCK_GAP
        : 0;
    double topChrome = TOP_MARGIN + legendBlockHeight(MAX_SET_COLUMNS)
        + SAMPLE_TREE_H + 4 + annotBlock;
    double leftChrome = LABEL_MARGIN + setChrome + FEATURE_TREE_W + 4;

    Bounds view = scroll.getViewportBounds();
    double viewW = view.getWidth();
    double viewH = view.getHeight();
    if (viewW <= 1 || viewH <= 1) {
      viewW = Math.max(100, stage.getWidth() - 48);
      viewH = Math.max(100, stage.getHeight() - 100);
    }

    double availW = Math.max(40, viewW - leftChrome - RIGHT_MARGIN);
    double availH = Math.max(40, viewH - topChrome - BOTTOM_MARGIN);
    double zoomX = availW / (nSamples * BASE_COL_W);
    double zoomY = availH / (rows * BASE_ROW_H);
    // Cap at 1.0 so Fit never enlarges past natural cell size; user zooms in from there.
    return Math.max(ZOOM_MIN, Math.min(1.0, Math.min(zoomX, zoomY)));
  }

  private void applyZoom(double newZoom, Double pivotCanvasX, Double pivotCanvasY) {
    double oldZoom = zoom;
    zoom = Math.max(ZOOM_MIN, Math.min(ZOOM_MAX, newZoom));
    stickyStatus = null;
    if (Math.abs(zoom - oldZoom) < 1e-9) {
      updateStatus();
      return;
    }

    Bounds view = scroll.getViewportBounds();
    double viewW = Math.max(1, view.getWidth());
    double viewH = Math.max(1, view.getHeight());
    double oldW = Math.max(1, canvas.getWidth());
    double oldH = Math.max(1, canvas.getHeight());
    double left = scroll.getHvalue() * Math.max(0, oldW - viewW);
    double top = scroll.getVvalue() * Math.max(0, oldH - viewH);

    double pivotX = pivotCanvasX != null ? pivotCanvasX : left + viewW / 2;
    double pivotY = pivotCanvasY != null ? pivotCanvasY : top + viewH / 2;
    double viewPivotX = pivotX - left;
    double viewPivotY = pivotY - top;

    double scale = zoom / oldZoom;
    double newPivotX = heatX + (pivotX - heatX) * scale;
    double newPivotY = heatY + (pivotY - heatY) * scale;

    redraw();

    double newW = Math.max(1, canvas.getWidth());
    double newH = Math.max(1, canvas.getHeight());
    double newLeft = newPivotX - viewPivotX;
    double newTop = newPivotY - viewPivotY;
    double hRange = Math.max(1e-6, newW - viewW);
    double vRange = Math.max(1e-6, newH - viewH);
    scroll.setHvalue(clamp01(newLeft / hRange));
    scroll.setVvalue(clamp01(newTop / vRange));
  }

  private void redraw() {
    commitSpinner(maxRowsSpinner);
    Integer maxRows = maxRowsSpinner.getValue();
    int featureCount = result.selectedFeatures().size();
    plotRows = Math.max(1, Math.min(maxRows != null ? maxRows : DEFAULT_MAX_ROWS, featureCount));
    rowFeatureIndex = visibleFeatureRows(plotRows);
    plotRows = rowFeatureIndex.length;
    if (plotRows < featureCount) {
      rowDendrogram = dendrogramForVisibleFeatures(rowFeatureIndex);
      if (rowDendrogram != null && rowDendrogram.leafCount() == plotRows) {
        int[] leaf = rowDendrogram.leafOrder();
        int[] ordered = new int[plotRows];
        for (int i = 0; i < plotRows; i++) {
          ordered[i] = rowFeatureIndex[leaf[i]];
        }
        rowFeatureIndex = ordered;
      }
    } else {
      rowDendrogram = result.featureDendrogram();
    }

    int nSamples = result.tracks().size();
    boolean showGroups = hasAnySampleGroup(result.tracks());
    int annotRows = 1 + (showGroups ? 1 : 0);
    double annotBlock = annotRows * ANNOT_H + (annotRows - 1) * ANNOT_GAP + 6;

    rebuildSharedSetColumns();

    colW = BASE_COL_W * zoom;
    rowH = BASE_ROW_H * zoom;
    setAnnotX = LABEL_MARGIN;
    setAnnotW = sharedSetColumns.isEmpty()
        ? 0
        : sharedSetColumns.size() * (SET_COL_W + SET_COL_GAP) + SET_BLOCK_GAP;
    featureTreeX = LABEL_MARGIN + setAnnotW;
    heatX = featureTreeX + FEATURE_TREE_W + 4;
    sampleTreeY = TOP_MARGIN + legendBlockHeight(sharedSetColumns.size());
    heatY = sampleTreeY + SAMPLE_TREE_H + 4 + annotBlock;
    heatW = nSamples * colW;
    heatH = plotRows * rowH;

    double canvasW = heatX + heatW + RIGHT_MARGIN;
    double canvasH = heatY + heatH + BOTTOM_MARGIN;
    if (Math.abs(canvas.getWidth() - canvasW) > 0.5) {
      canvas.setWidth(canvasW);
    }
    if (Math.abs(canvas.getHeight() - canvasH) > 0.5) {
      canvas.setHeight(canvasH);
    }

    GraphicsContext g = canvas.getGraphicsContext2D();
    double w = canvas.getWidth();
    double h = canvas.getHeight();
    if (w <= 1 || h <= 1) {
      return;
    }

    Color bg = AppTheme.canvas().trackBackground();
    Color ink = AppTheme.canvas().axisInk();
    Color muted = AppTheme.chrome().textMuted();

    g.setFill(bg);
    g.fillRect(0, 0, w, h);

    drawLegend(g, heatX, TOP_MARGIN, Math.min(160, Math.max(80, heatW * 0.25)), LEGEND_H, ink, muted);
    drawSharedSetLegend(g, ink, muted);
    drawSampleDendrogram(g, muted);
    drawAnnotationBars(g, showGroups, muted);
    drawSharedSetColumns(g, muted);
    drawFeatureDendrogram(g, muted);
    drawHeatmapBody(g);
    drawLabels(g, ink, muted);
    updateStatus();
  }

  /**
   * Top-{@code maxRows} features by significance order, sorted into feature-dendrogram order.
   */
  private int[] visibleFeatureRows(int maxRows) {
    int n = result.selectedFeatures().size();
    int take = Math.max(1, Math.min(maxRows, n));
    int[] featLeaf = result.resolvedFeatureLeafOrder();
    int[] pos = new int[n];
    Arrays.fill(pos, Integer.MAX_VALUE);
    for (int i = 0; i < featLeaf.length && i < n; i++) {
      int feat = featLeaf[i];
      if (feat >= 0 && feat < n) {
        pos[feat] = i;
      }
    }
    List<Integer> idxs = new ArrayList<>(take);
    for (int i = 0; i < take; i++) {
      idxs.add(i);
    }
    idxs.sort(Comparator
        .comparingInt((Integer i) -> pos[i])
        .thenComparingInt(i -> i));
    int[] out = new int[idxs.size()];
    for (int i = 0; i < idxs.size(); i++) {
      out[i] = idxs.get(i);
    }
    return out;
  }

  /** Dendrogram over the currently plotted feature subset (for left-tree drawing). */
  private SamplePatternEngine.Dendrogram dendrogramForVisibleFeatures(int[] rows) {
    if (rows == null || rows.length < 2) {
      return null;
    }
    SamplePatternEngine.Dendrogram full = result.featureDendrogram();
    if (full != null && !full.isEmpty() && rows.length == result.selectedFeatures().size()) {
      return full;
    }
    double[][] matrix = result.sampleFeature();
    int nS = matrix.length;
    double[][] sub = new double[nS][rows.length];
    for (int s = 0; s < nS; s++) {
      for (int r = 0; r < rows.length; r++) {
        sub[s][r] = matrix[s][rows[r]];
      }
    }
    return SamplePatternEngine.hierarchicalCluster(
        SamplePatternEngine.featureDistanceFromCorrelation(sub));
  }

  private void updateStatus() {
    if (stickyStatus != null && !stickyStatus.isBlank()) {
      statusLabel.setText(stickyStatus);
      return;
    }
    int featureCount = result.selectedFeatures().size();
    String setNote = sharedSetColumns.isEmpty()
        ? ""
        : String.format(Locale.ROOT, " · %d shared sets", sharedSetColumns.size());
    statusLabel.setText(String.format(Locale.ROOT,
        "%d samples · showing %d / %d features · %s=%d · %s%s · zoom %.0f%%",
        result.tracks().size(),
        plotRows,
        featureCount,
        clusterBarLabel.toLowerCase(Locale.ROOT),
        result.k(),
        result.hasMutationEffects()
            ? "mutation effect"
            : (result.zScored() ? "z-score" : "raw values"),
        setNote,
        zoom * 100));
  }

  private void drawLegend(
      GraphicsContext g, double x, double y, double width, double height, Color ink, Color muted) {
    if (result.hasMutationEffects()) {
      drawEffectLegend(g, x, y, width, height, ink, muted);
      return;
    }
    int steps = 64;
    for (int i = 0; i < steps; i++) {
      double t = i / (double) (steps - 1);
      double v = result.zScored() ? (-Z_CLIP + t * 2 * Z_CLIP) : t;
      g.setFill(valueColor(v));
      g.fillRect(x + i * (width / steps), y, width / steps + 0.5, height);
    }
    g.setStroke(muted);
    g.setLineWidth(1);
    g.strokeRect(x, y, width, height);
    g.setFill(ink);
    g.setFont(javafx.scene.text.Font.font(10));
    double labelY = y + height + 11;
    if (result.zScored()) {
      g.fillText(String.format(Locale.ROOT, "−%.1f", Z_CLIP), x, labelY);
      g.fillText("0", x + width / 2 - 3, labelY);
      g.fillText(String.format(Locale.ROOT, "+%.1f", Z_CLIP), x + width - 18, labelY);
    } else {
      g.fillText("low", x, labelY);
      g.fillText("high", x + width - 22, labelY);
    }
  }

  private void drawEffectLegend(
      GraphicsContext g, double x, double y, double width, double height, Color ink, Color muted) {
    VariantEffectVisuals.LegendEntry[] entries = VariantEffectVisuals.legendEntries();
    int n = entries.length;
    double swatchW = Math.min(18, width / (n * 3.5));
    double gap = 6;
    double cursor = x;
    g.setFont(javafx.scene.text.Font.font(9));
    for (VariantEffectVisuals.LegendEntry entry : entries) {
      g.setFill(entry.color());
      g.fillRect(cursor, y, swatchW, height);
      g.setStroke(muted);
      g.strokeRect(cursor, y, swatchW, height);
      g.setFill(ink);
      g.fillText(entry.label(), cursor + swatchW + 3, y + height - 3);
      double textW = entry.label().length() * 5.2;
      cursor += swatchW + 3 + textW + gap;
      if (cursor > x + width) {
        break;
      }
    }
  }

  /** Color bar + value labels + optional shared-set legend + gap before annotation strips. */
  private static double legendBlockHeight(int sharedSetCount) {
    double setLegend = sharedSetCount <= 0
        ? 0
        : ((sharedSetCount + 3) / 4) * SET_LEGEND_ROW_H + 6;
    return LEGEND_H + LEGEND_LABEL_H + setLegend + LEGEND_TO_ANNOT_GAP;
  }

  private void drawAnnotationBars(GraphicsContext g, boolean showGroups, Color muted) {
    int[] leaf = result.leafOrder();
    List<SampleTrack> tracks = result.tracks();
    SampleRegistry registry = ServiceRegistry.getInstance().getSampleRegistry();

    double y = sampleTreeY + SAMPLE_TREE_H + 4;
    groupsAnnotY = -1;
    if (showGroups) {
      groupsAnnotY = y;
      g.setFill(muted);
      g.setFont(javafx.scene.text.Font.font(10));
      g.fillText("Groups", 8, y + ANNOT_H - 2);
      for (int col = 0; col < leaf.length; col++) {
        SampleTrack track = tracks.get(leaf[col]);
        g.setFill(groupColor(track, registry));
        g.fillRect(heatX + col * colW, y, Math.max(1, colW), ANNOT_H);
      }
      g.setStroke(muted.deriveColor(0, 1, 1, 0.35));
      g.strokeRect(heatX, y, heatW, ANNOT_H);
      y += ANNOT_H + ANNOT_GAP;
    }

    patternAnnotY = y;
    g.setFill(muted);
    g.setFont(javafx.scene.text.Font.font(10));
    g.fillText(clusterBarLabel, 8, y + ANNOT_H - 2);
    int[] clusters = result.clusterOfTrack();
    for (int col = 0; col < leaf.length; col++) {
      int sampleIdx = leaf[col];
      int cluster = clusters[sampleIdx];
      g.setFill(patternColor(cluster));
      g.fillRect(heatX + col * colW, y, Math.max(1, colW), ANNOT_H);
    }
    g.setStroke(muted.deriveColor(0, 1, 1, 0.35));
    g.strokeRect(heatX, y, heatW, ANNOT_H);
  }

  private void drawSampleDendrogram(GraphicsContext g, Color muted) {
    SamplePatternEngine.Dendrogram tree = result.sampleDendrogram();
    if (tree == null || tree.isEmpty() || colW <= 0) {
      return;
    }
    drawDendrogram(g, tree, true, heatX, sampleTreeY, heatW, SAMPLE_TREE_H, muted);
  }

  private void drawFeatureDendrogram(GraphicsContext g, Color muted) {
    if (rowDendrogram == null || rowDendrogram.isEmpty() || rowH <= 0) {
      return;
    }
    drawDendrogram(g, rowDendrogram, false, featureTreeX, heatY, FEATURE_TREE_W, heatH, muted);
  }

  /**
   * Classic UPGMA dendrogram. {@code horizontal=true}: leaves along X (samples on top).
   * {@code horizontal=false}: leaves along Y (features on the left); tree grows right→left
   * into the heat body.
   */
  private void drawDendrogram(
      GraphicsContext g,
      SamplePatternEngine.Dendrogram tree,
      boolean horizontal,
      double x,
      double y,
      double w,
      double h,
      Color muted) {
    int n = tree.leafCount();
    if (n < 2 || w <= 1 || h <= 1) {
      return;
    }
    int[] leafPos = new int[n];
    Arrays.fill(leafPos, -1);
    for (int i = 0; i < tree.leafOrder().length && i < n; i++) {
      int leaf = tree.leafOrder()[i];
      if (leaf >= 0 && leaf < n) {
        leafPos[leaf] = i;
      }
    }
    double maxH = 0;
    for (double hh : tree.height()) {
      if (Double.isFinite(hh) && hh > maxH) {
        maxH = hh;
      }
    }
    if (!(maxH > 0)) {
      maxH = 1;
    }

    int nodeCount = 2 * n - 1;
    double[] center = new double[nodeCount];
    double[] nodeHeight = new double[nodeCount];
    for (int leaf = 0; leaf < n; leaf++) {
      int pos = leafPos[leaf] >= 0 ? leafPos[leaf] : leaf;
      center[leaf] = (pos + 0.5) / n;
      nodeHeight[leaf] = 0;
    }
    for (int m = 0; m < n - 1; m++) {
      int left = tree.left()[m];
      int right = tree.right()[m];
      int id = n + m;
      center[id] = 0.5 * (center[left] + center[right]);
      nodeHeight[id] = tree.height()[m];
    }

    g.setStroke(muted);
    g.setLineWidth(1);
    for (int m = 0; m < n - 1; m++) {
      int left = tree.left()[m];
      int right = tree.right()[m];
      int id = n + m;
      double hMerge = nodeHeight[id] / maxH;
      double hLeft = nodeHeight[left] / maxH;
      double hRight = nodeHeight[right] / maxH;
      if (horizontal) {
        double xL = x + center[left] * w;
        double xR = x + center[right] * w;
        double yMerge = y + h - hMerge * h;
        double yL = y + h - hLeft * h;
        double yR = y + h - hRight * h;
        g.strokeLine(xL, yL, xL, yMerge);
        g.strokeLine(xR, yR, xR, yMerge);
        g.strokeLine(xL, yMerge, xR, yMerge);
      } else {
        // Leaves at right edge (against heatmap); root toward the left labels.
        double yL = y + center[left] * h;
        double yR = y + center[right] * h;
        double xMerge = x + w - hMerge * w;
        double xL = x + w - hLeft * w;
        double xR = x + w - hRight * w;
        g.strokeLine(xL, yL, xMerge, yL);
        g.strokeLine(xR, yR, xMerge, yR);
        g.strokeLine(xMerge, yL, xMerge, yR);
      }
    }
  }

  private void drawHeatmapBody(GraphicsContext g) {
    int[] leaf = result.leafOrder();
    double[][] matrix = result.sampleFeature();
    VariantEffect[][] effects = result.hasMutationEffects() ? result.cellEffects() : null;
    double rawMin = Double.POSITIVE_INFINITY;
    double rawMax = Double.NEGATIVE_INFINITY;
    if (effects == null && !result.zScored()) {
      for (int r = 0; r < plotRows; r++) {
        int feat = rowFeatureIndex[r];
        for (int col = 0; col < leaf.length; col++) {
          double v = matrix[leaf[col]][feat];
          if (Double.isFinite(v)) {
            rawMin = Math.min(rawMin, v);
            rawMax = Math.max(rawMax, v);
          }
        }
      }
      if (!(rawMax > rawMin)) {
        rawMin = 0;
        rawMax = 1;
      }
    }

    for (int r = 0; r < plotRows; r++) {
      int feat = rowFeatureIndex[r];
      double y = heatY + r * rowH;
      for (int col = 0; col < leaf.length; col++) {
        int sampleIdx = leaf[col];
        if (effects != null) {
          VariantEffect effect = sampleIdx < effects.length && feat < effects[sampleIdx].length
              ? effects[sampleIdx][feat]
              : null;
          g.setFill(VariantEffectVisuals.color(effect));
        } else {
          double v = matrix[sampleIdx][feat];
          double mapped = result.zScored()
              ? v
              : (v - rawMin) / (rawMax - rawMin);
          g.setFill(valueColor(mapped));
        }
        g.fillRect(heatX + col * colW, y, Math.max(1, colW + 0.5), Math.max(1, rowH + 0.5));
      }
    }
    g.setStroke(AppTheme.chrome().border());
    g.setLineWidth(1);
    g.strokeRect(heatX, heatY, heatW, heatH);
  }

  private void drawLabels(GraphicsContext g, Color ink, Color muted) {
    g.setFont(javafx.scene.text.Font.font(10));
    List<String> features = result.selectedFeatures();
    int labelStep = Math.max(1, (int) Math.ceil(10.0 / Math.max(rowH, 0.1)));
    // Keep gene labels from stacking: reserve COSMIC first, then fill gaps.
    double minGap = Math.max(10.0, Math.min(rowH, 11.0));
    boolean[] placed = new boolean[plotRows];

    for (int r = 0; r < plotRows; r++) {
      String id = features.get(rowFeatureIndex[r]);
      if (!isCosmicFeature(id) || labelCollides(r, placed, minGap)) {
        continue;
      }
      drawGeneLabel(g, id, r, true, ink);
      placed[r] = true;
    }
    for (int r = 0; r < plotRows; r++) {
      if (placed[r] || r % labelStep != 0) {
        continue;
      }
      String id = features.get(rowFeatureIndex[r]);
      if (isCosmicFeature(id) || labelCollides(r, placed, minGap)) {
        continue;
      }
      drawGeneLabel(g, id, r, false, ink);
      placed[r] = true;
    }

    List<SampleTrack> tracks = result.tracks();
    int[] leaf = result.leafOrder();
    int sampleLabelStep = Math.max(1, (int) Math.ceil(12.0 / Math.max(colW, 0.1)));
    g.setFill(muted);
    g.setFont(javafx.scene.text.Font.font(10));
    for (int col = 0; col < leaf.length; col += sampleLabelStep) {
      String name = tracks.get(leaf[col]).getName();
      if (name == null) {
        name = "?";
      }
      String label = name.length() > 12 ? name.substring(0, 11) + "…" : name;
      double x = heatX + col * colW + Math.max(0, (colW - 4) / 2);
      g.save();
      g.translate(x, heatY + heatH + 8);
      g.rotate(45);
      g.fillText(label, 0, 0);
      g.restore();
    }
  }

  private void drawGeneLabel(
      GraphicsContext g, String id, int row, boolean cosmic, Color ink) {
    String label = id.length() > 12 ? id.substring(0, 11) + "…" : id;
    double yy = heatY + row * rowH + Math.min(rowH, 11);
    g.setFill(cosmic ? GeneColors.COSMIC_COLOR : ink);
    g.setFont(javafx.scene.text.Font.font(
        null,
        cosmic ? javafx.scene.text.FontWeight.BOLD : javafx.scene.text.FontWeight.NORMAL,
        10));
    g.fillText(label, 4, yy);
  }

  /** True when placing a label at {@code row} would sit too close to an already placed label. */
  private boolean labelCollides(int row, boolean[] placed, double minGap) {
    double y = heatY + row * rowH + rowH * 0.5;
    for (int i = 0; i < placed.length; i++) {
      if (!placed[i]) {
        continue;
      }
      double yi = heatY + i * rowH + rowH * 0.5;
      if (Math.abs(y - yi) < minGap) {
        return true;
      }
    }
    return false;
  }

  /** True when the feature id (or its marker gene name) is in the COSMIC Cancer Gene Census. */
  private boolean isCosmicFeature(String featureId) {
    if (featureId == null || featureId.isBlank()) {
      return false;
    }
    if (CosmicGenes.isCosmicGene(featureId)) {
      return true;
    }
    GroupStatResult.Row row = markerByUnit.get(featureId);
    if (row != null && row.geneName() != null && CosmicGenes.isCosmicGene(row.geneName())) {
      return true;
    }
    return false;
  }

  /**
   * Build membership columns for pathways/complexes shared by ≥2 currently plotted genes.
   * Prefer complexes, then smaller pathways (via {@link GeneSetIndex#sharedSets} ordering).
   */
  private void rebuildSharedSetColumns() {
    if (!GeneSetIndex.isAvailable() || plotRows <= 0) {
      sharedSetColumns = List.of();
      rowInSharedSet = new boolean[0][0];
      return;
    }
    List<String> genes = visibleGeneSymbols();
    List<GeneSetIndex.SharedSetHit> hits = GeneSetIndex.sharedSets(genes, 2);
    List<GeneSetIndex.SharedSetHit> chosen = new ArrayList<>(MAX_SET_COLUMNS);
    for (GeneSetIndex.SharedSetHit hit : hits) {
      if (hit.set() != null && hit.set().isComplex() && chosen.size() < MAX_SET_COLUMNS) {
        chosen.add(hit);
      }
    }
    for (GeneSetIndex.SharedSetHit hit : hits) {
      if (chosen.size() >= MAX_SET_COLUMNS) {
        break;
      }
      if (hit.set() != null && !hit.set().isComplex()) {
        chosen.add(hit);
      }
    }
    sharedSetColumns = List.copyOf(chosen);

    int nSets = sharedSetColumns.size();
    rowInSharedSet = new boolean[plotRows][nSets];
    List<String> features = result.selectedFeatures();
    for (int r = 0; r < plotRows; r++) {
      String symbol = featureGeneSymbol(features.get(rowFeatureIndex[r]));
      if (symbol == null) {
        continue;
      }
      for (int c = 0; c < nSets; c++) {
        GeneSetEntry set = sharedSetColumns.get(c).set();
        rowInSharedSet[r][c] = set.genes().contains(symbol);
      }
    }
  }

  private void drawSharedSetColumns(GraphicsContext g, Color muted) {
    if (sharedSetColumns.isEmpty() || setAnnotW <= 0) {
      return;
    }
    int nSets = sharedSetColumns.size();
    for (int c = 0; c < nSets; c++) {
      double x = setAnnotX + c * (SET_COL_W + SET_COL_GAP);
      Color color = setColumnColor(c);
      g.setStroke(muted.deriveColor(0, 1, 1, 0.35));
      g.setLineWidth(1);
      g.strokeRect(x, heatY, SET_COL_W, heatH);
      for (int r = 0; r < plotRows; r++) {
        if (!rowInSharedSet[r][c]) {
          continue;
        }
        double y = heatY + r * rowH;
        double pad = Math.max(0.5, Math.min(2, rowH * 0.15));
        g.setFill(color);
        g.fillRect(x + 1, y + pad, Math.max(1, SET_COL_W - 2), Math.max(1, rowH - 2 * pad));
      }
    }
  }

  private void drawSharedSetLegend(GraphicsContext g, Color ink, Color muted) {
    if (sharedSetColumns.isEmpty()) {
      return;
    }
    double y0 = TOP_MARGIN + LEGEND_H + LEGEND_LABEL_H + 4;
    double x0 = 8;
    double maxX = Math.max(heatX + heatW, 400);
    double x = x0;
    double y = y0;
    g.setFont(javafx.scene.text.Font.font(9));
    g.setFill(muted);
    g.fillText("Shared sets (columns after gene names):", x0, y);
    y += SET_LEGEND_ROW_H;
    x = x0;
    for (int c = 0; c < sharedSetColumns.size(); c++) {
      GeneSetIndex.SharedSetHit hit = sharedSetColumns.get(c);
      GeneSetEntry set = hit.set();
      String kind = set.isComplex() ? "C" : "P";
      String name = set.name();
      if (name.length() > 28) {
        name = name.substring(0, 27) + "…";
      }
      String label = kind + " · " + name + " (" + hit.hitCount() + ")";
      double textW = label.length() * 5.1;
      double itemW = 12 + textW + 14;
      if (x > x0 && x + itemW > maxX) {
        x = x0;
        y += SET_LEGEND_ROW_H;
      }
      g.setFill(setColumnColor(c));
      g.fillRect(x, y - 8, 9, 9);
      g.setStroke(muted.deriveColor(0, 1, 1, 0.4));
      g.strokeRect(x, y - 8, 9, 9);
      g.setFill(ink);
      g.fillText(label, x + 12, y);
      x += itemW;
    }
  }

  private static Color setColumnColor(int index) {
    if (index < 0) {
      return Color.GRAY;
    }
    return SET_PALETTE[index % SET_PALETTE.length];
  }

  private List<String> visibleGeneSymbols() {
    List<String> features = result.selectedFeatures();
    List<String> genes = new ArrayList<>(plotRows);
    for (int r = 0; r < plotRows; r++) {
      String symbol = featureGeneSymbol(features.get(rowFeatureIndex[r]));
      if (symbol != null && !symbol.isBlank()) {
        genes.add(symbol);
      }
    }
    return genes;
  }

  private String featureGeneSymbol(String featureId) {
    if (featureId == null || featureId.isBlank()) {
      return null;
    }
    GroupStatResult.Row row = markerByUnit.get(featureId);
    if (row != null && row.geneName() != null && !row.geneName().isBlank()) {
      return row.geneName();
    }
    return featureId;
  }

  private String sharedSetHoverLines(String featureId) {
    if (sharedSetColumns.isEmpty()) {
      return "";
    }
    String symbol = featureGeneSymbol(featureId);
    if (symbol == null) {
      return "";
    }
    StringBuilder sb = new StringBuilder();
    for (GeneSetIndex.SharedSetHit hit : sharedSetColumns) {
      if (hit.set().genes().contains(symbol)) {
        sb.append('\n').append(hit.summary());
      }
    }
    return sb.toString();
  }

  private List<InfoModal.Section> helpSections() {
    boolean groupComparison = "Cohort".equalsIgnoreCase(clusterBarLabel);
    int nSamples = result.tracks() != null ? result.tracks().size() : 0;
    int nFeatures = result.selectedFeatures() != null ? result.selectedFeatures().size() : 0;
    int shown = plotRows > 0 ? plotRows : Math.min(DEFAULT_MAX_ROWS, nFeatures);
    int cosmicCount = 0;
    if (result.selectedFeatures() != null) {
      for (String id : result.selectedFeatures()) {
        if (isCosmicFeature(id)) {
          cosmicCount++;
        }
      }
    }

    StringBuilder sizes = new StringBuilder();
    if (result.clusterOfTrack() != null && result.k() > 0) {
      int[] counts = new int[result.k()];
      for (int c : result.clusterOfTrack()) {
        if (c >= 0 && c < counts.length) {
          counts[c]++;
        }
      }
      for (int i = 0; i < counts.length; i++) {
        if (i > 0) {
          sizes.append(", ");
        }
        sizes.append(result.clusterLabel(i)).append("=").append(counts[i]);
      }
    }

    List<InfoModal.Section> sections = new ArrayList<>();
    sections.add(new InfoModal.Section(
        "This view",
        (groupComparison
            ? "Group comparison heatmap of differential features × samples from the "
                + "current filtered comparison table."
            : "Pattern discovery heatmap of variable features × samples after unsupervised "
                + "clustering.")
            + " Values are "
            + (result.hasMutationEffects()
                ? "colored by mutation effect (categorical)."
                : (result.zScored()
                    ? "feature-wise z-scores (clipped at ±2.5 for color)."
                    : "raw matrix values."))
            + " Summary: " + (result.summary() != null ? result.summary() : "—")));

    sections.add(new InfoModal.Section(
        "Samples",
        nSamples + " samples are shown as columns."
            + (sizes.length() > 0
                ? " " + clusterBarLabel + " sizes: [" + sizes + "]."
                : "")
            + (groupComparison
                ? " Cohort membership comes from the compared Sample Groups (annotation bar); "
                    + "column order is free hierarchical clustering across all samples so "
                    + "related profiles sit together (cohorts may interleave)."
                : " Columns follow the sample dendrogram from Pattern discovery; the Pattern "
                    + "bar shows the k cluster cut used for markers.")));

    if (groupComparison) {
      sections.add(new InfoModal.Section(
          "Which genes / features",
          "Rows come from the current Group comparison result table (after q / effect / "
              + "direction / top-N filters), in table order of significance (q then p), capped "
              + "at 5 000 features. The Plot features spinner shows the top N of those by "
              + "significance, then reorders them by feature clustering for the plot. "
              + "Currently in matrix: " + nFeatures + " features · showing " + shown
              + " · COSMIC census genes in this matrix: " + cosmicCount + "."));
    } else {
      sections.add(new InfoModal.Section(
          "Which genes / features",
          "1) Optional Min mean filter drops low-mean features. "
              + "2) Keep the Top features most variable across samples (variance). "
              + "3) After clustering samples into Patterns, marker genes (each pattern vs the "
              + "rest) are ranked by q then p and placed first; remaining features keep "
              + "variance order. "
              + "4) Those features are hierarchically clustered for row order. "
              + "The Plot features spinner shows the top N by that significance ranking, "
              + "then places them in dendrogram order. "
              + "Currently in matrix: " + nFeatures + " features · showing " + shown
              + " · COSMIC census genes in this matrix: " + cosmicCount + "."));
    }

    sections.add(new InfoModal.Section(
        "Clustering",
        "Average-linkage (UPGMA) hierarchical clustering on 1 − Pearson correlation. "
            + "Samples are clustered on the selected feature matrix; features are clustered "
            + "across samples. Dendrogram trees are drawn above (samples) and to the left "
            + "(features)."));

    sections.add(new InfoModal.Section(
        "How to read the plot",
        "Top color bar: value scale"
            + (result.hasMutationEffects() ? " (mutation effects)." : " (z-score or raw).")
            + " Annotation strips: Sample Groups (when present) and "
            + clusterBarLabel + ". "
            + "Left labels: feature / gene names — COSMIC Cancer Gene Census genes are shown "
            + "in bold orange (#d16624), matching the genome view. "
            + "Click a gene label or cell to navigate. Hover for sample, feature, value, and "
            + clusterBarLabel.toLowerCase(Locale.ROOT) + "."));

    if (GeneSetIndex.isAvailable()) {
      sections.add(new InfoModal.Section(
          "Shared pathways / complexes",
          "When the optional additions/GENE_SETS pack is installed, columns appear after gene "
              + "names for pathways/complexes that contain at least two of the currently plotted "
              + "genes (up to " + MAX_SET_COLUMNS + "; complexes first). A colored rectangle marks "
              + "membership. The top legend maps each color to the set name. Hover a gene or a "
              + "membership cell for details."));
    }
    return sections;
  }

  private void onMouseMoved(MouseEvent e) {
    if (colW <= 0 || rowH <= 0) {
      return;
    }
    Hit hit = hitTest(e.getX(), e.getY());
    if (hit == null) {
      hoverTip.setText("");
      canvas.setCursor(Cursor.DEFAULT);
      return;
    }
    if (hit.kind == HitKind.GENE || hit.kind == HitKind.CELL) {
      canvas.setCursor(Cursor.HAND);
    } else {
      canvas.setCursor(Cursor.DEFAULT);
    }

    if (hit.kind == HitKind.SET) {
      int setIdx = hit.col;
      int row = hit.row;
      if (setIdx < 0 || setIdx >= sharedSetColumns.size() || row < 0 || row >= plotRows) {
        hoverTip.setText("");
        return;
      }
      GeneSetIndex.SharedSetHit setHit = sharedSetColumns.get(setIdx);
      String feature = result.selectedFeatures().get(featureIndexForRow(row));
      boolean member = rowInSharedSet[row][setIdx];
      hoverTip.setText(feature + "\n" + setHit.summary()
          + (member ? "\nmember of this set" : "\nnot in this set"));
      return;
    }

    if (hit.kind == HitKind.CELL || hit.kind == HitKind.GENE) {
      int sampleIdx = hit.col >= 0 ? result.leafOrder()[hit.col] : -1;
      int feat = featureIndexForRow(hit.row);
      String feature = result.selectedFeatures().get(feat);
      String setLines = sharedSetHoverLines(feature);
      if (hit.kind == HitKind.GENE || sampleIdx < 0) {
        hoverTip.setText(feature + setLines);
        return;
      }
      SampleTrack track = result.tracks().get(sampleIdx);
      double value = result.sampleFeature()[sampleIdx][feat];
      int cluster = result.clusterOfTrack()[sampleIdx];
      SampleRegistry registry = ServiceRegistry.getInstance().getSampleRegistry();
      String groups = groupNames(track, registry);
      String effectLine = "";
      if (result.hasMutationEffects()) {
        VariantEffect[][] effects = result.cellEffects();
        VariantEffect effect = sampleIdx < effects.length && feat < effects[sampleIdx].length
            ? effects[sampleIdx][feat]
            : null;
        effectLine = "\neffect=" + (effect != null ? effect.displayName() : "absent");
      }
      hoverTip.setText(String.format(Locale.ROOT,
          "%s\n%s\n%s%s%s%s\nvalue=%s",
          track.getName(),
          feature,
          result.clusterLabel(cluster),
          groups.isEmpty() ? "" : "\ngroups: " + groups,
          effectLine,
          setLines,
          formatValue(value)));
      return;
    }

    if (hit.col >= 0) {
      int sampleIdx = result.leafOrder()[hit.col];
      SampleTrack track = result.tracks().get(sampleIdx);
      int cluster = result.clusterOfTrack()[sampleIdx];
      SampleRegistry registry = ServiceRegistry.getInstance().getSampleRegistry();
      String groups = groupNames(track, registry);
      hoverTip.setText(String.format(Locale.ROOT,
          "%s\n%s%s",
          track.getName(),
          result.clusterLabel(cluster),
          groups.isEmpty() ? "" : "\ngroups: " + groups));
    }
  }

  private void onMouseClicked(MouseEvent e) {
    if (e.getClickCount() < 1 || colW <= 0 || rowH <= 0) {
      return;
    }
    Hit hit = hitTest(e.getX(), e.getY());
    if (hit == null) {
      return;
    }
    if (hit.kind == HitKind.GENE || hit.kind == HitKind.CELL) {
      navigateToFeature(result.selectedFeatures().get(featureIndexForRow(hit.row)));
      return;
    }
    if (hit.kind == HitKind.SET && hit.col >= 0 && hit.col < sharedSetColumns.size()) {
      stickyStatus = sharedSetColumns.get(hit.col).summary();
      updateStatus();
      return;
    }
    if (hit.col >= 0 && hit.kind == HitKind.SAMPLE) {
      int sampleIdx = result.leafOrder()[hit.col];
      SampleTrack track = result.tracks().get(sampleIdx);
      int cluster = result.clusterOfTrack()[sampleIdx];
      SampleRegistry registry = ServiceRegistry.getInstance().getSampleRegistry();
      String groups = groupNames(track, registry);
      stickyStatus = String.format(Locale.ROOT,
          "%s · %s%s",
          track.getName(),
          result.clusterLabel(cluster),
          groups.isEmpty() ? "" : " · groups: " + groups);
      updateStatus();
    }
  }

  private int featureIndexForRow(int row) {
    if (rowFeatureIndex != null && row >= 0 && row < rowFeatureIndex.length) {
      return rowFeatureIndex[row];
    }
    return row;
  }

  private Hit hitTest(double x, double y) {
    int nSamples = result.tracks().size();
    if (x >= heatX && x < heatX + heatW) {
      int col = (int) ((x - heatX) / colW);
      if (col < 0 || col >= nSamples) {
        return null;
      }
      if (y >= heatY && y < heatY + heatH) {
        int row = (int) ((y - heatY) / rowH);
        if (row < 0 || row >= plotRows) {
          return null;
        }
        return new Hit(HitKind.CELL, col, row);
      }
      if (groupsAnnotY >= 0 && y >= groupsAnnotY && y < groupsAnnotY + ANNOT_H) {
        return new Hit(HitKind.SAMPLE, col, -1);
      }
      if (patternAnnotY >= 0 && y >= patternAnnotY && y < patternAnnotY + ANNOT_H) {
        return new Hit(HitKind.SAMPLE, col, -1);
      }
      if (y >= heatY + heatH && y < heatY + heatH + BOTTOM_MARGIN) {
        return new Hit(HitKind.SAMPLE, col, -1);
      }
      return null;
    }
    if (!sharedSetColumns.isEmpty()
        && setAnnotW > 0
        && x >= setAnnotX
        && x < setAnnotX + sharedSetColumns.size() * (SET_COL_W + SET_COL_GAP)
        && y >= heatY
        && y < heatY + heatH) {
      int setCol = (int) ((x - setAnnotX) / (SET_COL_W + SET_COL_GAP));
      int row = (int) ((y - heatY) / rowH);
      if (setCol >= 0 && setCol < sharedSetColumns.size() && row >= 0 && row < plotRows) {
        return new Hit(HitKind.SET, setCol, row);
      }
    }
    if (x >= 0 && x < heatX && y >= heatY && y < heatY + heatH) {
      int row = (int) ((y - heatY) / rowH);
      if (row < 0 || row >= plotRows) {
        return null;
      }
      return new Hit(HitKind.GENE, -1, row);
    }
    return null;
  }

  private void navigateToFeature(String featureId) {
    if (featureId == null || featureId.isBlank()) {
      return;
    }
    if (!featureId.contains(":")) {
      stickyStatus = "Navigating to " + featureId;
      updateStatus();
      NavigationCommands.navigateToGene(featureId, true);
      return;
    }
    GroupStatResult.Row row = markerByUnit.get(featureId);
    if (row == null) {
      for (GroupStatResult.Row r : markerByUnit.values()) {
        if (featureId.equals(r.geneName()) || featureId.equals(r.unitId())) {
          row = r;
          break;
        }
      }
    }
    if (row != null && row.chromosome() != null && row.end1Based() > 0) {
      stickyStatus = "Navigating to " + featureId;
      updateStatus();
      NavigationCommands.navigateToPosition(
          row.chromosome(),
          (int) row.start1Based(),
          (int) Math.max(row.start1Based(), row.end1Based()));
      return;
    }
    stickyStatus = "No locus for " + featureId;
    updateStatus();
  }

  private static double clamp01(double v) {
    if (v < 0) {
      return 0;
    }
    if (v > 1) {
      return 1;
    }
    return v;
  }

  private static String formatValue(double v) {
    if (!Double.isFinite(v)) {
      return "NA";
    }
    return String.format(Locale.ROOT, "%.3g", v);
  }

  private Color valueColor(double v) {
    if (!Double.isFinite(v)) {
      return Color.GRAY;
    }
    if (result.zScored()) {
      double t = Math.max(-Z_CLIP, Math.min(Z_CLIP, v)) / Z_CLIP; // [-1,1]
      if (t < 0) {
        return lerp(Color.web("#2166ac"), Color.web("#f7f7f7"), t + 1);
      }
      return lerp(Color.web("#f7f7f7"), Color.web("#b2182b"), t);
    }
    double t = Math.max(0, Math.min(1, v));
    return lerp(Color.web("#f7fbff"), Color.web("#08306b"), t);
  }

  private static Color lerp(Color a, Color b, double t) {
    t = Math.max(0, Math.min(1, t));
    return new Color(
        a.getRed() + (b.getRed() - a.getRed()) * t,
        a.getGreen() + (b.getGreen() - a.getGreen()) * t,
        a.getBlue() + (b.getBlue() - a.getBlue()) * t,
        1.0);
  }

  private static Color patternColor(int cluster) {
    if (cluster < 0) {
      return Color.GRAY;
    }
    return PATTERN_PALETTE[cluster % PATTERN_PALETTE.length];
  }

  private static Color groupColor(SampleTrack track, SampleRegistry registry) {
    if (track == null || registry == null || !track.hasGroup()) {
      return Color.web("#555555");
    }
    SampleGroup group = registry.getSampleGroup(track.getGroupId());
    return group != null ? group.getColor() : Color.web("#555555");
  }

  private static boolean hasAnySampleGroup(List<SampleTrack> tracks) {
    if (tracks == null) {
      return false;
    }
    for (SampleTrack t : tracks) {
      if (t != null && t.hasGroup()) {
        return true;
      }
    }
    return false;
  }

  private static String groupNames(SampleTrack track, SampleRegistry registry) {
    if (track == null || registry == null) {
      return "";
    }
    List<String> names = new ArrayList<>();
    for (int id : track.getGroupIds()) {
      SampleGroup g = registry.getSampleGroup(id);
      if (g != null) {
        names.add(g.getName());
      }
    }
    return String.join(", ", names);
  }

  private static <T> void commitSpinner(Spinner<T> spinner) {
    if (spinner == null || spinner.getValueFactory() == null || spinner.getEditor() == null) {
      return;
    }
    try {
      String text = spinner.getEditor().getText();
      T converted = spinner.getValueFactory().getConverter().fromString(text);
      spinner.getValueFactory().setValue(converted);
    } catch (RuntimeException ignored) {
      // keep previous
    }
  }

  private enum HitKind {
    CELL, GENE, SAMPLE, SET
  }

  private record Hit(HitKind kind, int col, int row) {}
}
