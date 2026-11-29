package org.baseplayer.services;

import java.util.List;

import org.baseplayer.components.sidebars.FeatureTrackColumnSidebar;
import org.baseplayer.components.sidebars.SampleTrackColumnSidebar;
import org.baseplayer.draw.DrawStack;
import org.baseplayer.draw.GenomicCanvas;
import org.baseplayer.utils.BaseUtils;

import javafx.beans.property.IntegerProperty;
import javafx.scene.control.SplitPane;

/**
 * Coordinates events and communication between components.
 * Handles draw updates, divider synchronization, memory monitoring.
 */
public class EventCoordinator {
  
  private final Runtime runtime = Runtime.getRuntime();
  private final List<DrawStack> drawStacks;
  private FeatureTrackColumnSidebar featureTrackColumnSidebar;
  private SampleTrackColumnSidebar sidebarPanel;
  
  public EventCoordinator(List<DrawStack> drawStacks) {
    this.drawStacks = drawStacks;
  }
  
  public void setFeatureTrackColumnSidebar(FeatureTrackColumnSidebar sidebar) {
    this.featureTrackColumnSidebar = sidebar;
  }
  
  public void setSidebarPanel(SampleTrackColumnSidebar sidebarPanel) {
    this.sidebarPanel = sidebarPanel;
  }
  
  /**
   * Setup draw update listener that triggers redraws across all components.
   *
   * <p>Each {@code draw()} is a {@link org.baseplayer.draw.PaintScheduler} request,
   * so toggles of {@link GenomicCanvas#update} only enqueue paints — nested GC
   * writes cannot happen.
   */
  public void setupDrawUpdateListener(IntegerProperty memoryUsage) {
    GenomicCanvas.update.addListener((observable, oldValue, newValue) -> {
      redrawAll(memoryUsage);
    });
  }

  private void redrawAll(IntegerProperty memoryUsage) {
    for (DrawStack pane : drawStacks) {
      pane.cytobandCanvas.draw();
      pane.chromosomeCanvas.draw();
      pane.sampleTrackCanvas.draw();
      if (pane.sampleAggregateCanvas != null) {
        pane.sampleAggregateCanvas.draw();
      }
    }

    for (DrawStack stack : drawStacks) {
      if (stack.featureAggregateCanvas != null) {
        stack.featureAggregateCanvas.draw();
      }
      if (stack.featureTrackCanvas != null) {
        stack.featureTrackCanvas.draw();
      }
    }

    if (featureTrackColumnSidebar != null) {
      featureTrackColumnSidebar.draw();
    }

    if (sidebarPanel != null) {
      sidebarPanel.draw();
    }

    memoryUsage.set(BaseUtils.toMegabytes.apply(runtime.totalMemory() - runtime.freeMemory()));
  }
  
  /**
   * Synchronize divider positions across multiple split panes.
   * When one divider moves, the corresponding dividers in other panes move too.
   */
  public static void synchronizeDividers(SplitPane drawPane, SplitPane chromPane, SplitPane featureTracksPane) {
    // Listen to drawPane dividers and sync to others
    drawPane.getDividers().forEach(divider -> {
      divider.positionProperty().addListener((obs, oldVal, newVal) -> {
        int index = drawPane.getDividers().indexOf(divider);
        if (index < chromPane.getDividers().size()) {
          chromPane.getDividers().get(index).setPosition(newVal.doubleValue());
        }
        if (index < featureTracksPane.getDividers().size()) {
          featureTracksPane.getDividers().get(index).setPosition(newVal.doubleValue());
        }
      });
    });
    
    // Listen to chromPane dividers and sync to others
    chromPane.getDividers().forEach(divider -> {
      divider.positionProperty().addListener((obs, oldVal, newVal) -> {
        int index = chromPane.getDividers().indexOf(divider);
        if (index < drawPane.getDividers().size()) {
          drawPane.getDividers().get(index).setPosition(newVal.doubleValue());
        }
        if (index < featureTracksPane.getDividers().size()) {
          featureTracksPane.getDividers().get(index).setPosition(newVal.doubleValue());
        }
      });
    });
    
    // Listen to featureTracksPane dividers and sync to others
    featureTracksPane.getDividers().forEach(divider -> {
      divider.positionProperty().addListener((obs, oldVal, newVal) -> {
        int index = featureTracksPane.getDividers().indexOf(divider);
        if (index < drawPane.getDividers().size()) {
          drawPane.getDividers().get(index).setPosition(newVal.doubleValue());
        }
        if (index < chromPane.getDividers().size()) {
          chromPane.getDividers().get(index).setPosition(newVal.doubleValue());
        }
      });
    });
  }
  
  /**
   * Take snapshots of all draw canvases for smooth scrolling/zooming.
   */
  public void takeCanvasSnapshots() {
    for (DrawStack pane : drawStacks) {
      pane.sampleTrackCanvas.snapshot = pane.sampleTrackCanvas.snapshot(null, null);
    }
  }
  
  /**
   * Trigger a full redraw update.
   */
  public static void triggerUpdate() {
    GenomicCanvas.update.set(!GenomicCanvas.update.get());
  }
}
