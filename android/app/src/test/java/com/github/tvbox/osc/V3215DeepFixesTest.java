package com.github.tvbox.osc;

import com.github.catvod.crawler.js.DrpySRuleManager;
import com.github.catvod.crawler.js.DrpySRuntime;
import com.github.tvbox.osc.ui.fragment.PlayFragment;
import com.github.tvbox.osc.util.FileUtils;
import com.github.tvbox.osc.util.HlsCacheProxy;

import org.junit.Test;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class V3215DeepFixesTest {

    @Test
    public void webViewSniffSessionDispatchChecksGenerationAndAttachedState() {
        assertTrue(PlayFragment.shouldDispatchSniffedUrl(7, 7, true));
        assertFalse(PlayFragment.shouldDispatchSniffedUrl(7, 8, true));
        assertFalse(PlayFragment.shouldDispatchSniffedUrl(7, 7, false));
    }

    @Test
    public void drpysSha256BytesPreservesUtf8Bom() {
        byte[] withBom = new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, 'v', 'a', 'r', ' ', 'r', ';'};
        byte[] withoutBom = "var r;".getBytes(StandardCharsets.UTF_8);
        String bomHash = DrpySRuleManager.sha256Bytes(withBom);
        String plainHash = DrpySRuleManager.sha256Bytes(withoutBom);
        assertEquals(64, bomHash.length());
        assertFalse(bomHash.equals(plainHash));
        assertEquals(DrpySRuleManager.sha256String("var r;"), plainHash);
    }

    @Test
    public void drpysModuleOfDecodesPercentEncodedNameAndKeepsPlus() {
        assertEquals("七猫短剧", DrpySRuleManager.moduleOf("http://127.0.0.1:5757/api/%E4%B8%83%E7%8C%AB%E7%9F%AD%E5%89%A7"));
        assertEquals("foo+bar", DrpySRuleManager.moduleOf("http://127.0.0.1:5757/api/foo+bar/"));
        assertNull(DrpySRuleManager.moduleOf("http://127.0.0.1:5757/other/x"));
    }

    @Test
    public void drpysRuntimePreambleFixesUrljoin2DoubleOrigin() throws Exception {
        Field f = DrpySRuntime.class.getDeclaredField("PREAMBLE");
        f.setAccessible(true);
        String preamble = (String) f.get(null);
        assertTrue(preamble.contains("var rest = clean.slice(origin.length);"));
        assertFalse(preamble.contains("origin ? origin + path + to"));
    }

    @Test
    public void hlsCacheProxyFindHeaderValueIsCaseInsensitiveAndTrims() {
        Map<String, String> headers = new HashMap<>();
        headers.put("user-agent", "  Mozilla/5.0 Test  ");
        headers.put("REFERER", " https://example.com/p ");
        headers.put("Origin", "   ");
        assertEquals("Mozilla/5.0 Test", HlsCacheProxy.findHeaderValue(headers, "User-Agent"));
        assertEquals("https://example.com/p", HlsCacheProxy.findHeaderValue(headers, "referer"));
        assertNull(HlsCacheProxy.findHeaderValue(headers, "Origin"));
        assertNull(HlsCacheProxy.findHeaderValue(headers, "Cookie"));
    }

    @Test
    public void fileUtilsSaveCacheAndRecursiveDeleteWorkSafely() throws Exception {
        File dir = Files.createTempDirectory("ponyo-v3215-test").toFile();
        try {
            File target = new File(dir, "cache.json");
            FileUtils.saveCache(target, "{\"ok\":1}");
            assertTrue(target.isFile());
            String content = new String(FileUtils.readSimple(target), StandardCharsets.UTF_8);
            assertEquals("{\"ok\":1}", content);
            // Overwrite atomically
            FileUtils.saveCache(target, "{\"ok\":2,\"extra\":\"abc\"}");
            String updated = new String(FileUtils.readSimple(target), StandardCharsets.UTF_8);
            assertEquals("{\"ok\":2,\"extra\":\"abc\"}", updated);
            // Safe recursive delete on non-empty and missing dirs
            File nested = new File(dir, "nested");
            assertTrue(nested.mkdirs());
            FileUtils.saveCache(new File(nested, "a.txt"), "hello");
            FileUtils.recursiveDelete(nested);
            assertFalse(nested.exists());
            FileUtils.recursiveDelete(new File(dir, "does-not-exist"));
        } finally {
            FileUtils.recursiveDelete(dir);
        }
    }
}
