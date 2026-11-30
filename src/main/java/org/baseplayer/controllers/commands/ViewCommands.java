package org.baseplayer.controllers.commands;

import org.baseplayer.MainApp;
import org.baseplayer.components.SettingsDialog;
import org.baseplayer.controllers.MainController;
import org.baseplayer.controllers.MenuBarController;

import javafx.stage.Stage;
import javafx.stage.Window;

/**
 * Handles view and UI operations: stack management, dark mode, window controls, settings.
 */
public class ViewCommands {
  
  /**
   * Add a new draw stack.
   */
  public static void addStack() {
    MainController.addStack(true);
  }
  
  /**
   * Remove the last draw stack.
   */
  public static void removeStack() {
    MainController.addStack(false);
  }
  
  /**
   * Toggle dark mode.
   */
  public static void toggleDarkMode() {
    MainApp.setDarkMode();
  }
  
  /**
   * Run garbage collection to free memory and refresh the memory bar.
   */
  public static void cleanMemory() {
    MenuBarController.runGarbageCollectionAndRefresh();
  }
  
  /**
   * Open the settings dialog.
   */
  public static void openSettings() {
    try {
      new SettingsDialog().show();
    } catch (Exception e) {
      System.err.println("Error opening settings: " + e.getMessage());
    }
  }
  
  /**
   * Minimize the application window.
   */
  public static void minimizeWindow() {
    Stage stage = MainApp.stage;
    if (stage != null && stage.isShowing() && !stage.isIconified()) {
      stage.setIconified(true);
    }
  }
  
  /**
   * Toggle maximize/restore the application window.
   * Same {@link MainApp#stage} identity — recreating the Stage fires
   * {@code showingProperty} listeners and hides peer windows (Analysis).
   */
  public static void maximizeWindow() {
    Stage stage = MainApp.stage;
    if (stage != null && stage.isShowing()) {
      stage.setMaximized(!stage.isMaximized());
    }
  }
  
  /**
   * Close the application window.
   */
  public static void closeWindow() {
    if (!org.baseplayer.controllers.commands.FileCommands.confirmDiscardIfDirty()) {
      return;
    }
    Window window = MainApp.stage.getScene().getWindow();
    if (window instanceof Stage stage) {
      // Avoid re-prompting from setOnCloseRequest after user already confirmed.
      stage.setOnCloseRequest(null);
      org.baseplayer.analysis.manager.MinimizedAnalysisManagerWindow.handleCleanup();
      stage.close();
    }
  }
}
