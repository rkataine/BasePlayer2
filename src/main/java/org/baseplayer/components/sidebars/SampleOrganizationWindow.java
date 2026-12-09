package org.baseplayer.components.sidebars;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.baseplayer.MainApp;
import org.baseplayer.components.AppDialog;
import org.baseplayer.components.ColoredToggle;
import org.baseplayer.draw.GenomicCanvas;
import org.baseplayer.io.SampleDataManager;
import org.baseplayer.io.SampleIntegrityChecker;
import org.baseplayer.io.SampleMapper;
import org.baseplayer.io.SampleMetadataExporter;
import org.baseplayer.io.SampleMetadataImporter;
import org.baseplayer.project.ProjectSessionState;
import org.baseplayer.samples.SampleGroup;
import org.baseplayer.samples.SampleTag;
import org.baseplayer.samples.SampleTrack;
import org.baseplayer.services.SampleRegistry;
import org.baseplayer.services.SampleRegistry.DirectorySegmentMode;
import org.baseplayer.services.ServiceRegistry;
import org.baseplayer.ui.theme.AppTheme;
import org.baseplayer.utils.DrawColors;

import javafx.beans.property.SimpleBooleanProperty;
import javafx.beans.property.SimpleObjectProperty;
import javafx.beans.property.SimpleStringProperty;
import javafx.beans.value.ChangeListener;
import javafx.collections.FXCollections;
import javafx.collections.ListChangeListener;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.geometry.Orientation;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.application.Platform;
import javafx.scene.control.Button;
import javafx.scene.control.ColorPicker;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.SelectionMode;
import javafx.scene.control.SplitPane;
import javafx.scene.control.TableCell;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.control.TextField;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.Tooltip;
import javafx.scene.control.cell.CheckBoxTableCell;
import javafx.scene.control.cell.TextFieldTableCell;
import javafx.scene.input.MouseButton;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.shape.Circle;
import javafx.scene.shape.Rectangle;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.stage.StageStyle;
import javafx.stage.Window;
import javafx.util.converter.DoubleStringConverter;

/**
 * Sample Manager: groups, tags, numeric metadata, and include/exclude/remove.
 * Use Sample Comparison for inheritance roles afterward.
 */
public final class SampleOrganizationWindow {

  private enum MetaOp {
    LT("<"),
    LE("≤"),
    GT(">"),
    GE("≥"),
    EQ("=");

    private final String label;

    MetaOp(String label) {
      this.label = label;
    }

    @Override
    public String toString() {
      return label;
    }
  }

  private static SampleOrganizationWindow openInstance;

  private final Stage stage;
  private final SampleRegistry registry;
  private final ObservableList<SampleGroup> groupItems = FXCollections.observableArrayList();
  private final ObservableList<SampleTrack> memberItems = FXCollections.observableArrayList();
  private final ObservableList<SampleTrack> trackItems = FXCollections.observableArrayList();
  private final ObservableList<String> metadataFields = FXCollections.observableArrayList();
  private final ListView<SampleGroup> groupList = new ListView<>(groupItems);
  private final ListView<SampleTrack> memberList = new ListView<>(memberItems);
  private final TableView<SampleTrack> trackTable = new TableView<>(trackItems);

  {
    // Keep selected-group styling when focus moves to Members / Samples.
    groupList.getStyleClass().add("sample-list");
    memberList.getStyleClass().add("sample-list");
    trackTable.getStyleClass().add("sample-list");
  }
  private final TextField trackFilterField = new TextField();
  private final TextField renameField = new TextField();
  private final ColorPicker groupColorPicker = new ColorPicker();
  private final Label statusLabel = new Label();
  private final ColoredToggle selectAllGroupsCb = new ColoredToggle("Select all");
  private final Map<SampleTag, ToggleButton> tagToggles = new EnumMap<>(SampleTag.class);
  private final Label tagTargetLabel = new Label();
  private final ComboBox<String> filterFieldCombo = new ComboBox<>();
  private final ComboBox<MetaOp> filterOpCombo = new ComboBox<>();
  private final TextField filterValueField = new TextField();
  private final ChangeListener<Number> revisionListener =
      (obs, oldVal, newVal) -> onSampleGroupsRevision();

  private Integer pendingSelectGroupId;
  private boolean updatingGroupColorPicker;
  private boolean updatingTagChecks;
  private boolean syncingSelection;
  private boolean syncingGroupIncludeChecks;
  /** Which list last received a non-empty selection for tag sync. */
  private boolean preferMemberSelection;

  private SampleOrganizationWindow(Window owner) {
    registry = ServiceRegistry.getInstance().getSampleRegistry();
    // Independent stage (no initOwner) so Linux/GTK keeps minimize & maximize.
    stage = new Stage(StageStyle.DECORATED);
    stage.initModality(Modality.NONE);
    stage.setResizable(true);
    stage.setTitle("Sample Manager");
    stage.setMinWidth(960);
    stage.setMinHeight(560);

    Window resolved = owner != null ? owner : MainApp.stage;
    if (resolved != null) {
      resolved.showingProperty().addListener((obs, wasShowing, isShowing) -> {
        if (!isShowing && stage.isShowing()) {
          stage.hide();
        }
      });
    }

    BorderPane root = new BorderPane();
    root.setPadding(new Insets(12));
    // Opaque chrome surface — .filter-panel alone is transparent and shows a white scene fill.
    root.getStyleClass().addAll("root-pane", "dialog-surface", "filter-panel");

    Label title = new Label("Sample Manager");
    title.getStyleClass().add("panel-title");
    Label hint = new Label(
        "Groups, tags, and numeric metadata. Exclude samples from drawing/analysis or remove "
            + "them. Import a TSV (sample_name + numeric columns) or edit values in the table. "
            + "Select by metadata filter, then Include / Exclude / Remove.");
    hint.getStyleClass().add("value-label");
    hint.setWrapText(true);
    VBox header = new VBox(4, title, hint);
    root.setTop(header);

    SplitPane split = new SplitPane(
        buildGroupsPane(), buildMembersPane(), buildTracksPane());
    split.setOrientation(Orientation.HORIZONTAL);
    split.setDividerPositions(0.22, 0.42);
    BorderPane.setMargin(split, new Insets(10, 0, 8, 0));
    root.setCenter(split);
    VBox bottom = new VBox(8, buildTagsPane(), buildMetadataActionsPane(), buildFooter());
    root.setBottom(bottom);

    Scene scene = new Scene(root, 1120, 700);
    applyTheme(scene);
    scene.setFill(AppTheme.chrome().panel());
    stage.setScene(scene);

    groupList.getSelectionModel().selectedItemProperty().addListener((obs, o, n) -> {
      refreshMembers();
      if (n != null) {
        renameField.setText(n.getName());
        updatingGroupColorPicker = true;
        groupColorPicker.setValue(n.getColor());
        updatingGroupColorPicker = false;
        groupColorPicker.setDisable(false);
      } else {
        renameField.clear();
        updatingGroupColorPicker = true;
        groupColorPicker.setValue(Color.web("#4db8ff"));
        updatingGroupColorPicker = false;
        groupColorPicker.setDisable(true);
      }
      updateTagCheckStates();
    });

    trackTable.getSelectionModel().getSelectedItems().addListener(
        (ListChangeListener<SampleTrack>) c -> {
          if (!syncingSelection) {
            onTrackListSelectionChanged();
          }
        });
    memberList.getSelectionModel().getSelectedItems().addListener(
        (ListChangeListener<SampleTrack>) c -> {
          if (!syncingSelection) {
            onMemberListSelectionChanged();
          }
        });
    trackTable.setOnMouseClicked(e -> {
      if (e.getButton() == MouseButton.PRIMARY) {
        preferMemberSelection = false;
        Platform.runLater(this::updateTagCheckStates);
      }
    });
    memberList.setOnMouseClicked(e -> {
      if (e.getButton() == MouseButton.PRIMARY) {
        preferMemberSelection = true;
        // Keep the active group visibly selected while working in Members.
        ensureGroupSelectionPreserved();
        Platform.runLater(this::updateTagCheckStates);
      }
    });

    registry.sampleGroupsRevisionProperty().addListener(revisionListener);
    stage.setOnHidden(e -> {
      registry.sampleGroupsRevisionProperty().removeListener(revisionListener);
      if (openInstance == this) {
        openInstance = null;
      }
    });

    refreshAll(null);
  }

  public static void show(Window owner) {
    if (openInstance != null && openInstance.stage.isShowing()) {
      if (openInstance.stage.isIconified()) {
        openInstance.stage.setIconified(false);
      }
      openInstance.stage.toFront();
      openInstance.stage.requestFocus();
      openInstance.refreshAll(openInstance.preserveSelection());
      return;
    }
    openInstance = new SampleOrganizationWindow(owner);
    openInstance.stage.show();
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

  private VBox buildGroupsPane() {
    Label heading = sectionLabel("Groups");

    selectAllGroupsCb.setTooltip(new Tooltip(
        "Include or exclude all groups from the project"));
    selectAllGroupsCb.setOnChanged(include -> {
      if (syncingGroupIncludeChecks) {
        return;
      }
      registry.setAllGroupsIncludedInProject(Boolean.TRUE.equals(include));
      statusLabel.setText(Boolean.TRUE.equals(include)
          ? "Included all groups in the project."
          : "Excluded all groups from the project.");
      groupList.refresh();
      syncSelectAllCheckbox();
    });

    groupList.setCellFactory(list -> new ListCell<>() {
      private final ColoredToggle includeCb = new ColoredToggle();
      private final Rectangle swatch = new Rectangle(10, 10);
      private final Label nameLabel = new Label();
      private final HBox row = new HBox(6, includeCb, swatch, nameLabel);

      {
        swatch.setArcWidth(2);
        swatch.setArcHeight(2);
        row.setAlignment(Pos.CENTER_LEFT);
        includeCb.setFocusTraversable(false);
        includeCb.setMaxWidth(Region.USE_PREF_SIZE);
        includeCb.setTooltip(new Tooltip(
            "Include this group in the project (drawing + analysis)"));
        includeCb.setOnChanged(included -> {
          if (syncingGroupIncludeChecks) {
            return;
          }
          SampleGroup group = getItem();
          if (group == null) {
            return;
          }
          boolean on = Boolean.TRUE.equals(included);
          registry.setGroupIncludedInProject(group.getId(), on);
          statusLabel.setText(on
              ? "Included \"" + group.getName() + "\" in the project."
              : "Excluded \"" + group.getName() + "\" from the project.");
          nameLabel.setOpacity(on ? 1.0 : 0.45);
          swatch.setOpacity(on ? 1.0 : 0.45);
          syncSelectAllCheckbox();
        });
      }

      @Override
      protected void updateItem(SampleGroup group, boolean empty) {
        super.updateItem(group, empty);
        if (empty || group == null) {
          setText(null);
          setGraphic(null);
          return;
        }
        setText(null);
        swatch.setFill(group.getColor());
        int count = registry.countTracksInGroup(group.getId());
        nameLabel.setText(group.getName() + " (" + count + ")");
        boolean included = group.isIncludedInProject();
        syncingGroupIncludeChecks = true;
        try {
          includeCb.setIndeterminate(false);
          includeCb.setSelected(included);
        } finally {
          syncingGroupIncludeChecks = false;
        }
        nameLabel.setOpacity(included ? 1.0 : 0.45);
        swatch.setOpacity(included ? 1.0 : 0.45);
        setGraphic(row);
      }
    });

    renameField.setPromptText("Selected group name");
    renameField.getStyleClass().add("filter-field");
    renameField.setOnAction(e -> commitRename());
    renameField.focusedProperty().addListener((obs, was, is) -> {
      if (was && !is) {
        commitRename();
      }
    });

    groupColorPicker.setPrefWidth(120);
    groupColorPicker.setDisable(true);
    groupColorPicker.valueProperty().addListener((obs, o, n) -> {
      if (updatingGroupColorPicker || n == null) {
        return;
      }
      SampleGroup selected = selectedGroup();
      if (selected == null) {
        return;
      }
      registry.setGroupColor(selected.getId(), n);
      statusLabel.setText("Updated color for \"" + selected.getName() + "\".");
      refreshAll(selected.getId());
    });

    Button newGroup = secondaryButton("New group");
    newGroup.setOnAction(e -> createEmptyGroup());
    Button deleteGroup = secondaryButton("Delete");
    deleteGroup.setOnAction(e -> deleteSelectedGroup());
    Button fromFolders = secondaryButton("Create from parent folders");
    fromFolders.setOnAction(e -> createFromParentFolders());
    Button fromFile = secondaryButton("Import from file…");
    fromFile.setTooltip(new Tooltip(
        "Text/TSV/CSV with sample name and group name columns (multiple groups OK)"));
    fromFile.setOnAction(e -> importFromMappingFile());
    Button toFile = secondaryButton("Export to file…");
    toFile.setTooltip(new Tooltip(
        "Write sample_name + group_name TSV for re-import"));
    toFile.setOnAction(e -> exportToMappingFile());

    HBox renameRow = new HBox(8, renameField, groupColorPicker);
    HBox.setHgrow(renameField, Priority.ALWAYS);
    renameRow.setAlignment(Pos.CENTER_LEFT);

    HBox row1 = new HBox(8, newGroup, deleteGroup);
    HBox rowFile = new HBox(8, fromFile, toFile);
    VBox pane = new VBox(
        8, heading, selectAllGroupsCb, groupList, renameRow, row1, fromFolders, rowFile);
    VBox.setVgrow(groupList, Priority.ALWAYS);
    pane.setPadding(new Insets(0, 6, 0, 0));

    groupItems.addListener((ListChangeListener<SampleGroup>) c -> syncSelectAllCheckbox());
    syncSelectAllCheckbox();
    return pane;
  }

  private void syncSelectAllCheckbox() {
    int included = 0;
    int total = 0;
    for (SampleGroup group : groupItems) {
      if (group == null) {
        continue;
      }
      total++;
      if (group.isIncludedInProject()) {
        included++;
      }
    }
    syncingGroupIncludeChecks = true;
    try {
      if (total == 0 || included == 0) {
        selectAllGroupsCb.setIndeterminate(false);
        selectAllGroupsCb.setSelected(false);
      } else if (included == total) {
        selectAllGroupsCb.setIndeterminate(false);
        selectAllGroupsCb.setSelected(true);
      } else {
        selectAllGroupsCb.setSelected(false);
        selectAllGroupsCb.setIndeterminate(true);
      }
    } finally {
      syncingGroupIncludeChecks = false;
    }
  }

  private VBox buildMembersPane() {
    Label heading = sectionLabel("Members");
    memberList.getSelectionModel().setSelectionMode(SelectionMode.MULTIPLE);
    memberList.setCellFactory(list -> trackCell());

    Button remove = secondaryButton("Remove from group");
    remove.setOnAction(e -> removeSelectedMembers());

    VBox pane = new VBox(8, heading, memberList, remove);
    VBox.setVgrow(memberList, Priority.ALWAYS);
    pane.setPadding(new Insets(0, 6, 0, 6));
    return pane;
  }

  private VBox buildTracksPane() {
    Label heading = sectionLabel("Samples");
    trackFilterField.setPromptText("Filter by name or path…");
    trackFilterField.getStyleClass().add("filter-field");
    trackFilterField.textProperty().addListener((obs, o, n) -> refreshTrackList());

    trackTable.getSelectionModel().setSelectionMode(SelectionMode.MULTIPLE);
    trackTable.setEditable(true);
    trackTable.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
    rebuildTrackTableColumns();

    Button add = secondaryButton("Add to selected group");
    add.setOnAction(e -> addSelectedTracks());
    Button include = secondaryButton("Include");
    include.setTooltip(new Tooltip("Include selected samples in drawing/analysis"));
    include.setOnAction(e -> setSelectedIncluded(true));
    Button exclude = secondaryButton("Exclude");
    exclude.setTooltip(new Tooltip("Exclude selected samples from drawing/analysis"));
    exclude.setOnAction(e -> setSelectedIncluded(false));
    Button remove = secondaryButton("Remove…");
    remove.setTooltip(new Tooltip("Permanently remove selected sample tracks"));
    remove.setOnAction(e -> removeSelectedTracks());

    HBox actions = new HBox(8, add, include, exclude, remove);
    actions.setAlignment(Pos.CENTER_LEFT);

    VBox pane = new VBox(8, heading, trackFilterField, trackTable, actions);
    VBox.setVgrow(trackTable, Priority.ALWAYS);
    pane.setPadding(new Insets(0, 0, 0, 6));
    return pane;
  }

  private HBox buildMetadataActionsPane() {
    Button importMeta = secondaryButton("Import metadata…");
    importMeta.setOnAction(e -> {
      SampleMetadataImporter.chooseAndImport(stage);
      syncMetadataFieldsFromRegistry();
      rebuildTrackTableColumns();
      refreshTrackList();
    });
    Button exportMeta = secondaryButton("Export metadata…");
    exportMeta.setOnAction(e -> SampleMetadataExporter.chooseAndExport(stage));
    Button checkIntegrity = secondaryButton("Check integrity…");
    checkIntegrity.setTooltip(new Tooltip(
        "Compare included samples for missing file types/variants and metadata"));
    checkIntegrity.setOnAction(e -> {
      var report = SampleIntegrityChecker.checkIncluded(registry);
      SampleIntegrityDialog.show(stage, report);
      statusLabel.setText(report.isClean()
          ? "Integrity check: all " + report.trackCount() + " included sample(s) look consistent."
          : "Integrity check: " + report.tracksWithIssues() + " of "
              + report.trackCount() + " included track(s) have issues.");
    });
    Button mapSamples = secondaryButton("Map samples");
    mapSamples.setTooltip(new Tooltip(
        "Re-match open files onto tracks by name / unique filename parts after renaming"));
    mapSamples.setOnAction(e -> runMapSamples());
    Button addField = secondaryButton("Add field…");
    addField.setOnAction(e -> promptAddMetadataField());

    filterFieldCombo.setPromptText("Field");
    filterFieldCombo.setPrefWidth(110);
    filterOpCombo.getItems().setAll(MetaOp.values());
    filterOpCombo.getSelectionModel().select(MetaOp.LT);
    filterOpCombo.setPrefWidth(64);
    filterValueField.setPromptText("Value");
    filterValueField.getStyleClass().add("filter-field");
    filterValueField.setPrefWidth(80);
    Button selectMatching = secondaryButton("Select matching");
    selectMatching.setOnAction(e -> selectMatchingMetadata());

    HBox row = new HBox(8,
        importMeta, exportMeta, checkIntegrity, mapSamples, addField,
        new Label("Filter:"), filterFieldCombo, filterOpCombo, filterValueField, selectMatching);
    row.setAlignment(Pos.CENTER_LEFT);
    row.setPadding(new Insets(2, 0, 0, 0));
    return row;
  }

  private void rebuildTrackTableColumns() {
    trackTable.getColumns().clear();

    TableColumn<SampleTrack, Boolean> includedCol = new TableColumn<>("In");
    includedCol.setPrefWidth(44);
    includedCol.setMaxWidth(56);
    includedCol.setEditable(true);
    includedCol.setCellValueFactory(cell -> {
      SampleTrack track = cell.getValue();
      SimpleBooleanProperty prop = new SimpleBooleanProperty(
          track != null && track.isIncludedInProject());
      prop.addListener((obs, was, is) -> {
        if (track != null && is != null) {
          registry.setTrackIncludedInProject(track, is);
          trackTable.refresh();
        }
      });
      return prop;
    });
    includedCol.setCellFactory(CheckBoxTableCell.forTableColumn(includedCol));

    TableColumn<SampleTrack, String> nameCol = new TableColumn<>("Sample");
    nameCol.setPrefWidth(160);
    nameCol.setCellValueFactory(cell -> new SimpleStringProperty(
        cell.getValue() != null ? cell.getValue().getDisplayName() : ""));
    nameCol.setCellFactory(col -> new TableCell<>() {
      @Override
      protected void updateItem(String item, boolean empty) {
        super.updateItem(item, empty);
        if (empty || item == null) {
          setText(null);
          setOpacity(1);
          return;
        }
        setText(item);
        SampleTrack track = getTableRow() != null ? getTableRow().getItem() : null;
        setOpacity(track != null && !track.isIncludedInProject() ? 0.45 : 1.0);
      }
    });

    TableColumn<SampleTrack, String> groupsCol = new TableColumn<>("Groups");
    groupsCol.setPrefWidth(120);
    groupsCol.setCellValueFactory(cell -> new SimpleStringProperty(groupSummary(cell.getValue())));

    trackTable.getColumns().add(includedCol);
    trackTable.getColumns().add(nameCol);
    trackTable.getColumns().add(groupsCol);

    for (String field : metadataFields) {
      TableColumn<SampleTrack, Double> metaCol = new TableColumn<>(field);
      metaCol.setPrefWidth(90);
      metaCol.setEditable(true);
      final String fieldName = field;
      metaCol.setCellValueFactory(cell -> {
        SampleTrack track = cell.getValue();
        Double value = track != null ? track.getMetadataValue(fieldName) : null;
        return new SimpleObjectProperty<>(value);
      });
      metaCol.setCellFactory(TextFieldTableCell.forTableColumn(new DoubleStringConverter()));
      metaCol.setOnEditCommit(event -> {
        SampleTrack track = event.getRowValue();
        if (track == null) {
          return;
        }
        registry.setTrackMetadata(track, fieldName, event.getNewValue());
        statusLabel.setText("Set " + fieldName + " on “" + track.getDisplayName() + "”.");
      });
      trackTable.getColumns().add(metaCol);
    }
  }

  private static String groupSummary(SampleTrack track) {
    if (track == null || !track.hasGroup()) {
      return "";
    }
    SampleRegistry registry = ServiceRegistry.getInstance().getSampleRegistry();
    StringBuilder sb = new StringBuilder();
    for (int groupId : track.getGroupIds()) {
      SampleGroup group = registry.getSampleGroup(groupId);
      if (group == null) {
        continue;
      }
      if (sb.length() > 0) {
        sb.append(", ");
      }
      sb.append(group.getName());
    }
    return sb.toString();
  }

  private void syncMetadataFieldsFromRegistry() {
    LinkedHashSet<String> names = new LinkedHashSet<>(metadataFields);
    names.addAll(registry.getMetadataFieldNames());
    metadataFields.setAll(names);
    filterFieldCombo.getItems().setAll(metadataFields);
    if (!metadataFields.isEmpty() && filterFieldCombo.getSelectionModel().getSelectedItem() == null) {
      filterFieldCombo.getSelectionModel().select(0);
    }
  }

  private void promptAddMetadataField() {
    Stage dialog = new Stage(StageStyle.UTILITY);
    dialog.initModality(Modality.WINDOW_MODAL);
    dialog.initOwner(stage);
    dialog.setTitle("Add metadata field");

    TextField nameField = new TextField();
    nameField.setPromptText("e.g. purity");
    nameField.getStyleClass().add("filter-field");

    final boolean[] ok = {false};
    Button cancel = secondaryButton("Cancel");
    cancel.setCancelButton(true);
    cancel.setOnAction(e -> dialog.close());
    Button create = secondaryButton("Add");
    create.setDefaultButton(true);
    create.setOnAction(e -> {
      ok[0] = true;
      dialog.close();
    });
    Region spacer = new Region();
    HBox.setHgrow(spacer, Priority.ALWAYS);
    VBox root = new VBox(10,
        new Label("Field name") {{ getStyleClass().add("section-header"); }},
        nameField,
        new HBox(8, spacer, cancel, create));
    root.setPadding(new Insets(14));
    root.getStyleClass().addAll("root-pane", "dialog-surface", "filter-panel");
    Scene scene = new Scene(root, 320, 140);
    applyTheme(scene);
    scene.setFill(AppTheme.chrome().panel());
    dialog.setScene(scene);
    AppDialog.focusWhenShown(dialog, nameField, true);
    dialog.showAndWait();
    if (!ok[0]) {
      return;
    }
    String name = nameField.getText() == null ? "" : nameField.getText().trim();
    if (name.isEmpty()) {
      return;
    }
    if (!metadataFields.contains(name)) {
      metadataFields.add(name);
    }
    registry.notifyMetadataColumnsChanged();
    syncMetadataFieldsFromRegistry();
    rebuildTrackTableColumns();
    refreshTrackList();
    statusLabel.setText("Added metadata field \"" + name + "\".");
  }

  private void selectMatchingMetadata() {
    String field = filterFieldCombo.getSelectionModel().getSelectedItem();
    MetaOp op = filterOpCombo.getSelectionModel().getSelectedItem();
    String raw = filterValueField.getText() == null ? "" : filterValueField.getText().trim();
    if (field == null || field.isBlank() || op == null || raw.isEmpty()) {
      statusLabel.setText("Choose a metadata field, operator, and numeric value.");
      return;
    }
    double threshold;
    try {
      threshold = Double.parseDouble(raw);
    } catch (NumberFormatException e) {
      statusLabel.setText("Filter value must be numeric.");
      return;
    }
    syncingSelection = true;
    try {
      trackTable.getSelectionModel().clearSelection();
      int matched = 0;
      for (int i = 0; i < trackItems.size(); i++) {
        SampleTrack track = trackItems.get(i);
        Double value = track != null ? track.getMetadataValue(field) : null;
        if (value == null) {
          continue;
        }
        boolean hit = switch (op) {
          case LT -> value < threshold;
          case LE -> value <= threshold;
          case GT -> value > threshold;
          case GE -> value >= threshold;
          case EQ -> value.doubleValue() == threshold;
        };
        if (hit) {
          trackTable.getSelectionModel().select(i);
          matched++;
        }
      }
      preferMemberSelection = false;
      statusLabel.setText("Selected " + matched + " sample(s) where " + field + " " + op + " " + raw + ".");
    } finally {
      syncingSelection = false;
    }
    updateTagCheckStates();
  }

  private void setSelectedIncluded(boolean included) {
    List<SampleTrack> selected = selectedTracks();
    if (selected.isEmpty()) {
      statusLabel.setText("Select one or more samples first.");
      return;
    }
    registry.setTracksIncludedInProject(selected, included);
    trackTable.refresh();
    statusLabel.setText((included ? "Included " : "Excluded ")
        + selected.size() + " sample(s).");
  }

  private void removeSelectedTracks() {
    List<SampleTrack> selected = selectedTracks();
    if (selected.isEmpty()) {
      statusLabel.setText("Select one or more samples to remove.");
      return;
    }
    if (!AppDialog.confirm(
        stage,
        "Remove samples?",
        "Permanently remove " + selected.size() + " sample track(s) from the project?",
        "This cannot be undone (re-open files to restore).")) {
      return;
    }
    List<SampleTrack> ordered = new ArrayList<>(selected);
    ordered.sort(Comparator.comparingInt(registry::getTrackIndex).reversed());
    int removed = 0;
    for (SampleTrack track : ordered) {
      int index = registry.getTrackIndex(track);
      if (index >= 0) {
        SampleDataManager.removeSample(index);
        removed++;
      }
    }
    statusLabel.setText("Removed " + removed + " sample track(s).");
    refreshAll(preserveSelection());
  }

  private VBox buildTagsPane() {
    Label tagsHeading = sectionLabel("Tags");
    tagTargetLabel.getStyleClass().add("value-label");
    tagTargetLabel.setText("Select a sample to edit tags");

    HBox tagRow = new HBox(8);
    tagRow.setAlignment(Pos.CENTER_LEFT);
    for (SampleTag tag : SampleTag.values()) {
      tagRow.getChildren().add(tagToggle(tag));
    }
    Button clearTags = secondaryButton("Clear tags");
    clearTags.setOnAction(e -> clearSelectedTrackTags());
    Region spacer = new Region();
    HBox.setHgrow(spacer, Priority.ALWAYS);
    HBox actions = new HBox(8, tagRow, spacer, clearTags);
    actions.setAlignment(Pos.CENTER_LEFT);

    VBox pane = new VBox(4, tagsHeading, tagTargetLabel, actions);
    pane.setPadding(new Insets(4, 0, 0, 0));
    return pane;
  }

  private ToggleButton tagToggle(SampleTag tag) {
    ToggleButton toggle = new ToggleButton(tag.displayName());
    toggle.setFocusTraversable(false);
    toggle.setTooltip(new Tooltip(tag.description()));
    styleTagToggle(toggle, tag, false);
    tagToggles.put(tag, toggle);
    toggle.setOnAction(e -> {
      if (updatingTagChecks) {
        return;
      }
      applyTagToSelectedTracks(tag, toggle.isSelected());
      styleTagToggle(toggle, tag, toggle.isSelected());
    });
    return toggle;
  }

  private static void styleTagToggle(ToggleButton toggle, SampleTag tag, boolean on) {
    Circle swatch = new Circle(5, tag.color());
    toggle.setGraphic(swatch);
    toggle.setStyle(
        "-fx-background-color: " + (on ? tag.toCssHex() : "#2a2a2a") + ";"
            + "-fx-text-fill: " + (on ? "#111111" : "#dddddd") + ";"
            + "-fx-font-size: 12px; -fx-font-weight: bold;"
            + "-fx-padding: 4 12 4 10; -fx-background-radius: 14;"
            + "-fx-border-color: " + tag.toCssHex() + "; -fx-border-width: 2;"
            + "-fx-border-radius: 14; -fx-cursor: hand;");
  }

  private HBox buildFooter() {
    statusLabel.getStyleClass().add("value-label");
    statusLabel.setWrapText(true);
    statusLabel.setMaxWidth(Double.MAX_VALUE);
    HBox.setHgrow(statusLabel, Priority.ALWAYS);
    Button close = secondaryButton("Close");
    close.setOnAction(e -> stage.close());
    HBox footer = new HBox(12, statusLabel, close);
    footer.setAlignment(Pos.CENTER_LEFT);
    return footer;
  }

  private void refreshAll(Integer selectGroupId) {
    pendingSelectGroupId = selectGroupId;
    syncMetadataFieldsFromRegistry();
    refreshGroups();
    refreshTrackList();
    refreshMembers();
    updateTagCheckStates();
    refreshTrackCells();
  }

  private Integer preserveSelection() {
    SampleGroup selected = selectedGroup();
    return selected != null ? selected.getId() : null;
  }

  /** Re-assert group list selection so highlight stays after focus moves to Members. */
  private void ensureGroupSelectionPreserved() {
    SampleGroup selected = selectedGroup();
    if (selected == null && !groupItems.isEmpty()) {
      groupList.getSelectionModel().select(0);
      return;
    }
    if (selected != null) {
      int index = groupItems.indexOf(selected);
      if (index >= 0 && groupList.getSelectionModel().getSelectedIndex() != index) {
        groupList.getSelectionModel().select(index);
      }
      // Nudge cell refresh so :selected style paints while unfocused.
      groupList.refresh();
    }
  }

  private SampleGroup selectedGroup() {
    return groupList.getSelectionModel().getSelectedItem();
  }

  private void refreshGroups() {
    Integer keepId = pendingSelectGroupId != null
        ? pendingSelectGroupId
        : preserveSelection();
    pendingSelectGroupId = null;

    groupItems.setAll(registry.getSampleGroups());
    if (keepId != null) {
      for (int i = 0; i < groupItems.size(); i++) {
        if (groupItems.get(i).getId() == keepId) {
          groupList.getSelectionModel().select(i);
          return;
        }
      }
    }
    if (!groupItems.isEmpty() && groupList.getSelectionModel().getSelectedItem() == null) {
      groupList.getSelectionModel().select(0);
    }
  }

  private void refreshMembers() {
    List<SampleTrack> keep =
        new ArrayList<>(memberList.getSelectionModel().getSelectedItems());
    SampleGroup selected = selectedGroup();
    memberItems.clear();
    if (selected != null) {
      memberItems.addAll(registry.getTracksInGroup(selected.getId()));
    }
    syncingSelection = true;
    try {
      memberList.getSelectionModel().clearSelection();
      for (SampleTrack track : keep) {
        int index = memberItems.indexOf(track);
        if (index >= 0) {
          memberList.getSelectionModel().select(index);
        }
      }
    } finally {
      syncingSelection = false;
    }
  }

  private void refreshTrackList() {
    String filter = trackFilterField.getText() == null
        ? ""
        : trackFilterField.getText().trim().toLowerCase(Locale.ROOT);
    // Don't restore Samples selection while the user is working in Members.
    List<SampleTrack> selected = preferMemberSelection
        ? List.of()
        : new ArrayList<>(trackTable.getSelectionModel().getSelectedItems());
    trackItems.clear();
    for (SampleTrack track : registry.getSampleTracks()) {
      if (track == null) {
        continue;
      }
      if (!filter.isEmpty()) {
        String name = track.getDisplayName() != null
            ? track.getDisplayName().toLowerCase(Locale.ROOT) : "";
        Path path = SampleRegistry.primaryPathOf(track);
        String pathText = path != null ? path.toString().toLowerCase(Locale.ROOT) : "";
        if (!name.contains(filter) && !pathText.contains(filter)) {
          continue;
        }
      }
      trackItems.add(track);
    }
    syncingSelection = true;
    try {
      trackTable.getSelectionModel().clearSelection();
      for (SampleTrack track : selected) {
        int index = trackItems.indexOf(track);
        if (index >= 0) {
          trackTable.getSelectionModel().select(index);
        }
      }
    } finally {
      syncingSelection = false;
    }
    updateTagCheckStates();
  }

  private void onTrackListSelectionChanged() {
    if (!trackTable.getSelectionModel().getSelectedItems().isEmpty()) {
      preferMemberSelection = false;
      clearMemberSelection();
    }
    updateTagCheckStates();
  }

  private void onMemberListSelectionChanged() {
    if (!memberList.getSelectionModel().getSelectedItems().isEmpty()) {
      preferMemberSelection = true;
      clearTrackTableSelection();
    }
    updateTagCheckStates();
  }

  private void clearMemberSelection() {
    if (syncingSelection || memberList.getSelectionModel().getSelectedItems().isEmpty()) {
      return;
    }
    syncingSelection = true;
    try {
      memberList.getSelectionModel().clearSelection();
    } finally {
      syncingSelection = false;
    }
  }

  private void clearTrackTableSelection() {
    if (syncingSelection || trackTable.getSelectionModel().getSelectedItems().isEmpty()) {
      return;
    }
    syncingSelection = true;
    try {
      trackTable.getSelectionModel().clearSelection();
    } finally {
      syncingSelection = false;
    }
  }

  private void updateTagCheckStates() {
    List<SampleTrack> selected = taggingTargets();
    boolean hasSelection = !selected.isEmpty();
    if (!hasSelection) {
      tagTargetLabel.setText("Select a sample to edit tags");
    } else if (selected.size() == 1) {
      tagTargetLabel.setText("Tags for “" + selected.get(0).getDisplayName() + "”");
    } else {
      tagTargetLabel.setText("Tags for " + selected.size() + " selected samples");
    }

    updatingTagChecks = true;
    try {
      for (Map.Entry<SampleTag, ToggleButton> entry : tagToggles.entrySet()) {
        SampleTag tag = entry.getKey();
        ToggleButton toggle = entry.getValue();
        toggle.setDisable(!hasSelection);
        if (!hasSelection) {
          toggle.setSelected(false);
          styleTagToggle(toggle, tag, false);
          continue;
        }
        // Single sample: exact tags. Multi: on only if every selected sample has it.
        boolean on;
        if (selected.size() == 1) {
          on = selected.get(0).hasTag(tag);
        } else {
          on = true;
          for (SampleTrack track : selected) {
            if (!track.hasTag(tag)) {
              on = false;
              break;
            }
          }
        }
        toggle.setSelected(on);
        styleTagToggle(toggle, tag, on);
      }
    } finally {
      updatingTagChecks = false;
    }
  }

  /**
   * Tracks to tag: the list the user last selected in (Members vs All tracks).
   */
  private List<SampleTrack> taggingTargets() {
    List<SampleTrack> fromTracks = selectedTracks();
    List<SampleTrack> fromMembers =
        new ArrayList<>(memberList.getSelectionModel().getSelectedItems());
    if (preferMemberSelection) {
      return !fromMembers.isEmpty() ? fromMembers : fromTracks;
    }
    return !fromTracks.isEmpty() ? fromTracks : fromMembers;
  }

  private List<SampleTrack> selectedTracks() {
    return new ArrayList<>(trackTable.getSelectionModel().getSelectedItems());
  }

  private void applyTagToSelectedTracks(SampleTag tag, boolean wantOn) {
    List<SampleTrack> tracks = taggingTargets();
    if (tracks.isEmpty()) {
      statusLabel.setText("Select one or more tracks in All tracks or Members to tag.");
      updateTagCheckStates();
      return;
    }
    // Keep current list selection; only refresh cell graphics / tag toggles.
    boolean wasPreferMembers = preferMemberSelection;
    if (wantOn) {
      registry.addTagToTracks(tracks, tag);
      statusLabel.setText(
          "Added tag " + tag.displayName() + " to " + tracks.size() + " track(s).");
    } else {
      for (SampleTrack track : tracks) {
        if (track.hasTag(tag)) {
          registry.toggleTrackTag(track, tag);
        }
      }
      statusLabel.setText(
          "Removed tag " + tag.displayName() + " from " + tracks.size() + " track(s).");
    }
    preferMemberSelection = wasPreferMembers;
    refreshTrackCells();
    updateTagCheckStates();
  }

  private void clearSelectedTrackTags() {
    List<SampleTrack> tracks = taggingTargets();
    if (tracks.isEmpty()) {
      statusLabel.setText("Select one or more tracks to clear tags.");
      return;
    }
    boolean wasPreferMembers = preferMemberSelection;
    registry.clearTagsFromTracks(tracks);
    statusLabel.setText("Cleared tags from " + tracks.size() + " track(s).");
    preferMemberSelection = wasPreferMembers;
    refreshTrackCells();
    updateTagCheckStates();
  }

  private void refreshTrackCells() {
    trackTable.refresh();
    memberList.refresh();
  }

  /** Soft refresh when tags/groups/metadata change — keep the selected sample(s). */
  private void onSampleGroupsRevision() {
    Integer groupId = preserveSelection();
    boolean wasPreferMembers = preferMemberSelection;
    List<SampleTrack> memberKeep =
        new ArrayList<>(memberList.getSelectionModel().getSelectedItems());
    List<SampleTrack> trackKeep =
        new ArrayList<>(trackTable.getSelectionModel().getSelectedItems());
    syncMetadataFieldsFromRegistry();
    rebuildTrackTableColumns();
    refreshAll(groupId);
    preferMemberSelection = wasPreferMembers;
    restoreListSelection(memberList, memberItems, memberKeep);
    if (!wasPreferMembers) {
      restoreTableSelection(trackKeep);
    }
    updateTagCheckStates();
  }

  private void restoreTableSelection(List<SampleTrack> keep) {
    if (keep == null || keep.isEmpty()) {
      return;
    }
    syncingSelection = true;
    try {
      for (SampleTrack track : keep) {
        int index = trackItems.indexOf(track);
        if (index >= 0) {
          trackTable.getSelectionModel().select(index);
        }
      }
    } finally {
      syncingSelection = false;
    }
  }

  private void restoreListSelection(
      ListView<SampleTrack> list,
      ObservableList<SampleTrack> items,
      List<SampleTrack> keep) {
    if (keep == null || keep.isEmpty()) {
      return;
    }
    syncingSelection = true;
    try {
      for (SampleTrack track : keep) {
        int index = items.indexOf(track);
        if (index >= 0) {
          list.getSelectionModel().select(index);
        }
      }
    } finally {
      syncingSelection = false;
    }
  }

  private void commitRename() {
    SampleGroup selected = selectedGroup();
    if (selected == null) {
      return;
    }
    String name = renameField.getText() == null ? "" : renameField.getText().trim();
    if (name.isEmpty() || name.equals(selected.getName())) {
      renameField.setText(selected.getName());
      return;
    }
    int id = selected.getId();
    registry.renameSampleGroup(id, name);
    statusLabel.setText("Renamed group to \"" + name + "\".");
    refreshAll(id);
  }

  private void createEmptyGroup() {
    Stage dialog = new Stage(StageStyle.UTILITY);
    dialog.initModality(Modality.WINDOW_MODAL);
    dialog.initOwner(stage);
    dialog.setTitle("New group");

    TextField nameField = new TextField(registry.suggestNextGroupName());
    nameField.getStyleClass().add("filter-field");
    ColorPicker colorPicker = new ColorPicker(
        DrawColors.SAMPLE_GROUP_COLORS[
            registry.getSampleGroups().size() % DrawColors.SAMPLE_GROUP_COLORS.length]);
    colorPicker.setPrefWidth(140);

    final boolean[] created = {false};
    Button cancel = secondaryButton("Cancel");
    cancel.setCancelButton(true);
    cancel.setOnAction(e -> dialog.close());
    Button create = secondaryButton("Create");
    create.setDefaultButton(true);
    create.setOnAction(e -> {
      created[0] = true;
      dialog.close();
    });

    Region spacer = new Region();
    HBox.setHgrow(spacer, Priority.ALWAYS);
    HBox buttons = new HBox(8, spacer, cancel, create);
    Label nameLabel = new Label("Name");
    nameLabel.getStyleClass().add("section-header");
    Label colorLabel = new Label("Color");
    colorLabel.getStyleClass().add("section-header");
    VBox root = new VBox(10,
        new Label("Create group") {{ getStyleClass().add("panel-title"); }},
        new VBox(2, nameLabel, nameField),
        new VBox(2, colorLabel, colorPicker),
        buttons);
    root.setPadding(new Insets(14));
    // Opaque chrome — filter-panel alone is transparent and shows a white scene fill.
    root.getStyleClass().addAll("root-pane", "dialog-surface", "filter-panel");

    Scene scene = new Scene(root, 340, 200);
    applyTheme(scene);
    scene.setFill(AppTheme.chrome().panel());
    dialog.setScene(scene);
    AppDialog.focusWhenShown(dialog, nameField, true);
    dialog.showAndWait();
    if (!created[0]) {
      return;
    }
    String name = nameField.getText() == null ? "" : nameField.getText().trim();
    Color color = colorPicker.getValue() != null
        ? colorPicker.getValue()
        : Color.web("#4db8ff");
    SampleGroup group = registry.createSampleGroup(name, color);
    statusLabel.setText("Created group \"" + group.getName() + "\".");
    refreshAll(group.getId());
  }

  private void deleteSelectedGroup() {
    SampleGroup selected = selectedGroup();
    if (selected == null) {
      statusLabel.setText("Select a group to delete.");
      return;
    }
    String name = selected.getName();
    registry.removeSampleGroup(selected.getId());
    statusLabel.setText("Deleted group \"" + name + "\".");
    refreshAll(null);
  }

  private void createFromParentFolders() {
    int touched = registry.createGroupsFromDirectory(DirectorySegmentMode.PARENT_FOLDER, null);
    statusLabel.setText(
        touched == 0
            ? "No groups created (no usable sample paths)."
            : "Created/updated " + touched + " group(s) from parent folders.");
    refreshAll(preserveSelection());
  }

  private void importFromMappingFile() {
    var result = org.baseplayer.io.SampleGroupMappingImporter.chooseAndImport(stage);
    if (result == null) {
      return;
    }
    statusLabel.setText(
        "Imported mapping: "
            + result.groupsCreated() + " created, "
            + result.groupsUpdated() + " existing, "
            + result.tracksAssigned() + " assigned"
            + (result.unmatchedSamples().isEmpty()
                ? "."
                : ", " + result.unmatchedSamples().size() + " unmatched."));
    refreshAll(preserveSelection());
  }

  private void exportToMappingFile() {
    boolean ok = org.baseplayer.io.SampleGroupMappingExporter.chooseAndExport(stage);
    if (ok) {
      statusLabel.setText("Exported sample→group mapping.");
    }
  }

  private void addSelectedTracks() {
    SampleGroup selected = selectedGroup();
    if (selected == null) {
      statusLabel.setText("Select a group first.");
      return;
    }
    List<SampleTrack> tracks = selectedTracks();
    if (tracks.isEmpty()) {
      statusLabel.setText("Select one or more tracks to add.");
      return;
    }
    registry.assignTracksToGroup(tracks, selected.getId());
    statusLabel.setText("Added " + tracks.size() + " track(s) to \"" + selected.getName() + "\".");
    refreshAll(selected.getId());
  }

  private void removeSelectedMembers() {
    SampleGroup selected = selectedGroup();
    if (selected == null) {
      statusLabel.setText("Select a group first.");
      return;
    }
    List<SampleTrack> members = new ArrayList<>(memberList.getSelectionModel().getSelectedItems());
    if (members.isEmpty()) {
      statusLabel.setText("Select members to remove.");
      return;
    }
    for (SampleTrack track : members) {
      registry.removeTrackFromGroup(track, selected.getId());
    }
    statusLabel.setText("Removed " + members.size() + " track(s) from \"" + selected.getName() + "\".");
    refreshAll(selected.getId());
  }

  private void runMapSamples() {
    SampleMapper.RemapResult result = SampleMapper.remapAll(registry);
    refreshTrackList();
    ProjectSessionState.get().markDirty();
    GenomicCanvas.update.set(!GenomicCanvas.update.get());
    statusLabel.setText(
        "Map samples: merged " + result.merged()
            + ", removed " + result.removedEmptyTracks() + " empty track(s)"
            + (result.unresolved() > 0
                ? ", " + result.unresolved() + " possible unresolved peer(s)."
                : "."));
  }

  private static Label sectionLabel(String text) {
    Label label = new Label(text);
    label.getStyleClass().add("section-header");
    return label;
  }

  private static Button secondaryButton(String text) {
    Button button = new Button(text);
    button.getStyleClass().add("secondary-button");
    return button;
  }

  private static ListCell<SampleTrack> trackCell() {
    return new ListCell<>() {
      @Override
      protected void updateItem(SampleTrack track, boolean empty) {
        super.updateItem(track, empty);
        if (empty || track == null) {
          setText(null);
          setGraphic(null);
          return;
        }
        setText(null);

        HBox tags = new HBox(4);
        tags.setAlignment(Pos.CENTER_LEFT);
        for (SampleTag tag : track.getTags()) {
          Label chip = new Label(tag.shortLabel());
          chip.setMinSize(18, 18);
          chip.setAlignment(Pos.CENTER);
          chip.setStyle(
              "-fx-background-color: " + tag.toCssHex() + ";"
                  + "-fx-text-fill: #111111;"
                  + "-fx-font-size: 10px; -fx-font-weight: bold;"
                  + "-fx-padding: 1 5 1 5; -fx-background-radius: 9;");
          chip.setTooltip(new Tooltip(tag.displayName()));
          tags.getChildren().add(chip);
        }

        Label name = new Label(track.getDisplayName());
        name.setStyle("-fx-font-size: 12px;");
        HBox.setHgrow(name, Priority.ALWAYS);

        HBox row = new HBox(8, tags, name);
        row.setAlignment(Pos.CENTER_LEFT);
        setGraphic(row);
      }
    };
  }
}
