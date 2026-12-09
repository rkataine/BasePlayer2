package org.baseplayer.controllers;

import java.io.File;
import java.nio.file.Path;
import java.util.List;

import org.baseplayer.components.GeneSearchComponent;
import org.baseplayer.components.NavigationUndoComponent;
import org.baseplayer.controllers.commands.FileCommands;
import org.baseplayer.controllers.commands.NavigationCommands;
import org.baseplayer.controllers.commands.ViewCommands;
import org.baseplayer.draw.DrawStack;
import org.baseplayer.draw.GenomicCanvas;
import org.baseplayer.io.UserPreferences;
import org.baseplayer.MainApp;
import org.baseplayer.project.ProjectSessionState;
import org.baseplayer.samples.alignment.FetchManager;
import org.baseplayer.services.DrawStackManager;
import org.baseplayer.services.SampleRegistry;
import org.baseplayer.services.ServiceRegistry;
import org.baseplayer.services.ViewportState;
import org.baseplayer.utils.BaseUtils;
import org.baseplayer.ui.MenuIcons;
import org.baseplayer.ui.theme.AppTheme;
import org.kordamp.ikonli.fontawesome5.FontAwesomeSolid;
import org.kordamp.ikonli.javafx.FontIcon;

import javafx.animation.AnimationTimer;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.event.ActionEvent;
import javafx.event.Event;
import javafx.event.EventHandler;
import javafx.fxml.FXML;
import javafx.geometry.Bounds;
import javafx.geometry.Side;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.Label;
import javafx.scene.control.Labeled;
import javafx.scene.control.Menu;
import javafx.scene.control.MenuBar;
import javafx.scene.control.MenuItem;
import javafx.scene.control.SeparatorMenuItem;
import javafx.scene.control.TextField;
import javafx.scene.control.Tooltip;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Pane;
import javafx.scene.layout.Region;
import javafx.scene.paint.Color;
import javafx.scene.shape.Rectangle;
import javafx.stage.Popup;
import javafx.stage.Stage;
import javafx.stage.Window;
import javafx.util.Duration;

public class MenuBarController {
  @FXML private TextField positionField;
  @FXML private TextField geneSearchField;
  @FXML private Label chromosomeLabel;
  @FXML private HBox positionBox;
  @FXML private Label viewLengthLabel;
  @FXML private MenuBar menuBar;
  @FXML private MenuItem newProjectMenuItem;
  @FXML private MenuItem openProjectMenuItem;
  @FXML private MenuItem openVcfMenuItem;
  @FXML private MenuItem openBamMenuItem;
  @FXML private MenuItem openAb1MenuItem;
  @FXML private MenuItem openBedMenuItem;
  @FXML private MenuItem openBigwigMenuItem;
  @FXML private MenuItem openDirMenuItem;
  @FXML private MenuItem openDragenMenuItem;
  @FXML private MenuItem importSampleGroupsMenuItem;
  @FXML private MenuItem exportSampleGroupsMenuItem;
  @FXML private MenuItem importSampleMetadataMenuItem;
  @FXML private MenuItem exportSampleMetadataMenuItem;
  @FXML private Menu recentFilesMenu;
  @FXML private MenuItem saveProjectMenuItem;
  @FXML private MenuItem saveProjectAsMenuItem;
  @FXML private MenuItem closeMenuItem;
  @FXML private Pane memoryBar;
  @FXML private Button undoButton;
  @FXML private Button redoButton;
  @FXML private Button zoomInButton;
  @FXML private Button zoomOutButton;
  @FXML private Button analysisManagerButton;
  @FXML private Button sampleGroupsButton;
  @FXML private Button copyPositionButton;
  @FXML private Button themeToggleButton;
  private NavigationUndoComponent navigationUndo;

  // Zoom button icons for state updates
  private FontIcon zoomInIcon;
  private FontIcon zoomOutIcon;
  private FontIcon themeToggleIcon;
  private FontIcon analysisManagerIcon;
  private FontIcon sampleGroupsIcon;
  private static final Color ZOOM_IN_ACTIVE = Color.web("#709076");  // Slight green
  private static final Color ZOOM_OUT_ACTIVE = Color.web("#b68454"); // Slight orange
  private static final Color ZOOM_DISABLED = Color.web("#555555");   // Gray
  private static final Color ANALYSIS_MANAGER_ICON = Color.web("#8ab4c8");
  private static final Color SAMPLE_GROUPS_ICON = Color.web("#d0a050");
  
  private static MenuBarController instance;
  private static final DrawStackManager stackManager = ServiceRegistry.getInstance().getDrawStackManager();
  private ContextMenu chromosomeLabelMenu;
  private Rectangle memoryFill;
  private Tooltip memoryTooltip;
  private AnimationTimer memoryMonitor;
  /** When true, next sample paints even if fill width changed by &lt; 1px (e.g. after GC). */
  private boolean forceMemoryRefresh;
  private PauseTransition memoryForceSettleTimer;
  private Popup snackbarPopup;
  private Label snackbarLabel;
  private PauseTransition snackbarHideTimer;
  private final EventHandler<MouseEvent> positionFieldDefocusHandler = this::handleGlobalMousePress;
  private final EventHandler<MouseEvent> chromosomeMenuOutsidePressHandler = this::handleChromosomeMenuOutsidePress;

  private record ParsedPosition(String chromosome, int start, Integer end) {
    boolean isRange() { return end != null; }
  }
  
  // Services
  private SampleRegistry sampleRegistry;
  private ViewportState viewportState;

  public void initialize() {
    instance = this;
    
    // Initialize services
    ServiceRegistry services = ServiceRegistry.getInstance();
    this.sampleRegistry = services.getSampleRegistry();
    this.viewportState = services.getViewportState();
    
    setupMemoryBar();
    new GeneSearchComponent(geneSearchField, viewportState);
    setupPositionField();
    installPositionFieldDefocusHandler();
    navigationUndo = new NavigationUndoComponent(undoButton, redoButton);
    setupZoomButtons();
    setupAnalysisManagerButton();
    setupSampleGroupsButton();
    setupThemeToggleButton();
    setupFileMenuIcons();
    for (Menu menu : menuBar.getMenus()) {
      ensureMenuIconColumns(menu.getItems());
    }
    refreshRecentFilesMenu();
    
    GenomicCanvas.update.addListener((observable, oldValue, newValue) -> {
      Runnable refresh = () -> {
        DrawStack hoverStack = stackManager.getHoverStack();
        if (hoverStack == null) return;
        String chrom = hoverStack.getChromosome() != null ? hoverStack.getChromosome() : "1";
        chromosomeLabel.setText(org.baseplayer.utils.ChromosomeNames.forDisplay(chrom) + ":");
        if (!isEditingPositionField()) {
          syncPositionFieldFromHoverStack();
        }
        updateViewLengthLabel();
        if (navigationUndo != null) navigationUndo.updateButtonStates();
        updateZoomButtonStates();
      };
      if (Platform.isFxApplicationThread()) {
        refresh.run();
      } else {
        Platform.runLater(refresh);
      }
    });
    menuBar.widthProperty().addListener((observable, oldValue, newValue) -> {
      menuBar.setMinWidth(newValue.doubleValue());
      menuBar.setMaxWidth(newValue.doubleValue());
    });
    for (Menu menu : menuBar.getMenus()) {
      menu.addEventHandler(Menu.ON_SHOWING, e -> {
        if (chromosomeLabelMenu != null && chromosomeLabelMenu.isShowing()) {
          chromosomeLabelMenu.hide();
        }
      });
    }
    installMenuBarStageActivation();
  }

  /**
   * Linux/GTK: top-level MenuBar only opens when {@link MainApp#stage} is the
   * focused Stage. With Analysis (or another peer Stage) focused, File/Tools
   * clicks look live but do nothing — activate MainApp and open the hit menu.
   *
   * <p>Scoped to the MenuBar only. A scene-wide {@code toFront} reclaim races
   * iconify and peer Stage raise on Linux/GTK.
   */
  private void installMenuBarStageActivation() {
    if (menuBar == null) {
      return;
    }
    menuBar.addEventFilter(MouseEvent.MOUSE_PRESSED, event -> {
      if (event.getButton() != MouseButton.PRIMARY) {
        return;
      }
      Menu hit = findTopLevelMenuFromTarget(event.getTarget());
      if (hit == null) {
        return;
      }
      Stage main = MainApp.stage;
      if (main != null && main.isShowing() && !main.isFocused()) {
        // Peer Stage (Analysis) held focus — reclaim so the menu can paint.
        main.toFront();
        main.requestFocus();
      }
      // Toggle: second click on the same open menu closes it.
      if (hit.isShowing()) {
        hit.hide();
        event.consume();
        return;
      }
      for (Menu menu : menuBar.getMenus()) {
        if (menu != null && menu != hit && menu.isShowing()) {
          menu.hide();
        }
      }
      // Own show/hide so focus transfer cannot eat the open, and toggle works.
      Platform.runLater(() -> {
        if (!hit.isShowing()) {
          hit.show();
        }
      });
      event.consume();
    });
  }

  private Menu findTopLevelMenuFromTarget(Object target) {
    if (menuBar == null || !(target instanceof Node node)) {
      return null;
    }
    for (Node n = node; n != null && n != menuBar; n = n.getParent()) {
      if (n instanceof Labeled labeled) {
        String text = labeled.getText();
        if (text == null || text.isBlank()) {
          continue;
        }
        for (Menu menu : menuBar.getMenus()) {
          if (menu != null && text.equals(menu.getText())) {
            return menu;
          }
        }
      }
    }
    return null;
  }
  
  private void setupMemoryBar() {
    // Create the fill rectangle that shows used memory (green from the left)
    memoryFill = new Rectangle(0, 0, 0, 10);
    memoryFill.setArcWidth(2);
    memoryFill.setArcHeight(2);
    memoryFill.setMouseTransparent(true);
    memoryBar.getChildren().add(memoryFill);
    
    // Create tooltip for hover
    memoryTooltip = new Tooltip();
    memoryTooltip.setShowDelay(Duration.millis(100));
    Tooltip.install(memoryBar, memoryTooltip);
    memoryTooltip.setText("Memory: calculating...");
    
    // Double-click to run garbage collector, then refresh while GC settles
    memoryBar.setOnMouseClicked(e -> {
      if (e.getClickCount() == 2) {
        runGarbageCollectionAndRefresh();
      }
    });

    memoryMonitor = new AnimationTimer() {
      private long lastSampleNs;

      @Override
      public void handle(long now) {
        // Poll often enough to catch GC; paint only when fill moves ≥1px.
        if (!forceMemoryRefresh && now - lastSampleNs < 100_000_000L) {
          return;
        }
        lastSampleNs = now;
        sampleMemoryUsage();
      }
    };
    memoryMonitor.start();
    Platform.runLater(this::sampleMemoryUsage);
  }

  /** Run GC and keep the memory bar sampling until usage has settled. */
  public static void runGarbageCollectionAndRefresh() {
    System.gc();
    if (instance == null) return;
    instance.forceMemoryRefresh = true;
    instance.sampleMemoryUsage();
    if (instance.memoryForceSettleTimer == null) {
      instance.memoryForceSettleTimer = new PauseTransition(Duration.millis(600));
      instance.memoryForceSettleTimer.setOnFinished(e -> {
        instance.forceMemoryRefresh = false;
        instance.sampleMemoryUsage();
      });
    }
    instance.memoryForceSettleTimer.playFromStart();
  }

  private void sampleMemoryUsage() {
    Runtime rt = Runtime.getRuntime();
    int usedMem = BaseUtils.toMegabytes.apply(rt.totalMemory() - rt.freeMemory());
    int maxMem = BaseUtils.toMegabytes.apply(rt.maxMemory());
    updateMemoryBar(usedMem, maxMem);
  }
  
  private void setupPositionField() {
    if (positionBox != null) {
      positionBox.setFocusTraversable(true);
    }

    chromosomeLabel.addEventHandler(MouseEvent.MOUSE_PRESSED, e -> {
      if (e.getButton() != MouseButton.PRIMARY) return;
      dismissMenuBarMenus();
      clearMenuBarFocus();

      ensureChromosomeMenu();
      if (chromosomeLabelMenu.isShowing()) {
        chromosomeLabelMenu.hide();
      } else {
        Platform.runLater(this::showChromosomeMenu);
      }
      e.consume();
    });

    chromosomeLabel.setStyle("-fx-cursor: hand;");

    positionField.setOnAction(e -> navigateFromPositionField());
    positionField.focusedProperty().addListener((obs, oldFocused, focused) -> {
      if (!focused) {
        syncPositionFieldFromHoverStack();
      }
    });

    if (copyPositionButton != null) {
      copyPositionButton.setText("\u2398");
      copyPositionButton.setTooltip(new Tooltip("Copy current locus (chr:start-end)"));
      copyPositionButton.setFocusTraversable(false);
    }
  }

  private void ensureChromosomeMenu() {
    if (chromosomeLabelMenu != null) return;
    chromosomeLabelMenu = new ContextMenu();
    chromosomeLabelMenu.setAutoHide(false);
    chromosomeLabelMenu.setOnShown(e -> installChromosomeMenuOutsideHandler());
    chromosomeLabelMenu.setOnHidden(e -> removeChromosomeMenuOutsideHandler());
  }

  private void showChromosomeMenu() {
    if (chromosomeLabel == null || chromosomeLabel.getScene() == null) return;

    ensureChromosomeMenu();
    chromosomeLabelMenu.getItems().clear();
    var refGenomeService = ServiceRegistry.getInstance().getReferenceGenomeService();
    // Already sorted by ReferenceGenome.getStandardChromosomeNames()
    java.util.List<String> chroms = refGenomeService.hasGenome()
        ? refGenomeService.getCurrentGenome().getStandardChromosomeNames()
        : java.util.List.of();

    for (String chrom : chroms) {
      String label = org.baseplayer.utils.ChromosomeNames.forDisplay(chrom);
      MenuItem item = new MenuItem(label);
      MenuIcons.spacer(item);
      item.setOnAction(event -> onChromosomeSelected(chrom));
      chromosomeLabelMenu.getItems().add(item);
    }

    dismissMenuBarMenus();
    chromosomeLabelMenu.show(chromosomeLabel, Side.BOTTOM, 0, 0);
  }

  private void installChromosomeMenuOutsideHandler() {
    Scene scene = chromosomeLabel != null ? chromosomeLabel.getScene() : null;
    if (scene != null) {
      scene.addEventFilter(MouseEvent.MOUSE_PRESSED, chromosomeMenuOutsidePressHandler);
    }
  }

  private void removeChromosomeMenuOutsideHandler() {
    Scene scene = chromosomeLabel != null ? chromosomeLabel.getScene() : null;
    if (scene != null) {
      scene.removeEventFilter(MouseEvent.MOUSE_PRESSED, chromosomeMenuOutsidePressHandler);
    }
  }

  private void handleChromosomeMenuOutsidePress(MouseEvent event) {
    if (chromosomeLabelMenu == null || !chromosomeLabelMenu.isShowing()) return;
    // Owner click is handled by the label toggle; menu items live in another window.
    if (isEventInsideNode(event.getTarget(), chromosomeLabel)) return;
    chromosomeLabelMenu.hide();
  }

  private void dismissMenuBarMenus() {
    if (menuBar == null) return;
    for (Menu menu : menuBar.getMenus()) {
      if (menu != null && menu.isShowing()) {
        menu.hide();
      }
    }
  }

  private void clearMenuBarFocus() {
    if (menuBar == null || !menuBar.isFocused()) return;
    Node sink = positionBox != null ? positionBox : positionField;
    if (sink != null) {
      sink.requestFocus();
    }
  }

  private void installPositionFieldDefocusHandler() {
    if (positionField == null) return;

    positionField.sceneProperty().addListener((obs, oldScene, newScene) -> {
      if (oldScene != null) {
        oldScene.removeEventFilter(MouseEvent.MOUSE_PRESSED, positionFieldDefocusHandler);
      }
      if (newScene != null) {
        newScene.addEventFilter(MouseEvent.MOUSE_PRESSED, positionFieldDefocusHandler);
      }
    });

    Scene scene = positionField.getScene();
    if (scene != null) {
      scene.addEventFilter(MouseEvent.MOUSE_PRESSED, positionFieldDefocusHandler);
    }
  }

  private void handleGlobalMousePress(MouseEvent event) {
    if (positionField == null || !positionField.isFocused()) return;
    if (isEventInsideNode(event.getTarget(), positionField)) return;
    // Keep focus inside the position controls; never arm MenuBar (that flashes File).
    if (isEventInsideNode(event.getTarget(), positionBox != null ? positionBox : chromosomeLabel)) {
      if (positionBox != null) {
        positionBox.requestFocus();
      }
      return;
    }

    Node fallbackFocusTarget = positionBox != null ? positionBox
        : (positionField.getParent() != null ? positionField.getParent() : null);
    if (fallbackFocusTarget != null) {
      fallbackFocusTarget.requestFocus();
    }
  }

  private boolean isEventInsideNode(Object target, Node node) {
    if (!(target instanceof Node current)) return false;
    while (current != null) {
      if (current == node) return true;
      current = current.getParent();
    }
    return false;
  }

  private boolean isEditingPositionField() {
    return positionField != null && positionField.isFocused();
  }

  private void syncPositionFieldFromHoverStack() {
    DrawStack hoverStack = stackManager.getHoverStack();
    if (hoverStack == null || positionField == null) return;
    positionField.setText((int) hoverStack.getViewStart() + "-" + (int) (hoverStack.getViewEnd() - 1));
  }

  private void navigateFromPositionField() {
    ParsedPosition parsed = parsePositionInput(positionField.getText());
    if (parsed == null) return;

    NavigationUndoComponent.pushCurrentNavigationToUndo();

    if (parsed.chromosome != null && !parsed.chromosome.isBlank()) {
      onChromosomeSelected(parsed.chromosome);
    }

    if (parsed.isRange()) {
      NavigationCommands.navigateToPosition(parsed.start, parsed.end);
    } else {
      NavigationCommands.navigateToPosition(parsed.start);
    }
  }

  private ParsedPosition parsePositionInput(String input) {
    if (input == null) return null;

    String text = input.trim();
    if (text.isEmpty()) return null;

    String chromToken = null;
    String coordToken = text;

    int colon = text.indexOf(':');
    if (colon >= 0) {
      chromToken = text.substring(0, colon).trim();
      coordToken = text.substring(colon + 1).trim();
    }

    coordToken = coordToken.replace(",", "").replace("_", "").replace(" ", "");
    if (coordToken.isEmpty()) return null;

    String resolvedChrom = resolveChromosomeToken(chromToken);

    try {
      int dash = coordToken.indexOf('-');
      if (dash >= 0) {
        String s1 = coordToken.substring(0, dash).trim();
        String s2 = coordToken.substring(dash + 1).trim();
        if (s1.isEmpty() || s2.isEmpty()) return null;
        int start = Math.max(1, Integer.parseInt(s1));
        int end = Math.max(1, Integer.parseInt(s2));
        if (end < start) {
          int tmp = start;
          start = end;
          end = tmp;
        }
        return new ParsedPosition(resolvedChrom, start, end);
      }

      int pos = Math.max(1, Integer.parseInt(coordToken));
      return new ParsedPosition(resolvedChrom, pos, null);
    } catch (NumberFormatException ex) {
      return null;
    }
  }

  private String resolveChromosomeToken(String chromToken) {
    if (chromToken == null || chromToken.isBlank()) return null;

    String requested = org.baseplayer.utils.ChromosomeNames.strip(chromToken.trim());
    var refGenomeService = ServiceRegistry.getInstance().getReferenceGenomeService();
    if (!refGenomeService.hasGenome()) {
      return requested;
    }

    for (String chrom : refGenomeService.getCurrentGenome().getChromosomeNames()) {
      if (org.baseplayer.utils.ChromosomeNames.equals(chrom, requested)) {
        return org.baseplayer.utils.ChromosomeNames.strip(chrom);
      }
    }
    return requested;
  }

  @FXML
  private void copyCurrentPosition() {
    DrawStack hoverStack = stackManager.getHoverStack();
    if (hoverStack == null) return;

    String chrom = hoverStack.getChromosome() != null ? hoverStack.getChromosome() : "1";
    String withChr = org.baseplayer.utils.ChromosomeNames.forDisplay(chrom);
    String locus = withChr + ":" + (int) hoverStack.getViewStart() + "-" + (int) (hoverStack.getViewEnd() - 1);

    ClipboardContent content = new ClipboardContent();
    content.putString(locus);
    Clipboard.getSystemClipboard().setContent(content);
    showSnackbar("Copied: " + locus);
  }

  private void showSnackbar(String message) {
    if (menuBar == null || menuBar.getScene() == null) return;
    Window owner = menuBar.getScene().getWindow();
    if (owner == null) return;

    if (snackbarPopup == null) {
      snackbarPopup = new Popup();
      snackbarPopup.setAutoHide(false);
      snackbarPopup.setHideOnEscape(false);

      snackbarLabel = new Label();
      snackbarLabel.setStyle(
          "-fx-text-fill: #f0f0f0;"
              + "-fx-font-size: 12;"
              + "-fx-background-color: rgba(45, 45, 45, 0.96);"
              + "-fx-background-radius: 6;"
              + "-fx-border-color: rgba(170, 170, 170, 0.35);"
              + "-fx-border-radius: 6;"
              + "-fx-padding: 8 12 8 12;");

      HBox root = new HBox(snackbarLabel);
      root.setMouseTransparent(true);
      snackbarPopup.getContent().add(root);

      snackbarHideTimer = new PauseTransition(Duration.millis(1400));
      snackbarHideTimer.setOnFinished(e -> snackbarPopup.hide());
    }

    snackbarLabel.setText(message);

    // Rough width estimate for centering near the copy button.
    double estimatedW = Math.max(120, message.length() * 7.0 + 30.0);

    double x = owner.getX() + 12.0;
    double y = owner.getY() + 40.0;

    Bounds menuBounds = menuBar.localToScreen(menuBar.getBoundsInLocal());
    if (menuBounds != null) {
      y = menuBounds.getMaxY() + 8.0;
    }

    if (copyPositionButton != null) {
      Bounds copyBounds = copyPositionButton.localToScreen(copyPositionButton.getBoundsInLocal());
      if (copyBounds != null) {
        x = copyBounds.getMinX() + (copyBounds.getWidth() - estimatedW) / 2.0;
        y = copyBounds.getMaxY() + 8.0;
      }
    }

    // Clamp into the window bounds to avoid clipping.
    double minX = owner.getX() + 8.0;
    double maxX = owner.getX() + owner.getWidth() - estimatedW - 8.0;
    if (maxX < minX) maxX = minX;
    x = Math.max(minX, Math.min(maxX, x));

    double minY = owner.getY() + 8.0;
    double maxY = owner.getY() + owner.getHeight() - 40.0;
    if (maxY < minY) maxY = minY;
    y = Math.max(minY, Math.min(maxY, y));

    if (!snackbarPopup.isShowing()) {
      snackbarPopup.show(owner, x, y);
    } else {
      snackbarPopup.setX(x);
      snackbarPopup.setY(y);
    }

    snackbarHideTimer.playFromStart();
  }
  
  private void setupFileMenuIcons() {
    MenuIcons.apply(newProjectMenuItem, FontAwesomeSolid.FOLDER_PLUS, "#5b9bd5");
    MenuIcons.apply(openProjectMenuItem, FontAwesomeSolid.FOLDER_OPEN, "#e2b04a");
    MenuIcons.vcf(openVcfMenuItem);
    MenuIcons.bam(openBamMenuItem);
    MenuIcons.ab1(openAb1MenuItem);
    MenuIcons.bed(openBedMenuItem);
    MenuIcons.bigwig(openBigwigMenuItem);
    MenuIcons.directory(openDirMenuItem);
    MenuIcons.directory(openDragenMenuItem);
    MenuIcons.apply(importSampleGroupsMenuItem, FontAwesomeSolid.USERS, "#d0a050");
    MenuIcons.apply(exportSampleGroupsMenuItem, FontAwesomeSolid.FILE_EXPORT, "#d0a050");
    MenuIcons.apply(importSampleMetadataMenuItem, FontAwesomeSolid.TABLE, "#d0a050");
    MenuIcons.apply(exportSampleMetadataMenuItem, FontAwesomeSolid.FILE_EXPORT, "#d0a050");
    sampleRegistry.sampleGroupsRevisionProperty().addListener(
        (obs, o, n) -> {
          updateExportSampleGroupsMenuVisibility();
          updateExportSampleMetadataMenuVisibility();
        });
    updateExportSampleGroupsMenuVisibility();
    updateExportSampleMetadataMenuVisibility();
    MenuIcons.apply(recentFilesMenu, FontAwesomeSolid.HISTORY, "#8a94a6");
    MenuIcons.apply(saveProjectMenuItem, FontAwesomeSolid.SAVE, "#6aab73");
    MenuIcons.apply(saveProjectAsMenuItem, FontAwesomeSolid.FILE_EXPORT, "#5b9bd5");
    MenuIcons.apply(closeMenuItem, FontAwesomeSolid.TIMES, "#c07070");
    // Replace Modena's black ▶ chevron with a plain ">" (Cursor-style).
    for (Menu top : menuBar.getMenus()) {
      top.setOnShown(e -> Platform.runLater(() -> installPlainSubmenuChevrons(top)));
    }
  }

  /** Swap each nested Menu's right-side arrow Region for a plain ">" label. */
  private static void installPlainSubmenuChevrons(Menu parent) {
    if (parent == null) {
      return;
    }
    for (MenuItem item : parent.getItems()) {
      if (!(item instanceof Menu submenu)) {
        continue;
      }
      Node row = submenu.getStyleableNode();
      if (row == null) {
        continue;
      }
      Node right = row.lookup(".right-container");
      if (!(right instanceof Pane pane)) {
        continue;
      }
      if (pane.getChildren().size() == 1
          && pane.getChildren().get(0) instanceof Label existing
          && ">".equals(existing.getText())) {
        continue;
      }
      Label chevron = new Label(">");
      chevron.getStyleClass().add("submenu-chevron");
      chevron.setTextFill(AppTheme.chrome().muted());
      chevron.setMinWidth(Region.USE_PREF_SIZE);
      chevron.setStyle(
          "-fx-background-color: transparent; -fx-padding: 0; -fx-font-size: 13px;");
      pane.setStyle("-fx-background-color: transparent;");
      pane.getChildren().setAll(chevron);
    }
  }

  private static void ensureMenuIconColumns(Iterable<? extends MenuItem> items) {
    if (items == null) return;
    for (MenuItem item : items) {
      if (item instanceof SeparatorMenuItem) continue;
      MenuIcons.spacer(item);
      if (item instanceof Menu submenu) {
        ensureMenuIconColumns(submenu.getItems());
      }
    }
  }

  private void setupZoomButtons() {
    // Set magnifying glass icons for zoom buttons
    zoomInIcon = new FontIcon(FontAwesomeSolid.SEARCH_PLUS);
    zoomInIcon.setIconSize(14);
    zoomInIcon.setIconColor(ZOOM_IN_ACTIVE);
    zoomInButton.setText("");
    zoomInButton.setGraphic(zoomInIcon);
    
    zoomOutIcon = new FontIcon(FontAwesomeSolid.SEARCH_MINUS);
    zoomOutIcon.setIconSize(14);
    zoomOutIcon.setIconColor(ZOOM_OUT_ACTIVE);
    zoomOutButton.setText("");
    zoomOutButton.setGraphic(zoomOutIcon);
  }

  private void setupAnalysisManagerButton() {
    if (analysisManagerButton == null) {
      return;
    }
    analysisManagerIcon = new FontIcon(FontAwesomeSolid.TABLE);
    analysisManagerIcon.setIconSize(13);
    analysisManagerIcon.setIconColor(ANALYSIS_MANAGER_ICON);
    analysisManagerButton.setText("Analysis");
    analysisManagerButton.setGraphic(analysisManagerIcon);
    analysisManagerButton.setContentDisplay(javafx.scene.control.ContentDisplay.LEFT);
    analysisManagerButton.setGraphicTextGap(6);
    analysisManagerButton.setStyle("-fx-font-size: 12px; -fx-font-weight: bold;");
    analysisManagerButton.setMinWidth(Region.USE_PREF_SIZE);
    if (MainApp.stage != null) {
      MainApp.stage.focusedProperty().addListener((obs, o, n) -> updateAnalysisManagerButtonVisibility());
    }
    ServiceRegistry.getInstance().getSampleRegistry().getSampleTracks()
        .addListener((javafx.collections.ListChangeListener<org.baseplayer.samples.SampleTrack>) c ->
            // Always defer: running inside the list-change notification iterates a
            // list that is still mid-mutation and throws ConcurrentModificationException.
            Platform.runLater(MenuBarController::updateAnalysisManagerButtonVisibility));
    updateAnalysisManagerButtonVisibility();
  }

  public static void updateAnalysisManagerButtonVisibility() {
    if (instance == null || instance.analysisManagerButton == null) {
      return;
    }
    Runnable apply = () -> {
      boolean show =
          org.baseplayer.analysis.manager.AnalysisManagerFacade.shouldShowToolbarButton();
      instance.analysisManagerButton.setVisible(show);
      instance.analysisManagerButton.setManaged(show);
      updateSampleGroupsButtonVisibility();
    };
    if (Platform.isFxApplicationThread()) {
      apply.run();
    } else {
      Platform.runLater(apply);
    }
  }

  private void setupSampleGroupsButton() {
    if (sampleGroupsButton == null) {
      return;
    }
    sampleGroupsIcon = new FontIcon(FontAwesomeSolid.USERS);
    sampleGroupsIcon.setIconSize(13);
    sampleGroupsIcon.setIconColor(SAMPLE_GROUPS_ICON);
    sampleGroupsButton.setText("Sample Groups");
    sampleGroupsButton.setGraphic(sampleGroupsIcon);
    sampleGroupsButton.setContentDisplay(javafx.scene.control.ContentDisplay.LEFT);
    sampleGroupsButton.setGraphicTextGap(6);
    sampleGroupsButton.setStyle("-fx-font-size: 12px; -fx-font-weight: bold;");
    sampleGroupsButton.setMinWidth(Region.USE_PREF_SIZE);
    sampleRegistry.sampleGroupsRevisionProperty().addListener(
        (obs, o, n) -> updateSampleGroupsButtonVisibility());
    updateSampleGroupsButtonVisibility();
  }

  public static void updateSampleGroupsButtonVisibility() {
    if (instance == null || instance.sampleGroupsButton == null) {
      return;
    }
    Runnable apply = () -> {
      boolean show = instance.sampleRegistry != null && instance.sampleRegistry.hasGroupsOrTags();
      instance.sampleGroupsButton.setVisible(show);
      instance.sampleGroupsButton.setManaged(show);
    };
    if (Platform.isFxApplicationThread()) {
      apply.run();
    } else {
      Platform.runLater(apply);
    }
  }

  @FXML
  private void openAnalysisManager() {
    if (org.baseplayer.analysis.manager.MinimizedAnalysisManagerWindow.isMinimized()) {
      org.baseplayer.analysis.manager.MinimizedAnalysisManagerWindow.handleExpand();
    } else {
      org.baseplayer.analysis.manager.AnalysisManagerFacade.bringToFrontOrOpen();
    }
    updateAnalysisManagerButtonVisibility();
  }

  @FXML
  private void openSampleGroups() {
    Window owner = MainApp.stage;
    org.baseplayer.components.sidebars.SampleOrganizationWindow.show(owner);
  }

  @FXML
  private void importSampleGroups() {
    org.baseplayer.io.SampleGroupMappingImporter.chooseAndImport(MainApp.stage);
    updateSampleGroupsButtonVisibility();
    updateExportSampleGroupsMenuVisibility();
  }

  @FXML
  private void exportSampleGroups() {
    org.baseplayer.io.SampleGroupMappingExporter.chooseAndExport(MainApp.stage);
  }

  @FXML
  private void importSampleMetadata() {
    org.baseplayer.io.SampleMetadataImporter.chooseAndImport(MainApp.stage);
    updateExportSampleMetadataMenuVisibility();
  }

  @FXML
  private void exportSampleMetadata() {
    org.baseplayer.io.SampleMetadataExporter.chooseAndExport(MainApp.stage);
  }

  private void updateExportSampleGroupsMenuVisibility() {
    if (exportSampleGroupsMenuItem == null) {
      return;
    }
    Runnable apply = () -> {
      boolean hasGroups = sampleRegistry != null
          && sampleRegistry.getSampleGroups() != null
          && !sampleRegistry.getSampleGroups().isEmpty();
      exportSampleGroupsMenuItem.setDisable(!hasGroups);
    };
    if (Platform.isFxApplicationThread()) {
      apply.run();
    } else {
      Platform.runLater(apply);
    }
  }

  private void updateExportSampleMetadataMenuVisibility() {
    if (exportSampleMetadataMenuItem == null) {
      return;
    }
    Runnable apply = () -> {
      boolean hasMeta = sampleRegistry != null
          && !sampleRegistry.getMetadataFieldNames().isEmpty();
      exportSampleMetadataMenuItem.setDisable(!hasMeta);
    };
    if (Platform.isFxApplicationThread()) {
      apply.run();
    } else {
      Platform.runLater(apply);
    }
  }

  private void setupThemeToggleButton() {
    updateThemeIcon();
  }
  
  private void updateThemeIcon() {
    // Show sun icon in dark mode (click to get light mode)
    // Show moon icon in light mode (click to get dark mode)
    if (MainApp.darkMode) {
      themeToggleIcon = new FontIcon(FontAwesomeSolid.SUN);
    } else {
      themeToggleIcon = new FontIcon(FontAwesomeSolid.MOON);
    }
    themeToggleIcon.setIconSize(14);
    themeToggleIcon.setIconColor(Color.web("#cccccc"));
    themeToggleButton.setText("");
    themeToggleButton.setGraphic(themeToggleIcon);
  }

  
  private void updateZoomButtonStates() {
    if (stackManager.getHoverStack() == null || zoomInIcon == null || zoomOutIcon == null) return;
    
    var stack = stackManager.getHoverStack();
    
    // Check if can zoom in (not already at minimum zoom)
    boolean canZoomIn = stack.getViewLength() > GenomicCanvas.minZoom * 1.1;
    zoomInIcon.setIconColor(canZoomIn ? ZOOM_IN_ACTIVE : ZOOM_DISABLED);
    zoomInButton.setDisable(!canZoomIn);
    
    // Check if can zoom out (not already showing full chromosome)
    boolean canZoomOut = stack.getViewLength() < stack.chromSize * 0.99;
    zoomOutIcon.setIconColor(canZoomOut ? ZOOM_OUT_ACTIVE : ZOOM_DISABLED);
    zoomOutButton.setDisable(!canZoomOut);
  }
  
  public static void updateMemoryBar(int usedMem, int maxMem) {
    if (instance == null || instance.memoryBar == null || instance.memoryFill == null) return;
    if (maxMem <= 0) return;

    double proportion = (double) usedMem / maxMem;
    double barWidth = instance.memoryBar.getWidth();
    double barHeight = instance.memoryBar.getHeight();
    if (barWidth <= 0) return;

    // Green fill from left showing used memory
    double usedWidth = Math.max(1, barWidth * proportion); // At least 1 pixel
    // Skip paint when usage moved less than one pixel of bar width (unless forced, e.g. GC).
    if (!instance.forceMemoryRefresh
        && instance.memoryFill.getWidth() > 0
        && Math.abs(usedWidth - instance.memoryFill.getWidth()) < 1.0) {
      return;
    }

    instance.memoryFill.setX(0);
    instance.memoryFill.setY(1);
    instance.memoryFill.setWidth(usedWidth);
    instance.memoryFill.setHeight(barHeight - 2);
    
    // Color based on proportion: green -> yellow -> red
    Color fillColor;
    var chrome = AppTheme.chrome();
    if (proportion < 0.5) {
      fillColor = chrome.success();
    } else if (proportion < 0.8) {
      fillColor = chrome.warning();
    } else {
      fillColor = chrome.danger();
    }
    instance.memoryFill.setFill(fillColor);
    
    // Update tooltip text - use original format from sidebar
    int percent = (int) (Math.round(proportion * 100));
    instance.memoryTooltip.setText("Memory usage:\n" + BaseUtils.formatNumber(usedMem) + " / " + BaseUtils.formatNumber(maxMem) + "MB ( " + percent + "% )");
  }
  
  private void onChromosomeSelected(String chromosome) {
    if (chromosome == null) return;
    
    // Cancel all in-flight fetches before switching chromosome
    FetchManager.get().cancelAll();
    
    // Clear all cached read and coverage data when changing chromosomes
    for (var track : sampleRegistry.getSampleTracks()) {
      for (var sample : track.getSamples()) {
        if (sample.getBamFile() != null) {
          sample.getBamFile().clearAllCaches();
        }
      }
    }
    
    viewportState.setCurrentChromosome(org.baseplayer.utils.ChromosomeNames.strip(chromosome));
    
    // Delegate to NavigationCommands for global chromosome switch
    NavigationCommands.switchChromosome(org.baseplayer.utils.ChromosomeNames.strip(chromosome));
  }
  
  private void updateViewLengthLabel() {
    if (stackManager.getHoverStack() == null || viewLengthLabel == null) return;
    
    long viewLength = (long) stackManager.getHoverStack().getViewLength();
    viewLengthLabel.setText(formatViewLength(viewLength));
  }
  
  private String formatViewLength(long length) {
    if (length >= 1_000_000) {
      return (length / 1_000_000) + "Mb";
    } else if (length >= 1_000) {
      return (length / 1_000) + "Kb";
    } else {
      return length + "bp";
    }
  }
  
  public void openFileMenu(ActionEvent event) {
      MenuItem menuItem = (MenuItem) event.getSource();
      String[] types = menuItem.getId().split("_", 2);
      if (types.length < 2) {
        FileCommands.openFile(menuItem.getId());
        return;
      }
      FileCommands.openFile(types[0], types[1]);
  }

  @FXML
  public void closeApplication(ActionEvent event) {
    ViewCommands.closeWindow();
  }

  @FXML
  public void populateRecentFilesMenu(Event event) {
    refreshRecentFilesMenu();
  }

  private void refreshRecentFilesMenu() {
    if (recentFilesMenu == null) return;

    recentFilesMenu.getItems().clear();
    List<UserPreferences.RecentFile> recentFiles = UserPreferences.getRecentSampleFiles();
    if (recentFiles.isEmpty()) {
      MenuItem emptyItem = new MenuItem("No recent sample files");
      emptyItem.setDisable(true);
      MenuIcons.spacer(emptyItem);
      recentFilesMenu.getItems().add(emptyItem);
      return;
    }

    int shown = 0;
    for (UserPreferences.RecentFile rf : recentFiles) {
      if (rf == null || rf.path() == null || rf.path().isBlank()) continue;
      shown++;
      File file = new File(rf.path());
      String type = rf.fileType() != null ? rf.fileType() : "FILE";
      String itemText = shown + ". " + file.getName() + " [" + type + "]";
      MenuItem item = new MenuItem(itemText);
      MenuIcons.spacer(item);
      item.setOnAction(e -> {
        if (!file.exists() || !file.isFile()) {
          UserPreferences.removeRecentSampleFile(rf.path());
          refreshRecentFilesMenu();
          System.err.println("Recent file not found: " + rf.path());
          return;
        }
        FileCommands.openRecentFile(type, rf.path());
      });
      recentFilesMenu.getItems().add(item);
    }

    if (shown == 0) {
      MenuItem emptyItem = new MenuItem("No recent sample files");
      emptyItem.setDisable(true);
      MenuIcons.spacer(emptyItem);
      recentFilesMenu.getItems().add(emptyItem);
      return;
    }

    recentFilesMenu.getItems().add(new SeparatorMenuItem());
    MenuItem clear = new MenuItem("Clear Recent Samples");
    MenuIcons.spacer(clear);
    clear.setOnAction(e -> {
      UserPreferences.clearRecentSampleFiles();
      refreshRecentFilesMenu();
    });
    recentFilesMenu.getItems().add(clear);
  }
  public void addStack(ActionEvent event) { ViewCommands.addStack(); }
  public void removeStack(ActionEvent event) { ViewCommands.removeStack(); }
  public void setDarkMode(ActionEvent event) { ViewCommands.toggleDarkMode(); }
  public void cleanMemory(ActionEvent event) { runGarbageCollectionAndRefresh(); }

  @FXML
  public void openSampleOpenErrors(ActionEvent event) {
    org.baseplayer.components.SampleOpenFailuresDialog.openFromTools();
  }

  @FXML
  public void clearVariantCache(ActionEvent event) {
    Window owner = MainApp.stage;
    Path projectFile = ProjectSessionState.get().getFile();
    boolean hasDiskCache = projectFile != null
        && org.baseplayer.project.VariantCacheStore.exists(projectFile);
    boolean hasVcfs = org.baseplayer.io.VcfManager.getInstance().hasLoadedVcf();
    boolean hasAnalysis =
        org.baseplayer.analysis.AnalysisSession.get().getAnnotationResult() != null
            || org.baseplayer.analysis.AnalysisSession.get()
                .getResult(org.baseplayer.analysis.AnalysisMode.SIGNAL) != null
            || org.baseplayer.analysis.AnalysisSession.get()
                .getResult(org.baseplayer.analysis.AnalysisMode.MUTATIONS_POINT) != null
            || org.baseplayer.analysis.AnalysisSession.get()
                .getResult(org.baseplayer.analysis.AnalysisMode.MUTATIONS_SV) != null;

    if (!hasDiskCache && !hasVcfs && !hasAnalysis) {
      org.baseplayer.components.AppDialog.info(
          owner,
          "Clear session cache",
          "Nothing to clear.",
          "No project session cache on disk and no loaded variants/analyses.");
      return;
    }

    String where = hasDiskCache
        ? ("Deletes "
            + org.baseplayer.project.VariantCacheStore.cacheDirectory(projectFile).getFileName()
            + " (variants, matrices, analyses) next to the project, and drops in-memory caches.")
        : "No saved project cache on disk. Clears in-memory variant lists and analysis results only.";
    boolean ok = org.baseplayer.components.AppDialog.confirm(
        owner,
        "Clear session cache",
        "Empty session cache?",
        where + " Variants for the current view will reload from the VCF(s).",
        "Clear",
        "Cancel");
    if (!ok) {
      return;
    }

    int deleted = 0;
    String diskError = null;
    if (projectFile != null) {
      try {
        deleted = org.baseplayer.project.VariantCacheStore.clearSessionCache(projectFile);
      } catch (java.io.IOException ex) {
        diskError = ex.getMessage();
      }
    }

    org.baseplayer.io.VcfManager vcf = org.baseplayer.io.VcfManager.getInstance();
    vcf.clearAllVariantCaches();
    org.baseplayer.analysis.AnalysisSession.get().clear();
    if (vcf.hasLoadedVcf()) {
      vcf.loadVariantsForCurrentView();
    }
    GenomicCanvas.update.set(!GenomicCanvas.update.get());

    StringBuilder detail = new StringBuilder();
    if (diskError != null) {
      detail.append("Disk cache: failed — ").append(diskError);
    } else if (projectFile == null) {
      detail.append("Disk cache: none (project not saved).");
    } else {
      detail.append("Disk cache: removed ").append(deleted).append(" file(s).");
    }
    detail.append(" In-memory variants and analyses cleared.");
    org.baseplayer.components.AppDialog.info(
        owner, "Clear session cache", "Session cache emptied.", detail.toString());
  }

  public void clearAllData(ActionEvent event) { FileCommands.newProject(); }
  public void newProject(ActionEvent event) { FileCommands.newProject(); }

  @FXML
  public void openSettings(ActionEvent event) {
    ViewCommands.openSettings();
  }
  
  private long lastZoomInClick = 0;
  private long lastZoomOutClick = 0;
  
  @FXML
  public void zoomIn(ActionEvent event) {
    long now = System.currentTimeMillis();
    boolean isDoubleClick = (now - lastZoomInClick) < 300;
    lastZoomInClick = now;
    
    NavigationCommands.zoomIn(isDoubleClick);
  }
  
  @FXML
  public void zoomOut(ActionEvent event) {
    long now = System.currentTimeMillis();
    boolean isDoubleClick = (now - lastZoomOutClick) < 300;
    lastZoomOutClick = now;
    
    NavigationCommands.zoomOut(isDoubleClick);
  }

  @FXML
  private void minimizeWindow() {
    ViewCommands.minimizeWindow();
  }

  @FXML
  private void maximizeWindow() {
    ViewCommands.maximizeWindow();
  }

  @FXML
  private void closeWindow() {
    ViewCommands.closeWindow();
  }
  
  @FXML
  private void toggleTheme() {
    MainApp.setDarkMode();
    updateThemeIcon();
  }
}
