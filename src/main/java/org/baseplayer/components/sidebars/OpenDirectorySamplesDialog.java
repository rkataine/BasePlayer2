package org.baseplayer.components.sidebars;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.baseplayer.MainApp;
import org.baseplayer.components.ColoredToggle;
import org.baseplayer.io.SampleFileKind;
import org.baseplayer.io.SampleFileNameVariants.VariantOption;
import org.baseplayer.ui.theme.AppTheme;

import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.stage.StageStyle;
import javafx.stage.Window;

/**
 * Compact settings dialog for opening a directory (or batch of subdirectories)
 * of sample files. When a type has several distinct name variants (e.g. VCF
 * {@code _somatic_PASS} vs {@code _hc}), those unique suffixes are listed so
 * the user can choose which to open.
 */
public final class OpenDirectorySamplesDialog {

  /**
   * @param selectedVariants for kinds with multiple name variants, the chosen
   *     discriminators; kinds absent from the map are not variant-filtered
   */
  public record Result(
      Set<SampleFileKind> types,
      Map<SampleFileKind, Set<String>> selectedVariants,
      boolean separateTracks,
      boolean addToGroup,
      boolean applyToAll) {}

  private OpenDirectorySamplesDialog() {}

  public static Optional<Result> show(
      Window owner,
      String firstDirName,
      int directoryCount,
      Set<SampleFileKind> availableTypes) {
    return show(owner, firstDirName, directoryCount, availableTypes, Map.of());
  }

  /**
   * @param firstDirName name shown in the hint
   * @param directoryCount total directories in the batch
   * @param availableTypes types present in the first directory / batch
   * @param variantsByKind multi-variant choices discovered across the batch
   */
  public static Optional<Result> show(
      Window owner,
      String firstDirName,
      int directoryCount,
      Set<SampleFileKind> availableTypes,
      Map<SampleFileKind, List<VariantOption>> variantsByKind) {
    if (availableTypes == null || availableTypes.isEmpty()) {
      return Optional.empty();
    }
    Map<SampleFileKind, List<VariantOption>> variants =
        variantsByKind != null ? variantsByKind : Map.of();

    Stage dialog = new Stage(StageStyle.UTILITY);
    dialog.initModality(Modality.WINDOW_MODAL);
    Window resolved = owner != null ? owner : MainApp.stage;
    if (resolved != null) {
      dialog.initOwner(resolved);
    }
    dialog.setTitle("Open directory");
    dialog.setResizable(true);

    Label title = new Label("Open directory");
    title.getStyleClass().add("panel-title");

    String hintText = directoryCount > 1
        ? "Settings for \"" + firstDirName + "\". Optionally apply the same settings to the other "
            + (directoryCount - 1) + " selected directory(ies)."
        : "Settings for \"" + firstDirName + "\".";
    Label hint = new Label(hintText);
    hint.getStyleClass().add("value-label");
    hint.setWrapText(true);
    hint.setMaxWidth(420);

    Label typesHeader = new Label("Sample types");
    typesHeader.getStyleClass().add("section-header");

    Map<SampleFileKind, ColoredToggle> typeBoxes = new LinkedHashMap<>();
    Map<SampleFileKind, Map<String, ColoredToggle>> variantBoxes = new EnumMap<>(SampleFileKind.class);
    VBox typesBox = new VBox(8);
    boolean hasVariants = false;

    for (SampleFileKind kind : SampleFileKind.values()) {
      if (!availableTypes.contains(kind)) {
        continue;
      }
      ColoredToggle typeToggle = new ColoredToggle(kind.label());
      typeToggle.setSelected(true);
      typeBoxes.put(kind, typeToggle);

      VBox kindBlock = new VBox(4, typeToggle);
      List<VariantOption> kindVariants = variants.get(kind);
      if (kindVariants != null && kindVariants.size() >= 2) {
        hasVariants = true;
        Label variantHint = new Label("Name variants (what differs between files):");
        variantHint.getStyleClass().add("value-label");
        variantHint.setStyle("-fx-font-size: 11px; -fx-padding: 0 0 0 22;");
        VBox variantList = new VBox(4);
        variantList.setPadding(new Insets(0, 0, 0, 22));
        Map<String, ColoredToggle> boxes = new LinkedHashMap<>();
        for (VariantOption option : kindVariants) {
          ColoredToggle box = new ColoredToggle(option.label());
          box.setSelected(true);
          box.setWrapText(true);
          if (option.exampleFileName() != null && !option.exampleFileName().isBlank()) {
            box.setTooltip(new Tooltip("e.g. " + option.exampleFileName()));
          }
          boxes.put(option.discriminator(), box);
          variantList.getChildren().add(box);
        }
        variantBoxes.put(kind, boxes);
        kindBlock.getChildren().addAll(variantHint, variantList);
        typeToggle.selectedProperty().addListener((obs, was, selected) -> {
          for (ColoredToggle box : boxes.values()) {
            box.setDisable(!selected);
          }
        });
      }
      typesBox.getChildren().add(kindBlock);
    }

    ColoredToggle separateTracks = new ColoredToggle("Open as separate tracks");
    separateTracks.setSelected(true);

    ColoredToggle addToGroup = new ColoredToggle("Add to group (directory name)");
    addToGroup.setSelected(true);

    ColoredToggle applyToAll = new ColoredToggle("Apply settings to other directories");
    applyToAll.setSelected(true);
    applyToAll.setVisible(directoryCount > 1);
    applyToAll.setManaged(directoryCount > 1);

    final Result[] chosen = new Result[1];
    Button cancel = secondaryButton("Cancel");
    cancel.setCancelButton(true);
    cancel.setOnAction(e -> dialog.close());
    Button open = secondaryButton("Open");
    open.setDefaultButton(true);
    open.setOnAction(e -> {
      EnumSet<SampleFileKind> selected = EnumSet.noneOf(SampleFileKind.class);
      Map<SampleFileKind, Set<String>> selectedVariants = new EnumMap<>(SampleFileKind.class);
      for (Map.Entry<SampleFileKind, ColoredToggle> entry : typeBoxes.entrySet()) {
        if (!entry.getValue().isSelected()) {
          continue;
        }
        SampleFileKind kind = entry.getKey();
        Map<String, ColoredToggle> boxes = variantBoxes.get(kind);
        if (boxes != null && !boxes.isEmpty()) {
          Set<String> discs = new LinkedHashSet<>();
          for (Map.Entry<String, ColoredToggle> variant : boxes.entrySet()) {
            if (variant.getValue().isSelected()) {
              discs.add(variant.getKey());
            }
          }
          if (discs.isEmpty()) {
            continue; // type on but no variants → skip type
          }
          selectedVariants.put(kind, discs);
        }
        selected.add(kind);
      }
      if (selected.isEmpty()) {
        return;
      }
      chosen[0] = new Result(
          selected,
          selectedVariants,
          separateTracks.isSelected(),
          addToGroup.isSelected(),
          directoryCount <= 1 || applyToAll.isSelected());
      dialog.close();
    });

    Region spacer = new Region();
    HBox.setHgrow(spacer, Priority.ALWAYS);
    HBox buttons = new HBox(8, spacer, cancel, open);
    buttons.setAlignment(Pos.CENTER_RIGHT);

    VBox content = new VBox(12,
        title,
        hint,
        typesHeader,
        typesBox,
        separateTracks,
        addToGroup,
        applyToAll,
        buttons);
    content.setPadding(new Insets(16));
    content.getStyleClass().addAll("filter-panel", "dialog-surface");

    ScrollPane scroll = new ScrollPane(content);
    scroll.setFitToWidth(true);
    scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
    scroll.getStyleClass().add("dialog-surface");

    double height = directoryCount > 1 ? 360 : 320;
    if (hasVariants) {
      height = Math.min(560, height + 40L * variants.values().stream()
          .mapToInt(list -> list != null ? list.size() : 0).sum());
    }
    Scene scene = new Scene(scroll, 460, height);
    applyTheme(scene);
    scene.setFill(AppTheme.chrome().panel());
    dialog.setScene(scene);
    dialog.showAndWait();
    return Optional.ofNullable(chosen[0]);
  }

  private static Button secondaryButton(String text) {
    Button button = new Button(text);
    button.getStyleClass().add("secondary-button");
    return button;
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
}
