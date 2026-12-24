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

    @Test
    public void hlsResponseUsesFixedLengthWhenContentLengthKnown() throws Exception {
        byte[] payload = "segment-data".getBytes("UTF-8");
        fi.iki.elonen.NanoHTTPD.Response fixed = com.github.tvbox.osc.server.RemoteServer.buildHlsResponse(
                new Object[]{200, "video/mp2t", new java.io.ByteArrayInputStream(payload), (long) payload.length});
        assertNotNull(fixed);
        java.lang.reflect.Method sendMethod = fi.iki.elonen.NanoHTTPD.Response.class.getDeclaredMethod("send", java.io.OutputStream.class);
        sendMethod.setAccessible(true);
        java.io.ByteArrayOutputStream fixedOut = new java.io.ByteArrayOutputStream();
        sendMethod.invoke(fixed, fixedOut);
        String fixedRaw = fixedOut.toString("ISO-8859-1");
        assertTrue(fixedRaw.contains("Content-Length: " + payload.length));
        assertFalse(fixedRaw.toLowerCase().contains("transfer-encoding: chunked"));

        fi.iki.elonen.NanoHTTPD.Response chunked = com.github.tvbox.osc.server.RemoteServer.buildHlsResponse(
                new Object[]{200, "video/mp2t", new java.io.ByteArrayInputStream(payload), -1L});
        assertNotNull(chunked);
        java.io.ByteArrayOutputStream chunkedOut = new java.io.ByteArrayOutputStream();
        sendMethod.invoke(chunked, chunkedOut);
        String chunkedRaw = chunkedOut.toString("ISO-8859-1");
        assertTrue(chunkedRaw.toLowerCase().contains("transfer-encoding: chunked"));
    }

    @Test
    public void stripAcParamRemovesDuplicateAcWithoutTouchingOtherParams() {
        assertEquals("https://360zyzz.com/api.php/provide/vod/",
                com.github.tvbox.osc.viewmodel.SourceViewModel.stripAcParam("https://360zyzz.com/api.php/provide/vod/?ac=list"));
        assertEquals("https://example.com/api.php/provide/vod/?t=1&pg=2",
                com.github.tvbox.osc.viewmodel.SourceViewModel.stripAcParam("https://example.com/api.php/provide/vod/?ac=detail&t=1&pg=2"));
        assertEquals("https://example.com/api.php/provide/vod/?foo=bar#top",
                com.github.tvbox.osc.viewmodel.SourceViewModel.stripAcParam("https://example.com/api.php/provide/vod/?foo=bar&ac=list#top"));
        assertEquals("csp_Config",
                com.github.tvbox.osc.viewmodel.SourceViewModel.stripAcParam("csp_Config"));
    }

    @Test
    public void adjustSortFallsBackWhenAllCategoriesAreSubCategories() {
        java.util.List<com.github.tvbox.osc.bean.MovieSort.SortData> raw = new java.util.ArrayList<>();
        raw.add(new com.github.tvbox.osc.bean.MovieSort.SortData("1", "动作片"));
        raw.add(new com.github.tvbox.osc.bean.MovieSort.SortData("2", "喜剧片"));
        raw.add(new com.github.tvbox.osc.bean.MovieSort.SortData("3", "国产剧"));
        java.util.List<com.github.tvbox.osc.bean.MovieSort.SortData> adjusted =
                com.github.tvbox.osc.util.DefaultConfig.adjustSortForSource(null, raw, true);
        assertNotNull(adjusted);
        assertTrue("Expected fallback categories plus 主页, got " + adjusted.size(), adjusted.size() >= 4);
    }

    @Test
    public void adjustSortAttachesChildrenToNormalizedTopCategories() {
        java.util.List<com.github.tvbox.osc.bean.MovieSort.SortData> raw = new java.util.ArrayList<>();
        raw.add(new com.github.tvbox.osc.bean.MovieSort.SortData("20", "电影片"));
        raw.add(new com.github.tvbox.osc.bean.MovieSort.SortData("21", "连续剧"));
        raw.add(new com.github.tvbox.osc.bean.MovieSort.SortData("22", "综艺片"));
        raw.add(new com.github.tvbox.osc.bean.MovieSort.SortData("23", "动漫片"));
        raw.add(new com.github.tvbox.osc.bean.MovieSort.SortData("24", "短剧"));
        raw.add(new com.github.tvbox.osc.bean.MovieSort.SortData("1", "动作片"));
        raw.add(new com.github.tvbox.osc.bean.MovieSort.SortData("2", "国产剧"));
        raw.add(new com.github.tvbox.osc.bean.MovieSort.SortData("3", "大陆综艺"));
        raw.add(new com.github.tvbox.osc.bean.MovieSort.SortData("4", "国产动漫"));
        raw.add(new com.github.tvbox.osc.bean.MovieSort.SortData("5", "女恋总裁"));
        java.util.List<com.github.tvbox.osc.bean.MovieSort.SortData> adjusted =
                com.github.tvbox.osc.util.DefaultConfig.adjustSortForSource(null, raw, false);
        java.util.Map<String, com.github.tvbox.osc.bean.MovieSort.SortData> byName = new java.util.HashMap<>();
        for (com.github.tvbox.osc.bean.MovieSort.SortData sd : adjusted) {
            byName.put(sd.name, sd);
        }
        assertEquals(5, byName.size());
        assertFalse(byName.get("电影片").filters.isEmpty());
        assertFalse(byName.get("连续剧").filters.isEmpty());
        assertFalse(byName.get("综艺片").filters.isEmpty());
        assertFalse(byName.get("动漫片").filters.isEmpty());
        assertFalse(byName.get("短剧").filters.isEmpty());
    }

    @Test
    public void vodPlayDataRejectsNoDataPlaceholders() {
        assertFalse(VodPlayData.isValidId("no_data"));
        assertFalse(VodPlayData.isValidId("NoData"));
        assertFalse(VodPlayData.isValidId("none"));
        assertFalse(VodPlayData.isValidId("empty"));
        assertFalse(VodPlayData.isValidId("404"));
        assertFalse(VodPlayData.isValidId("undefined"));
        assertTrue(VodPlayData.isValidId("12345"));
    }

    @Test
    public void imgUtilRejectsRelativeAndEmptyUrls() {
        assertTrue(com.github.tvbox.osc.util.ImgUtil.isInvalidImageUrl(null));
        assertTrue(com.github.tvbox.osc.util.ImgUtil.isInvalidImageUrl(""));
        assertTrue(com.github.tvbox.osc.util.ImgUtil.isInvalidImageUrl("./images/404.jpg"));
        assertTrue(com.github.tvbox.osc.util.ImgUtil.isInvalidImageUrl("images/foo.png"));
        assertTrue(com.github.tvbox.osc.util.ImgUtil.isInvalidImageUrl("proxy://do=img&img="));
        assertFalse(com.github.tvbox.osc.util.ImgUtil.isInvalidImageUrl("https://example.com/a.jpg"));
        assertFalse(com.github.tvbox.osc.util.ImgUtil.isInvalidImageUrl("data:image/png;base64,abc"));
        assertFalse(com.github.tvbox.osc.util.ImgUtil.isInvalidImageUrl("proxy://do=img&url=abc"));
    }

    @Test
    public void searchHelperMergesNewlyAddedSourcesAndPrunesRemoved() {
        java.util.Map<String, String> saved = new java.util.HashMap<>();
        saved.put("old_kept", "1");
        saved.put("old_disabled", "0");
        saved.put("removed_site", "1");

        java.util.Map<String, String> current = new java.util.HashMap<>();
        current.put("old_kept", "1");
        current.put("old_disabled", "1");
        current.put("new_site", "1");

        java.util.HashMap<String, String> merged = com.github.tvbox.osc.util.SearchHelper.mergeSearchSources(saved, current);
        assertEquals(3, merged.size());
        assertEquals("1", merged.get("old_kept"));
        assertEquals("0", merged.get("old_disabled"));
        assertEquals("1", merged.get("new_site"));
        assertFalse(merged.containsKey("removed_site"));
    }
}
