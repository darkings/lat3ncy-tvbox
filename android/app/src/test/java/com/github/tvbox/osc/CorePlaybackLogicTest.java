package com.github.tvbox.osc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.github.tvbox.osc.bean.VodInfo;
import com.github.tvbox.osc.util.HistoryHelper;
import com.github.tvbox.osc.util.M3u8;
import com.github.tvbox.osc.util.VodPlayData;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;

public class CorePlaybackLogicTest {

    @Test
    public void vodPlayDataValidatesIdsPlaceholdersAndSeries() {
        assertTrue(VodPlayData.isBlank(null));
        assertTrue(VodPlayData.isBlank("   "));
        assertFalse(VodPlayData.isBlank(" 第1集 "));

        assertTrue(VodPlayData.isPlaceholderText("搜索失败"));
        assertTrue(VodPlayData.isPlaceholderText("ERROR"));
        assertFalse(VodPlayData.isPlaceholderText("正常影片"));

        assertFalse(VodPlayData.isValidId("msearch:123"));
        assertFalse(VodPlayData.isValidId("null"));
        assertTrue(VodPlayData.isValidId("vod_42"));

        assertTrue(VodPlayData.isValidEpisode("第1集", "https://media.example/1.m3u8"));
        assertFalse(VodPlayData.isValidEpisode("点我播放", "https://media.example/1.m3u8"));
        assertFalse(VodPlayData.isValidEpisode("第1集", "解析失败"));

        VodInfo info = new VodInfo();
        assertFalse(VodPlayData.hasValidPlayData(info));
        VodInfo.VodSeriesFlag flag = new VodInfo.VodSeriesFlag();
        flag.name = "主线路";
        info.seriesFlags = new ArrayList<>(Collections.singletonList(flag));
        VodInfo.VodSeries ep = new VodInfo.VodSeries("第1集", "https://media.example/1.m3u8");
        info.seriesMap = new LinkedHashMap<>();
        info.seriesMap.put("主线路", new ArrayList<>(Collections.singletonList(ep)));
        assertTrue(VodPlayData.hasValidPlayData(info));
    }

    @Test
    public void m3u8PurifyRemovesAdSegmentsAndKeepsEndlist() {
        assertNull(M3u8.purify("", ""));
        assertNull(M3u8.purify("", "not-a-playlist"));

        String playlist = "#EXTM3U\n"
                + "#EXT-X-VERSION:3\n"
                + "#EXT-X-TARGETDURATION:10\n"
                + "#EXTINF:10.0,\n"
                + "https://cdn.example/main/seg1.ts\n"
                + "#EXTINF:10.0,\n"
                + "https://cdn.example/main/seg2.ts\n"
                + "#EXTINF:10.0,\n"
                + "https://cdn.example/main/seg3.ts\n"
                + "#EXTINF:10.0,\n"
                + "https://cdn.example/main/seg4.ts\n"
                + "#EXTINF:10.0,\n"
                + "https://cdn.example/main/seg5.ts\n"
                + "#EXT-X-DISCONTINUITY\n"
                + "#EXTINF:5.0,\n"
                + "https://adservice.example/ads/preroll.ts\n"
                + "#EXT-X-DISCONTINUITY\n"
                + "#EXTINF:10.0,\n"
                + "https://cdn.example/main/seg6.ts\n"
                + "#EXT-X-ENDLIST\n";

        String purified = M3u8.purify("https://cdn.example/main/", playlist);
        assertNotNull(purified);
        assertTrue(purified.startsWith("#EXTM3U"));
        assertTrue(purified.contains("seg1.ts"));
        assertTrue(purified.contains("seg6.ts"));
        assertTrue(purified.contains("#EXT-X-ENDLIST"));
        assertFalse(purified.contains("adservice.example"));
    }

    @Test
    public void historyHelperParsesApiLinesAndBoundsHistorySize() {
        assertEquals(30, HistoryHelper.getHisNum(0));
        assertEquals(50, HistoryHelper.getHisNum(1));
        assertEquals(100, HistoryHelper.getHisNum(2));
        assertEquals(30, HistoryHelper.getHisNum(99));
        assertEquals("50条", HistoryHelper.getHistoryNumName(1));

        String built = HistoryHelper.buildApiLine("主订阅", "https://api.ponyo.fun/ponyo.json");
        assertEquals("主订阅", HistoryHelper.getApiLineName(built));
        assertEquals("https://api.ponyo.fun/ponyo.json", HistoryHelper.getApiLineUrl(built));
    }

    @Test
    public void hlsRetryDelayUsesCappedExponentialBackoff() {
        assertEquals(1000L, xyz.doikki.videoplayer.exo.HlsErrorHandlingPolicy.computeRetryDelayMs(1));
        assertEquals(2000L, xyz.doikki.videoplayer.exo.HlsErrorHandlingPolicy.computeRetryDelayMs(2));
        assertEquals(4000L, xyz.doikki.videoplayer.exo.HlsErrorHandlingPolicy.computeRetryDelayMs(3));
        assertEquals(4000L, xyz.doikki.videoplayer.exo.HlsErrorHandlingPolicy.computeRetryDelayMs(10));
    }

    @Test
    public void catchupDurationHandlesMidnightCrossing() {
        assertEquals(3600L, com.github.tvbox.osc.ui.activity.LivePlayActivity.computeCatchupDurationSec(3600L));
        assertEquals(3600L, com.github.tvbox.osc.ui.activity.LivePlayActivity.computeCatchupDurationSec(-82800L));
        assertEquals(86400L, com.github.tvbox.osc.ui.activity.LivePlayActivity.computeCatchupDurationSec(0L));
    }

    @Test
    public void reverseSortEpisodeMathIsConsistent() {
        assertEquals(1, com.github.tvbox.osc.ui.fragment.PlayFragment.computeNextEpisodeIndex(0, false));
        assertEquals(8, com.github.tvbox.osc.ui.fragment.PlayFragment.computeNextEpisodeIndex(9, true));
        assertEquals(0, com.github.tvbox.osc.ui.fragment.PlayFragment.computePrevEpisodeIndex(1, false));
        assertEquals(9, com.github.tvbox.osc.ui.fragment.PlayFragment.computePrevEpisodeIndex(8, true));
        assertEquals(1, com.github.tvbox.osc.ui.fragment.PlayFragment.computeLogicalEpisodeNumber(9, 10, true));
        assertEquals(10, com.github.tvbox.osc.ui.fragment.PlayFragment.computeLogicalEpisodeNumber(0, 10, true));
        assertEquals(1, com.github.tvbox.osc.ui.fragment.PlayFragment.computeLogicalEpisodeNumber(0, 10, false));
    }

    @Test
    public void m3u8PurifyHandlesOrphanCueInKeyUriAndPrerollHeaders() {
        String playlist = "#EXTM3U\n"
                + "#EXT-X-VERSION:3\n"
                + "#EXT-X-TARGETDURATION:10\n"
                + "#EXT-X-KEY:METHOD=AES-128,URI=\"1\"\n"
                + "#EXT-X-CUE-IN\n"
                + "#EXTINF:10.0,\n"
                + "https://cdn.example/main/ep1_001.ts\n"
                + "#EXTINF:10.0,\n"
                + "https://cdn.example/main/ep1_002.ts\n"
                + "#EXTINF:10.0,\n"
                + "https://cdn.example/main/ep1_003.ts\n"
                + "#EXT-X-ENDLIST\n";
        String purified = M3u8.purify("https://cdn.example/main/", playlist);
        assertNotNull(purified);
        assertTrue(purified.startsWith("#EXTM3U"));
        // Orphan #EXT-X-CUE-IN must not drop the real segment
        assertTrue(purified.contains("ep1_001.ts"));
        // resolveUriLine must not replace "1" inside METHOD=AES-128
        assertTrue(purified.contains("METHOD=AES-128,URI=\"https://cdn.example/main/1\""));

        // Pre-roll ad group must not strip #EXTM3U header
        String preroll = "#EXTM3U\n"
                + "#EXT-X-VERSION:3\n"
                + "#EXT-X-TARGETDURATION:10\n"
                + "#EXTINF:5.0,\n"
                + "https://adservice.example/ads/pre.ts\n"
                + "#EXT-X-DISCONTINUITY\n"
                + "#EXTINF:10.0,\n"
                + "https://cdn.example/main/seg1.ts\n"
                + "#EXTINF:10.0,\n"
                + "https://cdn.example/main/seg2.ts\n"
                + "#EXTINF:10.0,\n"
                + "https://cdn.example/main/seg3.ts\n"
                + "#EXTINF:10.0,\n"
                + "https://cdn.example/main/seg4.ts\n"
                + "#EXT-X-DISCONTINUITY\n"
                + "#EXTINF:5.0,\n"
                + "https://adservice.example/ads/post.ts\n"
                + "#EXT-X-ENDLIST\n";
        String purifiedPre = M3u8.purify("https://cdn.example/main/", preroll);
        assertNotNull(purifiedPre);
        assertTrue(purifiedPre.startsWith("#EXTM3U"));
        assertFalse(purifiedPre.contains("adservice.example"));
        assertTrue(purifiedPre.contains("seg1.ts"));
    }
}
