package com.github.tvbox.osc;

import static org.junit.Assert.assertEquals;

import com.github.tvbox.osc.bean.Movie;
import com.github.tvbox.osc.player.LiveChannelNavigator;
import com.github.tvbox.osc.player.controller.VodController;
import com.github.tvbox.osc.util.AmbientBackdropHelper;
import com.github.tvbox.osc.util.MotionHelper;
import com.github.tvbox.osc.util.SearchResultDeduper;

import java.util.Arrays;
import java.util.List;

import org.junit.Test;
import static org.junit.Assert.assertTrue;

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

    @Test
    public void ambientBackdropClampsBrightAndDarkColorsToCinemaEnvelope() {
        int whiteClamped = AmbientBackdropHelper.clampCinemaAuraColor(0xFFFFFF);
        int wr = (whiteClamped >> 16) & 0xFF;
        int wg = (whiteClamped >> 8) & 0xFF;
        int wb = whiteClamped & 0xFF;
        int wMax = Math.max(wr, Math.max(wg, wb));
        assertTrue("Expected bright white to clamp down <= 0.49*255, got " + wMax, wMax <= 126);
        assertTrue("Expected bright white to lift above pitch black, got " + wMax, wMax >= 50);

        int blackClamped = AmbientBackdropHelper.clampCinemaAuraColor(0x000000);
        int bMax = Math.max((blackClamped >> 16) & 0xFF,
                Math.max((blackClamped >> 8) & 0xFF, blackClamped & 0xFF));
        assertTrue("Expected pure black to lift into soft ambient floor, got " + bMax, bMax >= 50 && bMax <= 126);

        int neonClamped = AmbientBackdropHelper.clampCinemaAuraColor(0xFF0000);
        int nr = (neonClamped >> 16) & 0xFF;
        int ng = (neonClamped >> 8) & 0xFF;
        int nb = neonClamped & 0xFF;
        float nMax = Math.max(nr, Math.max(ng, nb)) / 255f;
        float nMin = Math.min(nr, Math.min(ng, nb)) / 255f;
        float nSat = nMax <= 0f ? 0f : (nMax - nMin) / nMax;
        assertTrue("Expected pure neon red saturation <= 0.60, got " + nSat, nSat <= 0.60f);
        assertTrue("Expected pure neon red value <= 0.50, got " + nMax, nMax <= 0.50f);
    }
}
