package org.baseplayer.project;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.UUID;

import org.baseplayer.samples.Sample;
import org.baseplayer.samples.SampleTrack;
import org.baseplayer.services.ServiceRegistry;

/**
 * Resolves the live project file/directory, creating a scratch Untitled project when
 * the session has not been saved yet. First real Save can {@link #promoteScratchTo}.
 */
public final class ProjectPaths {

  private static final String SCRATCH_ROOT = ".baseplayer";
  private static final String SCRATCH_PROJECTS = "projects";

  private ProjectPaths() {}

  /** Project {@code .bpproj} path; never null after return (may create scratch). */
  public static Path ensureProjectFile() throws IOException {
    ProjectSessionState session = ProjectSessionState.get();
    Path file = session.getFile();
    if (file != null) {
      Path parent = file.getParent();
      if (parent != null) {
        Files.createDirectories(parent);
      }
      return file;
    }
    Path dir = scratchRoot()
        .resolve("untitled-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
    Files.createDirectories(dir);
    Path proj = dir.resolve("Untitled.bpproj");
    if (!Files.exists(proj)) {
      ProjectDocument empty = new ProjectDocument();
      empty.name = "Untitled";
      ProjectSerializer.write(empty, proj);
    }
    session.bindScratchFile(proj);
    return proj;
  }

  /** Directory containing the project file (derived tables live here). */
  public static Path ensureProjectDirectory() throws IOException {
    Path file = ensureProjectFile();
    Path parent = file.getParent();
    if (parent == null) {
      throw new IOException("Project file has no parent directory: " + file);
    }
    Files.createDirectories(parent);
    return parent;
  }

  public static boolean isScratch(Path projectFile) {
    if (projectFile == null) {
      return false;
    }
    try {
      Path abs = projectFile.toAbsolutePath().normalize();
      return abs.startsWith(scratchRoot().toAbsolutePath().normalize());
    } catch (IOException | RuntimeException ex) {
      return false;
    }
  }

  /**
   * Move scratch project directory to sit beside {@code newProjectFile}, then rebind
   * the session. No-op when not scratch or same directory.
   */
  public static void promoteScratchTo(Path newProjectFile) throws IOException {
    if (newProjectFile == null) {
      return;
    }
    ProjectSessionState session = ProjectSessionState.get();
    Path oldFile = session.getFile();
    if (!isScratch(oldFile)) {
      return;
    }
    Path oldDir = oldFile.getParent();
    Path newDir = newProjectFile.getParent();
    if (oldDir == null || newDir == null) {
      return;
    }
    Path oldAbs = oldDir.toAbsolutePath().normalize();
    Path newAbs = newDir.toAbsolutePath().normalize();
    if (oldAbs.equals(newAbs)) {
      return;
    }
    Files.createDirectories(newAbs);
    try (var stream = Files.list(oldAbs)) {
      for (Path child : stream.toList()) {
        Path name = child.getFileName();
        if (name == null) {
          continue;
        }
        // Skip the old .bpproj — caller writes the new one.
        if (child.equals(oldFile.toAbsolutePath().normalize())) {
          continue;
        }
        Path dest = newAbs.resolve(name.toString());
        Files.move(child, dest, StandardCopyOption.REPLACE_EXISTING);
        rewriteSamplePaths(child, dest);
      }
    }
    // Best-effort cleanup of empty scratch dir + old proj file.
    try {
      Files.deleteIfExists(oldFile);
      Files.deleteIfExists(oldAbs);
    } catch (IOException ignored) {
      // leave scratch remnants
    }
  }

  private static void rewriteSamplePaths(Path from, Path to) {
    if (from == null || to == null) {
      return;
    }
    Path fromAbs = from.toAbsolutePath().normalize();
    Path toAbs = to.toAbsolutePath().normalize();
    for (SampleTrack track : ServiceRegistry.getInstance().getSampleRegistry().getSampleTracks()) {
      if (track == null) {
        continue;
      }
      java.util.List<Sample> toReplace = new java.util.ArrayList<>();
      for (Sample sample : track.getSamples()) {
        if (sample == null
            || sample.getDataType() != Sample.DataType.TABLE
            || sample.getPath() == null
            || sample.getMappedTable() == null) {
          continue;
        }
        try {
          if (sample.getPath().toAbsolutePath().normalize().equals(fromAbs)) {
            toReplace.add(sample);
          }
        } catch (RuntimeException ignored) {
          // leave path
        }
      }
      for (Sample sample : toReplace) {
        Sample replacement = new Sample(toAbs, sample.getMappedTable());
        replacement.visible = sample.visible;
        replacement.overlay = sample.overlay;
        track.getSamples().remove(sample);
        track.addSample(replacement);
      }
    }
  }

  private static Path scratchRoot() throws IOException {
    Path root = Path.of(System.getProperty("user.home"), SCRATCH_ROOT, SCRATCH_PROJECTS);
    Files.createDirectories(root);
    return root;
  }
}
