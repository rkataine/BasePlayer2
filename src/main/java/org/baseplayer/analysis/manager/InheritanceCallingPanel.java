package org.baseplayer.analysis.manager;

import java.util.EnumMap;
import java.util.Map;

import org.baseplayer.samples.SampleTag;
import org.baseplayer.samples.SampleTrack;
import org.baseplayer.services.SampleRegistry;
import org.baseplayer.services.ServiceRegistry;
import org.baseplayer.ui.controls.AppComboBox;
import org.baseplayer.variant.VariantFilter;
import org.baseplayer.variant.ui.components.SampleComparisonPanel;

import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;

/**
 * Point/SV "Inheritance" tool tab: call inheritance patterns (de novo / maternal / paternal) or
 * allele-CN segments from sample tags. Roles come from the same presets as Sample Comparison
 * ({@link SampleComparisonPanel#presetRoles}); this panel only chooses the pattern and runs it.
 */
public final class InheritanceCallingPanel extends VBox {

    /** What the Calculate action calls. */
    public enum Pattern {
        DE_NOVO("De novo", "De novo", SampleTag.CHILD, SampleTag.MOTHER, SampleTag.FATHER),
        MATERNAL("Maternal", "Maternal", SampleTag.CHILD, SampleTag.MOTHER),
        PATERNAL("Paternal", "Paternal", SampleTag.CHILD, SampleTag.FATHER),
        ALLELE_CN("Allele CN", "Allele CN / markers", SampleTag.CHILD, SampleTag.PARENTAL);

        private final String label;
        private final String preset;
        private final SampleTag[] tags;

        Pattern(String label, String preset, SampleTag... tags) {
            this.label = label;
            this.preset = preset;
            this.tags = tags;
        }

        /** Tag roles to apply for this pattern (same map as the Sample Comparison preset). */
        public Map<SampleTag, VariantFilter.GroupRole> roles() {
            return SampleComparisonPanel.presetRoles(preset);
        }

        public boolean isAlleleCn() {
            return this == ALLELE_CN;
        }

        @Override
        public String toString() {
            return label;
        }
    }

    private final Runnable onCalculateLoaded;
    private final Runnable onCalculateAll;
    private final ComboBox<Pattern> patternBox = AppComboBox.create(Pattern.values());
    private final VBox summaryBox = new VBox(4);
    private final Label reasonLabel = new Label();
    private final Button calculateLoadedButton = new Button("Calculate (loaded)");
    private final Button calculateAllButton = new Button("Calculate all chromosomes");
    private boolean ready;

    public InheritanceCallingPanel(Runnable onCalculateLoaded, Runnable onCalculateAll) {
        super(12);
        this.onCalculateLoaded = onCalculateLoaded;
        this.onCalculateAll = onCalculateAll;
        getStyleClass().add("filter-panel");
        setPadding(new Insets(16));

        Label title = new Label("Inheritance calling");
        title.getStyleClass().add("section-header");
        Label help = new Label(
            "Call inheritance patterns or allele-CN segments from sample tags. "
                + "Loaded = chromosomes already in memory. All chromosomes = full genome call.");
        help.getStyleClass().add("subsection-label");
        help.setWrapText(true);

        Label patternLabel = new Label("Pattern");
        patternLabel.getStyleClass().add("subsection-label");
        patternBox.setValue(Pattern.DE_NOVO);
        patternBox.setPrefWidth(160);
        patternBox.valueProperty().addListener((obs, o, n) -> refresh());
        HBox patternRow = new HBox(8, patternLabel, patternBox);
        patternRow.setAlignment(Pos.CENTER_LEFT);

        Label tracksTitle = new Label("Tagged tracks");
        tracksTitle.getStyleClass().add("section-header");

        reasonLabel.getStyleClass().add("subsection-label");
        reasonLabel.setWrapText(true);

        calculateLoadedButton.setMinWidth(130);
        calculateLoadedButton.getStyleClass().add("secondary-button");
        calculateLoadedButton.setOnAction(e -> {
            if (ready && this.onCalculateLoaded != null) {
                this.onCalculateLoaded.run();
            }
        });
        calculateAllButton.setMinWidth(180);
        calculateAllButton.getStyleClass().add("primary-button");
        calculateAllButton.setOnAction(e -> {
            if (ready && this.onCalculateAll != null) {
                this.onCalculateAll.run();
            }
        });
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox actionRow = new HBox(12, spacer, calculateLoadedButton, calculateAllButton);
        actionRow.setAlignment(Pos.CENTER_RIGHT);

        getChildren().addAll(
            title, help, patternRow, tracksTitle, summaryBox, reasonLabel, actionRow);
        refresh();
    }

    public Pattern selectedPattern() {
        Pattern p = patternBox.getValue();
        return p != null ? p : Pattern.DE_NOVO;
    }

    /** True when every tag the selected pattern needs has at least one track. */
    public boolean isReady() {
        return ready;
    }

    /** Why Calculate is disabled; {@code null} when ready. */
    public String notReadyReason() {
        return ready ? null : reasonLabel.getText();
    }

    /** Write the selected pattern's tag roles onto {@code filter} (and its class slices). */
    public void applyRolesToFilter(VariantFilter filter) {
        if (filter == null) {
            return;
        }
        Map<SampleTag, VariantFilter.GroupRole> roles = selectedPattern().roles();
        if (filter.hasClassSlices()) {
            filter.getPointSlice().setTagRoles(roles);
            filter.getSvSlice().setTagRoles(roles);
        } else {
            filter.setTagRoles(roles);
        }
    }

    /** Re-read tagged tracks (call when tags / tracks / groups change). */
    public void refresh() {
        Pattern pattern = selectedPattern();
        Map<SampleTag, Integer> counts = countTags();

        summaryBox.getChildren().clear();
        for (Map.Entry<SampleTag, VariantFilter.GroupRole> e : pattern.roles().entrySet()) {
            int n = counts.getOrDefault(e.getKey(), 0);
            Label row = new Label(
                e.getKey().displayName() + " (" + n + ") — " + roleText(e.getValue()));
            row.getStyleClass().add("value-label");
            summaryBox.getChildren().add(row);
        }

        String reason = null;
        if (pattern == Pattern.DE_NOVO) {
            if (counts.getOrDefault(SampleTag.CHILD, 0) == 0) {
                reason = "Tag a Child track.";
            } else if (counts.getOrDefault(SampleTag.MOTHER, 0)
                    + counts.getOrDefault(SampleTag.FATHER, 0) == 0) {
                reason = "Tag a Mother or Father track.";
            }
        } else if (pattern == Pattern.ALLELE_CN) {
            if (counts.getOrDefault(SampleTag.CHILD, 0) == 0) {
                reason = "Tag a Child track.";
            } else if (counts.getOrDefault(SampleTag.PARENTAL, 0)
                    + counts.getOrDefault(SampleTag.MARKER, 0) == 0) {
                reason = "Tag a Parental or Marker track.";
            }
        } else {
            for (SampleTag tag : pattern.tags) {
                if (counts.getOrDefault(tag, 0) == 0) {
                    reason = "Tag a " + tag.displayName() + " track.";
                    break;
                }
            }
        }
        ready = reason == null;
        calculateLoadedButton.setDisable(!ready);
        calculateAllButton.setDisable(!ready);
        reasonLabel.setText(reason != null ? reason : "");
        reasonLabel.setVisible(reason != null);
        reasonLabel.setManaged(reason != null);
    }

    private static Map<SampleTag, Integer> countTags() {
        Map<SampleTag, Integer> counts = new EnumMap<>(SampleTag.class);
        SampleRegistry registry = ServiceRegistry.getInstance().getSampleRegistry();
        for (SampleTrack track : registry.snapshotSampleTracks()) {
            if (track == null) {
                continue;
            }
            for (SampleTag tag : track.getTags()) {
                counts.merge(tag, 1, Integer::sum);
            }
        }
        return counts;
    }

    private static String roleText(VariantFilter.GroupRole role) {
        return switch (role) {
            case PRESENT -> "must be present";
            case ABSENT -> "must be absent";
            case HETEROZYGOUS -> "must be heterozygous";
            case HOMOZYGOUS -> "must be homozygous";
            case IGNORE -> "ignored";
        };
    }
}
