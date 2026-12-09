package org.baseplayer.services;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;

import org.baseplayer.samples.Sample;
import org.baseplayer.samples.SampleGroup;
import org.baseplayer.samples.SampleTrack;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import javafx.application.Platform;
import javafx.scene.paint.Color;

class SampleTrackInclusionTest {

  @BeforeAll
  static void initJavaFx() {
    try {
      Platform.startup(() -> {});
    } catch (IllegalStateException ignored) {
      // toolkit already started
    }
  }

  @Test
  void trackFlagFalseExcludesEvenWhenUngrouped() {
    SampleRegistry registry = new SampleRegistry();
    SampleTrack track = track(registry, "S1");
    assertTrue(registry.isTrackIncludedInProject(track));

    registry.setTrackIncludedInProject(track, false);
    assertFalse(track.isIncludedInProject());
    assertFalse(registry.isTrackIncludedInProject(track));
  }

  @Test
  void groupedTrackFollowsGroupInclusionWhenTrackFlagOn() {
    SampleRegistry registry = new SampleRegistry();
    SampleTrack track = track(registry, "S1");
    SampleGroup group = registry.createSampleGroup("G1", Color.web("#4db8ff"));
    registry.assignTrackToGroup(track, group.getId());

    assertTrue(registry.isTrackIncludedInProject(track));

    registry.setGroupIncludedInProject(group.getId(), false);
    assertFalse(registry.isTrackIncludedInProject(track));

    registry.setGroupIncludedInProject(group.getId(), true);
    assertTrue(registry.isTrackIncludedInProject(track));

    registry.setTrackIncludedInProject(track, false);
    assertFalse(registry.isTrackIncludedInProject(track));
  }

  @Test
  void getIncludedSampleTracksOmitsExcludedTracks() {
    SampleRegistry registry = new SampleRegistry();
    SampleTrack keep = track(registry, "Keep");
    SampleTrack drop = track(registry, "Drop");
    registry.setTrackIncludedInProject(drop, false);

    var included = registry.getIncludedSampleTracks();
    assertTrue(included.contains(keep));
    assertFalse(included.contains(drop));
  }

  private static SampleTrack track(SampleRegistry registry, String name) {
    SampleTrack track = new SampleTrack(new Sample(Path.of(name + ".bam")));
    track.setName(name);
    registry.getSampleTracks().add(track);
    registry.getSampleList().add(name);
    return track;
  }
}
