package org.baseplayer.draw;

import java.util.function.Consumer;

import javafx.geometry.Point2D;
import javafx.scene.canvas.Canvas;
import javafx.scene.canvas.GraphicsContext;
import javafx.scene.layout.StackPane;

/**
 * Owned full-host overlay canvas. Callers {@link #claim}/{@link #release}; the layer
 * is the sole writer of its {@link GraphicsContext} via {@link PaintScheduler}.
 */
public final class OverlayLayer {

  private final Canvas canvas;
  private final GraphicsContext gc;
  private final Runnable paintTask = this::paintNow;

  private Object owner;
  private Consumer<GraphicsContext> painter;

  public OverlayLayer(StackPane host, boolean mouseTransparent) {
    canvas = new Canvas();
    canvas.setManaged(false);
    canvas.setMouseTransparent(mouseTransparent);
    canvas.widthProperty().bind(host.widthProperty());
    canvas.heightProperty().bind(host.heightProperty());
    gc = canvas.getGraphicsContext2D();
    host.getChildren().add(canvas);
    host.widthProperty().addListener((obs, o, n) -> requestPaint());
    host.heightProperty().addListener((obs, o, n) -> requestPaint());
  }

  public Canvas getCanvas() {
    return canvas;
  }

  public Point2D sceneToLocal(Point2D scene) {
    if (scene == null) {
      return null;
    }
    return canvas.sceneToLocal(scene);
  }

  /**
   * Claim this layer for {@code owner} and schedule a paint with {@code painter}.
   * Replaces any previous claim.
   */
  public void claim(Object owner, Consumer<GraphicsContext> painter) {
    this.owner = owner;
    this.painter = painter;
    requestPaint();
  }

  /** Release if {@code owner} currently holds the layer. */
  public void release(Object owner) {
    if (owner != null && owner == this.owner) {
      this.owner = null;
      this.painter = null;
      requestPaint();
    }
  }

  /** Drop any claim and clear. */
  public void clear() {
    owner = null;
    painter = null;
    requestPaint();
  }

  public Object getOwner() {
    return owner;
  }

  private void requestPaint() {
    PaintScheduler.request(paintTask);
  }

  private void paintNow() {
    double w = canvas.getWidth();
    double h = canvas.getHeight();
    if (w <= 0 || h <= 0) {
      return;
    }
    gc.clearRect(0, 0, w, h);
    Consumer<GraphicsContext> p = painter;
    if (p != null) {
      p.accept(gc);
    }
  }
}
