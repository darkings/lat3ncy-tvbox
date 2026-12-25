package com.github.tvbox.osc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.util.AppUpdateChecker;

import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

public class AppUpdateAndFailoverTest {

    @Test
    public void fallbackSubscriptionUrlMatchesPrimaryOnly() {
        assertEquals(
                ApiConfig.BACKUP_SUBSCRIPTION_URL,
                ApiConfig.getFallbackSubscriptionUrl(ApiConfig.PRIMARY_SUBSCRIPTION_URL)
        );
        assertEquals(
                ApiConfig.BACKUP_SUBSCRIPTION_URL,
                ApiConfig.getFallbackSubscriptionUrl(ApiConfig.PRIMARY_SUBSCRIPTION_URL + "?t=123")
        );
        assertNull(ApiConfig.getFallbackSubscriptionUrl("https://example.com/ponyo.json"));
        assertNull(ApiConfig.getFallbackSubscriptionUrl(null));
        assertNull(ApiConfig.getFallbackSubscriptionUrl(""));
    }

    @Test
    public void trustedSelfHostedMainJarRequiresExactHostAndMd5() {
        assertTrue(ApiConfig.isTrustedSelfHostedMainJar(
                "https://api.ponyo.fun/assets/jar/spider.jar",
                "979a0f38641dc90f27fcb0f1209cf025"
        ));
        assertTrue(ApiConfig.isTrustedSelfHostedMainJar(
                "img+https://api.ponyo.fun/assets/jar/spider.jar?v=1",
                "979a0f38641dc90f27fcb0f1209cf025"
        ));
        assertFalse(ApiConfig.isTrustedSelfHostedMainJar(
                "https://api.ponyo.fun/assets/jar/spider.jar",
                ""
        ));
        assertFalse(ApiConfig.isTrustedSelfHostedMainJar(
                "https://api.ponyo.fun/assets/jar/spider.jar.evil",
                "979a0f38641dc90f27fcb0f1209cf025"
        ));
        assertFalse(ApiConfig.isTrustedSelfHostedMainJar(
                "https://evil.example.com/spider.jar",
                "979a0f38641dc90f27fcb0f1209cf025"
        ));
    }

    @Test
    public void slowRemoteScriptApiDetectionFiltersGithubMirrors() {
        assertTrue(ApiConfig.isSlowRemoteScriptApi("https://ghproxy.net/https://raw.githubusercontent.com/a/b.js"));
        assertTrue(ApiConfig.isSlowRemoteScriptApi("https://github.com/foo/bar.js"));
        assertTrue(ApiConfig.isSlowRemoteScriptApi("https://raw.githubusercontent.com/foo/bar.js"));
        assertFalse(ApiConfig.isSlowRemoteScriptApi("https://api.ponyo.fun/libs/douban.js"));
        assertFalse(ApiConfig.isSlowRemoteScriptApi("csp_AppYsV2"));
        assertFalse(ApiConfig.isSlowRemoteScriptApi(""));
        assertFalse(ApiConfig.isSlowRemoteScriptApi(null));
    }

    @Test
    public void parseUpdateInfoAndVersionComparisonWork() {
        String valid = "{"
                + "\"version_code\": 202612251,"
                + "\"version_name\": \"Ponyo-20261225-jx3.0.3\","
                + "\"apk_url\": \"https://api.ponyo.fun/releases/ponyo.apk\","
                + "\"sha256\": \"ABCDEF1234\","
                + "\"notes\": \"修复spider加载\","
                + "\"force\": true"
                + "}";
        AppUpdateChecker.UpdateInfo info = AppUpdateChecker.parseUpdateInfo(valid);
        assertNotNull(info);
        assertEquals(202612251, info.versionCode);
        assertEquals("Ponyo-20261225-jx3.0.3", info.versionName);
        assertEquals("https://api.ponyo.fun/releases/ponyo.apk", info.apkUrl);
        assertEquals("abcdef1234", info.sha256);
        assertEquals("修复spider加载", info.notes);
        assertTrue(info.force);

        assertTrue(AppUpdateChecker.hasNewerVersion(202612243, info));
        assertFalse(AppUpdateChecker.hasNewerVersion(202612251, info));
        assertFalse(AppUpdateChecker.hasNewerVersion(202612252, info));
        assertFalse(AppUpdateChecker.hasNewerVersion(202612243, null));

        assertNull(AppUpdateChecker.parseUpdateInfo(""));
        assertNull(AppUpdateChecker.parseUpdateInfo(null));
        assertNull(AppUpdateChecker.parseUpdateInfo("{bad json"));
        assertNull(AppUpdateChecker.parseUpdateInfo("{\"version_code\": 0, \"apk_url\": \"https://x/a.apk\"}"));
        assertNull(AppUpdateChecker.parseUpdateInfo("{\"version_code\": 10, \"apk_url\": \"ftp://x/a.apk\"}"));
    }

    @Test
    public void sha256HexMatchesKnownDigest() throws Exception {
        File tmp = File.createTempFile("ponyo_sha_test", ".bin");
        try {
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write("abc".getBytes(StandardCharsets.UTF_8));
            }
            assertEquals(
                    "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                    AppUpdateChecker.sha256Hex(tmp)
            );
        } finally {
            tmp.delete();
        }
    }
}
