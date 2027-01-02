package com.github.catvod.crawler.js;

import android.text.TextUtils;
import android.util.Log;

import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.base.App;
import com.github.tvbox.osc.bean.SourceBean;
import com.github.tvbox.osc.util.LOG;
import com.github.tvbox.osc.util.OkGoHelper;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * drpyS 规则拉取与缓存：订阅刷新后，遍历 type-4 源得到 module 名，
 * 从 children-api 的 /drpys/manifest + /drpys/rule 增量更新本地 files/drpys/。
 */
public class DrpySRuleManager {

    private static final String TAG = "DrpySRuleManager";
    private static final String DEFAULT_BASE = "https://api.ponyo.fun/drpys/";
    private static final ExecutorService executor = Executors.newSingleThreadExecutor();
    private static final Set<String> syncing = new HashSet<>();
    private static boolean resyncRequested = false;

    public static File rulesDir() {
        File dir = new File(App.getInstance().getFilesDir(), "drpys");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    public static void syncAsync() {
        synchronized (syncing) {
            if (!syncing.isEmpty()) {
                resyncRequested = true;
                return;
            }
            syncing.add("busy");
            resyncRequested = false;
        }
        executor.execute(() -> {
            while (true) {
                try {
                    sync();
                } catch (Throwable e) {
                    Log.e(TAG, "sync error: " + e.getMessage());
                } finally {
                    synchronized (syncing) {
                        if (resyncRequested) {
                            resyncRequested = false;
                            continue;
                        }
                        syncing.clear();
                        break;
                    }
                }
            }
        });
    }

    private static void sync() throws IOException {
        List<String> modules = type4Modules();
        if (modules.isEmpty()) return;
        String base = drpysBase();
        Map<String, String> manifest = fetchManifest(base);
        if (manifest == null || manifest.isEmpty()) {
            Log.w(TAG, "sync abort: manifest empty, base=" + base);
            return;
        }
        Log.i(TAG, "sync: " + modules.size() + " modules, manifest " + manifest.size() + " entries");

        File dir = rulesDir();
        File canonicalDir;
        try {
            canonicalDir = dir.getCanonicalFile();
        } catch (Throwable e) {
            Log.e(TAG, "rulesDir canonical error: " + e.getMessage());
            return;
        }
        Set<String> libs = new HashSet<>();
        for (String module : modules) {
            if (!isSafeName(module)) continue;
            String sha = manifest.get(module);
            if (sha == null) continue;
            File f;
            try {
                f = new File(canonicalDir, module + ".js").getCanonicalFile();
                if (!f.getAbsolutePath().startsWith(canonicalDir.getAbsolutePath() + File.separator)) continue;
            } catch (Throwable e) {
                continue;
            }
            String js;
            if (f.isFile() && sha.equalsIgnoreCase(sha256(f))) {
                js = readFile(f); // 未变，读现有内容以扫描 _lib 依赖
            } else {
                byte[] rawBytes = fetchRule(base, module, sha);
                if (rawBytes == null || rawBytes.length == 0) continue;
                js = decodeUtf8NoBom(rawBytes);
                String trimmed = js.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("{\"error\"")) continue;
                String actualSha = sha256Bytes(rawBytes);
                if (!sha.equalsIgnoreCase(actualSha)) {
                    LOG.i("echo-drpys-rule-sha-mismatch " + module
                            + " expected=" + shaPrefix(sha)
                            + " actual=" + shaPrefix(actualSha)
                            + " bytes=" + rawBytes.length);
                    continue;
                }
                writeBytes(f, rawBytes);
                LOG.i("echo-drpys-rule-updated " + module);
            }
            libs.addAll(libDeps(js));
        }
        // 拉取 _lib 依赖（仅 .js；.cjs 需服务器端扩展后再支持）
        for (String lib : libs) {
            if (!lib.endsWith(".js") || !isSafeName(lib)) continue;
            String libModule = lib.substring(0, lib.length() - 3); // 去掉 .js
            String sha = manifest.get(libModule);
            if (sha == null) continue;
            File f;
            try {
                f = new File(canonicalDir, lib).getCanonicalFile();
                if (!f.getAbsolutePath().startsWith(canonicalDir.getAbsolutePath() + File.separator)) continue;
            } catch (Throwable e) {
                continue;
            }
            if (f.isFile() && sha.equalsIgnoreCase(sha256(f))) continue;
            byte[] rawBytes = fetchRule(base, libModule, sha);
            if (rawBytes == null || rawBytes.length == 0) continue;
            String trimmed = decodeUtf8NoBom(rawBytes).trim();
            if (trimmed.isEmpty() || trimmed.startsWith("{\"error\"")) continue;
            String actualSha = sha256Bytes(rawBytes);
            if (!sha.equalsIgnoreCase(actualSha)) {
                LOG.i("echo-drpys-lib-sha-mismatch " + lib
                        + " expected=" + shaPrefix(sha)
                        + " actual=" + shaPrefix(actualSha)
                        + " bytes=" + rawBytes.length);
                continue;
            }
            writeBytes(f, rawBytes);
            LOG.i("echo-drpys-lib-updated " + lib);
        }
    }

    public static boolean isSafeName(String name) {
        return name != null && !name.isEmpty()
                && !name.contains("/") && !name.contains("\\")
                && !name.contains("..") && name.indexOf('\0') < 0
                && !name.startsWith(".");
    }

    private static final java.util.regex.Pattern LIB_REQ =
            java.util.regex.Pattern.compile("require\\(['\"](\\./)?(_lib[\\w.\\-]+)['\"]\\)");

    /** 扫描规则 JS 里 require('./_lib.xxx.js') / $.require(...) 引用的本地依赖名。 */
    private static Set<String> libDeps(String js) {
        Set<String> set = new HashSet<>();
        if (js == null || js.isEmpty()) return set;
        java.util.regex.Matcher m = LIB_REQ.matcher(js);
        while (m.find()) {
            String lib = m.group(2);
            if (lib != null && !lib.isEmpty()) set.add(lib);
        }
        return set;
    }

    private static String readFile(File f) {
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            byte[] bytes = new byte[(int) f.length()];
            int off = 0;
            while (off < bytes.length) {
                int r = in.read(bytes, off, bytes.length - off);
                if (r < 0) break;
                off += r;
            }
            return new String(bytes, 0, off, StandardCharsets.UTF_8);
        } catch (Throwable e) {
            return "";
        }
    }

    private static List<String> type4Modules() {
        List<String> modules = new ArrayList<>();
        try {
            List<SourceBean> list = ApiConfig.get().getSourceBeanList();
            for (SourceBean sb : list) {
                if (sb == null || sb.getType() != 4) continue;
                String api = sb.getApi();
                if (api == null) continue;
                String module = moduleOf(api);
                if (module != null) modules.add(module);
            }
        } catch (Throwable e) {
            Log.e(TAG, "type4Modules error: " + e.getMessage());
        }
        return modules;
    }

    public static String moduleOf(String api) {
        try {
            java.net.URL u = new java.net.URL(api);
            String p = u.getPath();
            int idx = p.indexOf("/api/");
            if (idx < 0) return null;
            String module = p.substring(idx + 5);
            if (module.endsWith("/")) module = module.substring(0, module.length() - 1);
            if (module.isEmpty()) return null;
            module = URLDecoder.decode(module.replace("+", "%2B"), "UTF-8");
            return module.isEmpty() ? null : module;
        } catch (Throwable e) {
            return null;
        }
    }

    private static String drpysBase() {
        // drpy 规则服务器是 App 固定后端，与订阅地址无关。
        // 原实现跟随订阅主机（API_URL），当订阅托管在 CDN（如 cdn.jsdelivr.net）时
        // 会拼出 https://cdn.jsdelivr.net/drpys/ 这种无效地址，导致 manifest 为空、
        // 规则永远不同步。这里固定使用 DEFAULT_BASE，仅允许订阅主机本身就是
        // api.ponyo.fun 时保持等价行为。
        return DEFAULT_BASE;
    }

    private static Map<String, String> fetchManifest(String base) {
        String json = httpGet(base + "manifest");
        if (json == null || json.trim().isEmpty() || !json.trim().startsWith("{")) return null;
        try {
            JSONObject obj = new JSONObject(json);
            java.util.HashMap<String, String> map = new java.util.HashMap<>();
            java.util.Iterator<String> keys = obj.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                map.put(k, obj.getString(k));
            }
            return map;
        } catch (Throwable e) {
            return null;
        }
    }

    private static String shaPrefix(String sha) {
        if (sha == null || sha.isEmpty()) return "";
        return sha.length() <= 8 ? sha : sha.substring(0, 8);
    }

    private static String decodeUtf8NoBom(byte[] rawBytes) {
        String s = new String(rawBytes, StandardCharsets.UTF_8);
        if (!s.isEmpty() && s.charAt(0) == '\uFEFF') {
            return s.substring(1);
        }
        return s;
    }

    private static byte[] fetchRule(String base, String module, String expectedSha) {
        try {
            String url = base + "rule?name=" + URLEncoder.encode(module, "UTF-8");
            String v = shaPrefix(expectedSha);
            if (v.length() == 8) {
                url += "&v=" + v;
            }
            return httpGetBytes(url, true);
        } catch (Throwable e) {
            return null;
        }
    }

    private static byte[] httpGetBytes(String url, boolean noCache) {
        try {
            OkHttpClient client = OkGoHelper.getDefaultClient();
            if (client == null) {
                Log.w(TAG, "httpGetBytes skipped: default client is null");
                return null;
            }
            Request.Builder rb = new Request.Builder().url(url)
                    .header("User-Agent", "Mozilla/5.0");
            if (noCache) {
                rb.header("Cache-Control", "no-cache");
            }
            try (Response res = client.newCall(rb.get().build()).execute()) {
                if (!res.isSuccessful() || res.body() == null) return null;
                return res.body().bytes();
            }
        } catch (Throwable e) {
            Log.e(TAG, "httpGetBytes error " + url + " " + e.getMessage());
            return null;
        }
    }

    private static String httpGet(String url) {
        try {
            OkHttpClient client = OkGoHelper.getDefaultClient();
            if (client == null) {
                Log.w(TAG, "httpGet skipped: default client is null");
                return null;
            }
            Request request = new Request.Builder().url(url)
                    .header("User-Agent", "Mozilla/5.0").get().build();
            try (Response res = client.newCall(request).execute()) {
                if (!res.isSuccessful() || res.body() == null) return null;
                return res.body().string();
            }
        } catch (Throwable e) {
            Log.e(TAG, "httpGet error " + url + " " + e.getMessage());
            return null;
        }
    }

    public static String sha256Bytes(byte[] content) {
        if (content == null) return "";
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(content);
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Throwable e) {
            return "";
        }
    }

    public static String sha256String(String content) {
        if (content == null) return "";
        return sha256Bytes(content.getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256(File f) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) >= 0) md.update(buf, 0, n);
            }
            byte[] d = md.digest();
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Throwable e) {
            return "";
        }
    }

    private static void writeBytes(File f, byte[] content) {
        File tmp = new File(f.getParentFile(), f.getName() + ".tmp." + Thread.currentThread().getId());
        try {
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(content);
                out.flush();
            }
            if (!tmp.renameTo(f)) {
                // 某些文件系统目标已存在时 renameTo 失败，先删后重命名
                if (f.exists()) f.delete();
                if (!tmp.renameTo(f)) {
                    try (FileOutputStream out = new FileOutputStream(f)) {
                        out.write(content);
                        out.flush();
                    }
                    tmp.delete();
                }
            }
        } catch (Throwable e) {
            tmp.delete();
            Log.e(TAG, "writeBytes error: " + e.getMessage());
        }
    }
}
