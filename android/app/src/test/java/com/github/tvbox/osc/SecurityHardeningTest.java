package com.github.tvbox.osc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.github.catvod.crawler.js.DrpySRuleManager;
import com.github.catvod.crawler.js.DrpySServer;
import com.github.tvbox.osc.bean.AbsXml;
import com.github.tvbox.osc.player.controller.VodController;
import com.github.tvbox.osc.server.RemoteServer;
import com.github.tvbox.osc.util.CrashLogHandler;
import com.github.tvbox.osc.viewmodel.SourceViewModel;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.thoughtworks.xstream.XStream;
import com.thoughtworks.xstream.security.ForbiddenClassException;

import org.junit.Test;

public class SecurityHardeningTest {

    @Test
    public void drpyModuleAndFileNamesRejectTraversal() {
        assertTrue(DrpySServer.isSafeModuleName("暴风影视"));
        assertTrue(DrpySServer.isSafeModuleName("rule_v2.js"));
        assertFalse(DrpySServer.isSafeModuleName(null));
        assertFalse(DrpySServer.isSafeModuleName(""));
        assertFalse(DrpySServer.isSafeModuleName("../secret"));
        assertFalse(DrpySServer.isSafeModuleName("a/b"));
        assertFalse(DrpySServer.isSafeModuleName("a\\b"));
        assertFalse(DrpySServer.isSafeModuleName(".hidden"));

        assertTrue(DrpySRuleManager.isSafeName("_lib.crypto.js"));
        assertFalse(DrpySRuleManager.isSafeName("../../etc/passwd"));
        assertFalse(DrpySRuleManager.isSafeName("foo\0bar"));
    }

    @Test
    public void remoteServerEnforcesLoopbackLanAndPairing() {
        assertTrue(RemoteServer.isLoopbackAddress("127.0.0.1"));
        assertTrue(RemoteServer.isLoopbackAddress("::1"));
        assertFalse(RemoteServer.isLoopbackAddress("192.168.1.10"));
        assertFalse(RemoteServer.isLoopbackAddress(null));

        assertTrue(RemoteServer.isLoopbackOnlyPath("/hls"));
        assertTrue(RemoteServer.isLoopbackOnlyPath("/proxy"));
        assertTrue(RemoteServer.isLoopbackOnlyPath("/dns-query"));
        assertTrue(RemoteServer.isLoopbackOnlyPath("/dash/1"));
        assertFalse(RemoteServer.isLoopbackOnlyPath("/index.html"));

        assertTrue(RemoteServer.isLocalOrLanAddress("192.168.1.5"));
        assertTrue(RemoteServer.isLocalOrLanAddress("10.0.0.2"));
        assertTrue(RemoteServer.isLocalOrLanAddress("172.16.0.1"));
        assertFalse(RemoteServer.isLocalOrLanAddress("172.32.0.1"));
        assertFalse(RemoteServer.isLocalOrLanAddress("8.8.8.8"));
        assertFalse(RemoteServer.isLocalOrLanAddress(""));

        assertTrue(RemoteServer.isPairingRequiredPath("/action"));
        assertTrue(RemoteServer.isPairingRequiredPath("/upload"));
        assertTrue(RemoteServer.isPairingRequiredPath("/file/test"));
        assertTrue(RemoteServer.isPairingRequiredPath("/api/backup/export"));
        assertTrue(RemoteServer.isPairingRequiredPath("/api/backup/import"));
        assertTrue(RemoteServer.isPairingRequiredPath("/api/diag/crash"));
        assertFalse(RemoteServer.isPairingRequiredPath("/index.html"));

        assertTrue(RemoteServer.verifyPairingToken("123456", "123456", null));
        assertTrue(RemoteServer.verifyPairingToken("123456", null, "123456"));
        assertFalse(RemoteServer.verifyPairingToken("123456", "000000", null));
        assertFalse(RemoteServer.verifyPairingToken("123456", null, null));

        java.io.File baseDir = new java.io.File(System.getProperty("java.io.tmpdir"), "ponyo_base_test");
        java.io.File siblingDir = new java.io.File(System.getProperty("java.io.tmpdir"), "ponyo_base_test2");
        assertTrue(RemoteServer.isPathWithinBase(baseDir, baseDir));
        assertTrue(RemoteServer.isPathWithinBase(baseDir, new java.io.File(baseDir, "sub/file.txt")));
        assertFalse(RemoteServer.isPathWithinBase(baseDir, new java.io.File(baseDir, "../secret.txt")));
        assertFalse(RemoteServer.isPathWithinBase(baseDir, new java.io.File(siblingDir, "file.txt")));
    }

    @Test
    public void xstreamRejectsArbitraryClasses() {
        XStream xstream = SourceViewModel.createSafeXStream(AbsXml.class);
        try {
            xstream.fromXML("<java.lang.ProcessBuilder><command><string>id</string></command></java.lang.ProcessBuilder>");
            fail("Expected ForbiddenClassException for ProcessBuilder");
        } catch (ForbiddenClassException expected) {
            // Expected fail-closed behavior
        }
    }

    @Test
    public void qualityBadgeFormatsResolutionTiers() {
        assertEquals("[ 4K · 3840×1616 ]", VodController.formatQualityBadge(3840, 1616));
        assertEquals("[ 1080P · 1920×1080 ]", VodController.formatQualityBadge(1920, 1080));
        assertEquals("[ 1080P · 1920×804 ]", VodController.formatQualityBadge(1920, 804));
        assertEquals("[ 720P · 1280×720 ]", VodController.formatQualityBadge(1280, 720));
        assertEquals("[ 640×360 ]", VodController.formatQualityBadge(640, 360));
    }

    @Test
    public void crashLogHandlerSanitizesSecretsAndFormatsJson() {
        String raw = "GET https://example.com/a?token=secret123&password=pw999\n"
                + "Authorization: Bearer my-jwt-token\n"
                + "x-ponyo-token: 654321";
        String sanitized = CrashLogHandler.sanitizeText(raw);
        assertFalse(sanitized.contains("secret123"));
        assertFalse(sanitized.contains("pw999"));
        assertFalse(sanitized.contains("my-jwt-token"));
        assertFalse(sanitized.contains("654321"));
        assertTrue(sanitized.contains("token=[REDACTED]"));
        assertTrue(sanitized.contains("password=[REDACTED]"));

        String json = CrashLogHandler.formatCrashEntryJson(
                1700000000000L,
                "main",
                new IllegalStateException("fail?token=abc123")
        );
        JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
        assertEquals(1700000000000L, obj.get("timestamp_ms").getAsLong());
        assertEquals("main", obj.get("thread").getAsString());
        assertEquals("java.lang.IllegalStateException", obj.get("exception").getAsString());
        assertFalse(obj.get("message").getAsString().contains("abc123"));
        assertFalse(obj.get("stacktrace").getAsString().contains("abc123"));
        assertTrue(obj.get("stacktrace").getAsString().contains("[REDACTED]"));
    }
}
