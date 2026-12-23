package com.github.tvbox.osc;

import static org.junit.Assert.assertEquals;

import com.github.tvbox.osc.bean.Movie;
import com.github.tvbox.osc.player.LiveChannelNavigator;
import com.github.tvbox.osc.player.controller.VodController;
import com.github.tvbox.osc.util.MotionHelper;
import com.github.tvbox.osc.util.SearchResultDeduper;

import java.util.Arrays;
import java.util.List;

import org.junit.Test;

public class TvUxMotionTest {

    @Test
    public void motionHelperHonorsReduceMotionSpec() {
        assertEquals(1.06f, MotionHelper.focusScaleFor(true, false), 0.0001f);
        assertEquals(1.0f, MotionHelper.focusScaleFor(false, false), 0.0001f);
        assertEquals(1.0f, MotionHelper.focusScaleFor(true, true), 0.0001f);
        assertEquals(1.0f, MotionHelper.focusScaleFor(false, true), 0.0001f);

        assertEquals(120L, MotionHelper.focusDurationFor(true, false));
        assertEquals(100L, MotionHelper.focusDurationFor(false, false));
        assertEquals(0L, MotionHelper.focusDurationFor(true, true));
        assertEquals(0L, MotionHelper.focusDurationFor(false, true));
    }

    @Test
    public void vodControllerProgressiveSeekStepsAndBounds() {
        assertEquals(10_000L, VodController.computeSeekDeltaMs(0, true));
        assertEquals(-10_000L, VodController.computeSeekDeltaMs(2, false));
        assertEquals(15_000L, VodController.computeSeekDeltaMs(3, true));
        assertEquals(30_000L, VodController.computeSeekDeltaMs(8, true));
        assertEquals(-60_000L, VodController.computeSeekDeltaMs(16, false));

        assertEquals(0L, VodController.clampSeekTarget(5_000L, -10_000L, 120_000L));
        assertEquals(120_000L, VodController.clampSeekTarget(115_000L, 20_000L, 120_000L));
        assertEquals(45_000L, VodController.clampSeekTarget(30_000L, 15_000L, 120_000L));
    }

    @Test
    public void vodControllerFormatsQualityBadgeWithCodecAndFps() {
        assertEquals("[ 4K · 3840×2160 ]", VodController.formatQualityBadge(3840, 2160));
        assertEquals("[ 4K · HEVC · 60fps · 3840×2160 ]", VodController.formatQualityBadge(3840, 2160, "hevc", 59.97f));
        assertEquals("[ 1080P · H.264 · 23.9fps · 1920×1080 ]", VodController.formatQualityBadge(1920, 1080, "H.264", 23.9f));
        assertEquals("[ 720P · AV1 · 1280×720 ]", VodController.formatQualityBadge(1280, 720, "av1", 0f));
        assertEquals(true, VodController.shouldConsumeBackToCancelOutro(true));
        assertEquals(false, VodController.shouldConsumeBackToCancelOutro(false));
    }

    @Test
    public void liveNavigatorAndSearchDeduperWorkCleanly() {
        assertEquals("1 · CCTV-1", LiveChannelNavigator.formatNumericPreview(1, "CCTV-1"));
        assertEquals("12", LiveChannelNavigator.formatNumericPreview(12, ""));

        Movie.Video a = new Movie.Video();
        a.sourceKey = "s1";
        a.id = "100";
        a.name = "庆余年";
        Movie.Video b = new Movie.Video();
        b.sourceKey = "s1";
        b.id = "100";
        b.name = "庆余年";
        b.pic = "https://img.example.net/p.jpg";
        b.note = "更新至10集";
        Movie.Video c = new Movie.Video();
        c.sourceKey = "s2";
        c.id = "100";
        c.name = "庆余年";

        List<Movie.Video> deduped = SearchResultDeduper.dedupeVideos(Arrays.asList(a, b, c));
        assertEquals(2, deduped.size());
        assertEquals("https://img.example.net/p.jpg", deduped.get(0).pic);
    }
}
