package org.baseplayer.components.sidebars;

import org.baseplayer.MainApp;
import org.baseplayer.components.AppDialog;
import org.baseplayer.io.SampleIntegrityChecker;
import org.baseplayer.io.SampleIntegrityChecker.IntegrityReport;
import org.baseplayer.io.SampleIntegrityChecker.Issue;
import org.baseplayer.ui.theme.AppTheme;

import javafx.beans.property.SimpleStringProperty;
import javafx.collections.FXCollections;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.stage.StageStyle;
import javafx.stage.Window;

/**
 * Modal listing sample integrity outliers (missing file variants / metadata).
 */
public final class SampleIntegrityDialog {

  private SampleIntegrityDialog() {}

  public static void show(Window owner, IntegrityReport report) {
    IntegrityReport resolved = report != null
        ? report
        : new IntegrityReport(0, 0, java.util.List.of());

    Stage dialog = new Stage(StageStyle.UTILITY);
    dialog.initModality(Modality.WINDOW_MODAL);
    if (owner != null) {
      dialog.initOwner(owner);
    }
    dialog.setTitle("Sample integrity");
    dialog.setResizable(true);
    dialog.setMinWidth(520);
    dialog.setMinHeight(280);

    Label title = AppDialog.titleLabel(
        resolved.isClean() ? "Samples look consistent" : "Integrity issues found");

    String summary = resolved.trackCount() == 0
        ? "No included sample tracks to check."
        : resolved.isClean()
            ? "All " + resolved.trackCount() + " included sample(s) look consistent "
                + "(file types/variants and metadata)."
            : resolved.tracksWithIssues() + " of " + resolved.trackCount()
                + " included track(s) have issues.";
    Label message = AppDialog.messageLabel(summary);
    message.setWrapText(true);

    VBox body = new VBox(10, title, message);
    body.setFillWidth(true);

    if (!resolved.isClean()) {
      TableView<Issue> table = new TableView<>(FXCollections.observableArrayList(resolved.issues()));
      table.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
      table.setPrefHeight(320);
      table.getStyleClass().add("sample-list");

      TableColumn<Issue, String> sampleCol = new TableColumn<>("Sample");
      sampleCol.setPrefWidth(180);
      sampleCol.setCellValueFactory(cell -> new SimpleStringProperty(
          cell.getValue() != null ? cell.getValue().sampleName() : ""));

      TableColumn<Issue, String> problemCol = new TableColumn<>("Problem");
      problemCol.setPrefWidth(320);
      problemCol.setCellValueFactory(cell -> new SimpleStringProperty(
          cell.getValue() != null ? cell.getValue().detail() : ""));

      table.getColumns().add(sampleCol);
      table.getColumns().add(problemCol);
      VBox.setVgrow(table, Priority.ALWAYS);
      body.getChildren().add(table);
    } else {
      Label hint = AppDialog.hintLabel(
          "Compared included tracks for majority file kinds, name variants "
              + "(e.g. *_somatic_raw), and shared metadata fields.");
      hint.setWrapText(true);
      body.getChildren().add(hint);
    }

    Button copy = AppDialog.secondaryButton("Copy report");
    copy.setDisable(resolved.trackCount() == 0);
    copy.setOnAction(e -> {
      ClipboardContent content = new ClipboardContent();
      content.putString(SampleIntegrityChecker.formatPlainText(resolved));
      Clipboard.getSystemClipboard().setContent(content);
    });

    Button close = AppDialog.primaryButton("Close");
    close.setDefaultButton(true);
    close.setCancelButton(true);
    close.setOnAction(e -> dialog.close());

    Region spacer = new Region();
    HBox.setHgrow(spacer, Priority.ALWAYS);
    HBox buttons = new HBox(8, copy, spacer, close);
    buttons.setAlignment(Pos.CENTER_RIGHT);

    VBox root = new VBox(14, body, buttons);
    root.setPadding(new Insets(18, 20, 16, 20));
    root.getStyleClass().addAll("root-pane", "dialog-surface", "filter-panel");
    root.setPrefWidth(640);
    root.setPrefHeight(resolved.isClean() ? 220 : 460);
    VBox.setVgrow(body, Priority.ALWAYS);

    Scene scene = new Scene(root);
    scene.setFill(AppTheme.chrome().panel());
    AppTheme.setDark(MainApp.darkMode);
    scene.getStylesheets().clear();
    if (MainApp.darkMode) {
      scene.getStylesheets().add(MainApp.getResource("theme-dark.css").toExternalForm());
    } else {
      scene.getStylesheets().add(MainApp.getResource("theme-light.css").toExternalForm());
    }
    scene.getStylesheets().add(MainApp.getResource("application.css").toExternalForm());
    dialog.setScene(scene);
    AppDialog.focusWhenShown(dialog, close, false);
    dialog.showAndWait();
  }
}
