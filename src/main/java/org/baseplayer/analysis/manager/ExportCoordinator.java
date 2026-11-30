package org.baseplayer.analysis.manager;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;

import org.baseplayer.MainApp;
import org.baseplayer.analysis.AnalysisMode;
import org.baseplayer.analysis.AnalysisSession;
import org.baseplayer.analysis.export.GroupExcelSheets;
import org.baseplayer.analysis.groupstat.GroupStatExcelExport;
import org.baseplayer.analysis.groupstat.GroupStatResult;
import org.baseplayer.components.AppDialog;
import org.baseplayer.io.UserPreferences;
import org.baseplayer.io.VariantTableExcelWriter;
import org.baseplayer.samples.SampleGroup;
import org.baseplayer.services.LoadingManager;
import org.baseplayer.services.SampleRegistry;
import org.baseplayer.services.ServiceRegistry;
import org.baseplayer.services.ThreadRunner;
import org.baseplayer.variant.VariantFilter;
import org.baseplayer.variant.ui.components.AbstractNestedVariantTable.TableRow;
import org.baseplayer.variant.ui.components.SvVariantTable;
import org.baseplayer.variant.ui.components.VariantExcelExportBuilder;
import org.baseplayer.variant.ui.components.VariantTable;

import javafx.application.Platform;
import javafx.collections.ObservableList;
import javafx.scene.control.Button;
import javafx.scene.control.Tooltip;
import javafx.scene.paint.Color;
import javafx.stage.FileChooser;
import javafx.stage.Stage;
import javafx.stage.Window;

import org.kordamp.ikonli.fontawesome5.FontAwesomeSolid;
import org.kordamp.ikonli.javafx.FontIcon;

/**
 * One Excel workbook for the current Analysis results: displayed rows, or active group
 * comparison when that tool tab is selected. Included {@link SampleGroup}s become sheets.
 */
public final class ExportCoordinator {

    private Supplier<Stage> stageSupplier = () -> null;
    private Supplier<VariantTable> pointTable = () -> null;
    private Supplier<SvVariantTable> svTable = () -> null;
    private Supplier<String> activeToolTabText = () -> null;
    private Supplier<AnalysisMode> activeMutationMode = () -> AnalysisMode.MUTATIONS_POINT;
    private Button pointButton;
    private Button svButton;

    public void bind(
            Supplier<Stage> stageSupplier,
            Supplier<VariantTable> pointTable,
            Supplier<SvVariantTable> svTable) {
        this.stageSupplier = stageSupplier != null ? stageSupplier : () -> null;
        this.pointTable = pointTable != null ? pointTable : () -> null;
        this.svTable = svTable != null ? svTable : () -> null;
    }

    /** Optional: tool-tab title + mode so Group comparison exports its own result. */
    public void bindActiveContext(
            Supplier<String> activeToolTabText,
            Supplier<AnalysisMode> activeMutationMode) {
        this.activeToolTabText = activeToolTabText != null ? activeToolTabText : () -> null;
        this.activeMutationMode =
            activeMutationMode != null ? activeMutationMode : () -> AnalysisMode.MUTATIONS_POINT;
    }

    /** Style the toolbar buttons and bind them to this coordinator (hidden until data exists). */
    public void installButtons(Button pointButton, Button svButton) {
        this.pointButton = pointButton;
        this.svButton = svButton;
        installButton(pointButton, false);
        installButton(svButton, true);
    }

    private void installButton(Button button, boolean structural) {
        if (button == null) {
            return;
        }
        FontIcon icon = new FontIcon(FontAwesomeSolid.FILE_EXCEL);
        icon.setIconSize(14);
        icon.setIconColor(Color.web("#217346"));
        button.setText("");
        button.setGraphic(icon);
        button.setTooltip(new Tooltip("Export current analysis to Excel"));
        button.setOnAction(e -> exportVariantsToExcel(structural));
        setVisible(button, false);
    }

    /** Show each Excel button when its table has rows. */
    public void refreshButtonVisibility(boolean pointEmpty, boolean svEmpty) {
        setVisible(pointButton, !pointEmpty || hasIncludedSampleGroups());
        setVisible(svButton, !svEmpty || hasIncludedSampleGroups());
    }

    /** Kept for ModeHost callback compatibility; visibility follows table emptiness. */
    public void showButtonsForGroupSheets() {
        // No session-wide group-stat dump anymore — leave Point/SV visibility alone.
    }

    private static void setVisible(Button button, boolean visible) {
        if (button == null) {
            return;
        }
        button.setVisible(visible);
        button.setManaged(visible);
    }

    public void exportVariantsToExcel(boolean structural) {
        if (!hasAnythingToExport(structural)) {
            AppDialog.info(
                stageSupplier.get(),
                "Export to Excel",
                null,
                "No analysis results available to export.");
            return;
        }

        FileChooser chooser = new FileChooser();
        chooser.setTitle("Export current analysis to Excel");
        chooser.getExtensionFilters().add(
            new FileChooser.ExtensionFilter("Excel Workbook", "*.xlsx"));
        chooser.setInitialFileName(structural ? "structural_analysis.xlsx" : "analysis.xlsx");
        File lastDir = UserPreferences.getLastDirectory("XLSX");
        if (lastDir != null) {
            try {
                chooser.setInitialDirectory(lastDir);
            } catch (IllegalArgumentException _) {
                // Directory unavailable; FileChooser uses its default.
            }
        }

        Stage stage = stageSupplier.get();
        Window chooserOwner = stage != null ? stage : MainApp.stage;
        org.baseplayer.ui.WindowSuspender.raiseWindow(chooserOwner);
        File chosen;
        try (org.baseplayer.ui.WindowSuspender _ =
            org.baseplayer.ui.WindowSuspender.suspend(chooserOwner)) {
            chosen = chooser.showSaveDialog(chooserOwner);
        }
        if (chosen == null) {
            return;
        }
        File target = chosen.getName().toLowerCase(Locale.ROOT).endsWith(".xlsx")
            ? chosen
            : new File(chosen.getParentFile(), chosen.getName() + ".xlsx");
        UserPreferences.setLastDirectory("XLSX", target);

        if (stage != null) {
            stage.requestFocus();
        } else if (MainApp.stage != null) {
            MainApp.stage.requestFocus();
        }

        final Path path = target.toPath();
        final boolean exportSv = structural;
        Platform.runLater(() -> startExcelExportTask(path, exportSv));
    }

    private boolean hasAnythingToExport(boolean structural) {
        if (isGroupComparisonToolSelected()) {
            return activeGroupComparisonResult() != null;
        }
        if (structural) {
            SvVariantTable table = svTable.get();
            return table != null
                && table.getDisplayedAllRows() != null
                && !table.getDisplayedAllRows().isEmpty();
        }
        VariantTable table = pointTable.get();
        return table != null
            && (!isEmpty(table.getDisplayedCodingRows())
                || !isEmpty(table.getDisplayedIntronicRows())
                || !isEmpty(table.getDisplayedIntergenicRows()));
    }

    private void startExcelExportTask(Path path, boolean exportSv) {
        final ThreadRunner.RunnerTask[] taskRef = new ThreadRunner.RunnerTask[1];
        Stage stage = stageSupplier.get();
        taskRef[0] = ThreadRunner.get().submit(
            "Exporting to Excel…",
            () -> {
                try {
                    reportExcelProgress(taskRef[0], "Preparing sheets…", 0, 100);
                    List<VariantTableExcelWriter.SheetSource> sheetsToWrite = exportSv
                        ? buildSvExcelSheets()
                        : buildPointExcelSheets();
                    if (sheetsToWrite.isEmpty()) {
                        return new IOException("No analysis results available to export.");
                    }
                    reportExcelProgress(taskRef[0], "Writing rows…", 5, 100);
                    VariantTableExcelWriter.write(
                        path,
                        sheetsToWrite,
                        (current, total) -> {
                            int mapped = 5 + (int) ((current * 90L) / Math.max(1, total));
                            reportExcelProgress(taskRef[0], null, Math.min(95, mapped), 100);
                        });
                    reportExcelProgress(taskRef[0], "Finishing…", 100, 100);
                    return null;
                } catch (Exception ex) {
                    return ex;
                }
            },
            error -> {
                if (error != null) {
                    AppDialog.info(
                        stage,
                        "Export to Excel",
                        "Failed to write Excel file",
                        error.getMessage() != null ? error.getMessage() : error.toString());
                }
            });
    }

    private static void reportExcelProgress(
            ThreadRunner.RunnerTask task, String suffix, int current, int total) {
        if (task != null && suffix != null) {
            task.setProgressSuffix(suffix);
            ThreadRunner.get().notifyDescriptionChanged();
        }
        LoadingManager.get().setProgress(current, total);
    }

    private static boolean isEmpty(ObservableList<?> rows) {
        return rows == null || rows.isEmpty();
    }

    private boolean isGroupComparisonToolSelected() {
        String tab = activeToolTabText.get();
        return tab != null && tab.equalsIgnoreCase("Group comparison");
    }

    private GroupStatResult activeGroupComparisonResult() {
        AnalysisMode mode = activeMutationMode.get();
        if (mode == null) {
            mode = AnalysisMode.MUTATIONS_POINT;
        }
        AnalysisSession session = AnalysisSession.get();
        GroupStatResult filtered = session.getFilteredResult(mode);
        if (filtered != null && filtered.rows() != null && !filtered.rows().isEmpty()) {
            return filtered;
        }
        return null;
    }

    private List<VariantTableExcelWriter.SheetSource> buildPointExcelSheets() {
        if (isGroupComparisonToolSelected()) {
            return GroupStatExcelExport.sheetSources(activeGroupComparisonResult());
        }
        VariantTable table = pointTable.get();
        if (table == null) {
            return List.of();
        }
        VariantFilter filter = table.getDisplayFilter();
        List<TableRow> allPointRows = mergeTableRows(
            table.getDisplayedCodingRows(),
            table.getDisplayedIntronicRows(),
            table.getDisplayedIntergenicRows());
        return buildVariantSheets(allPointRows, filter, false);
    }

    private List<VariantTableExcelWriter.SheetSource> buildSvExcelSheets() {
        if (isGroupComparisonToolSelected()) {
            return GroupStatExcelExport.sheetSources(activeGroupComparisonResult());
        }
        SvVariantTable table = svTable.get();
        if (table == null) {
            return List.of();
        }
        return buildVariantSheets(table.getDisplayedAllRows(), table.getDisplayFilter(), true);
    }

    /**
     * No included groups → one "Results" sheet. With groups → one sheet per group only.
     */
    private List<VariantTableExcelWriter.SheetSource> buildVariantSheets(
            List<TableRow> rows,
            VariantFilter filter,
            boolean structural) {
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        List<VariantTableExcelWriter.SheetSource> sheets = new ArrayList<>();
        if (!hasIncludedSampleGroups()) {
            VariantTableExcelWriter.SheetSource results = structural
                ? VariantExcelExportBuilder.structuralSheet("Results", rows, filter)
                : VariantExcelExportBuilder.pointSheet("Results", rows, filter, true);
            addBuiltSheet(sheets, results);
            return sheets;
        }
        HashSet<String> usedNames = new HashSet<>();
        for (VariantTableExcelWriter.SheetSource sheet :
            GroupExcelSheets.forEachSampleGroup(
                usedNames,
                (sheetName, group) -> {
                    var sampleFilter = VariantExcelExportBuilder.sampleInGroup(group);
                    if (structural) {
                        return VariantExcelExportBuilder.structuralSheet(
                            sheetName, rows, filter, sampleFilter);
                    }
                    return VariantExcelExportBuilder.pointSheet(
                        sheetName, rows, filter, true, sampleFilter);
                })) {
            addBuiltSheet(sheets, sheet);
        }
        return sheets;
    }

    private static boolean hasIncludedSampleGroups() {
        SampleRegistry registry = ServiceRegistry.getInstance().getSampleRegistry();
        List<SampleGroup> groups = registry != null ? registry.getSampleGroups() : List.of();
        if (groups == null) {
            return false;
        }
        for (SampleGroup group : groups) {
            if (group != null && group.isIncludedInProject()) {
                return true;
            }
        }
        return false;
    }

    @SafeVarargs
    private static List<TableRow> mergeTableRows(List<TableRow>... lists) {
        List<TableRow> merged = new ArrayList<>();
        if (lists == null) {
            return merged;
        }
        for (List<TableRow> list : lists) {
            if (list == null || list.isEmpty()) {
                continue;
            }
            merged.addAll(list);
        }
        return merged;
    }

    private static void addBuiltSheet(
            List<VariantTableExcelWriter.SheetSource> sheets,
            VariantTableExcelWriter.SheetSource sheet) {
        if (sheet != null) {
            sheets.add(sheet);
        }
    }
}
