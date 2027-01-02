package com.github.catvod.crawler.js;

import android.content.Context;
import android.text.TextUtils;
import android.util.Log;

import com.github.tvbox.osc.util.LOG;

import java.io.File;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import fi.iki.elonen.NanoHTTPD;

/**
 * 本地 drpyS 服务：监听 127.0.0.1:5757，把 type-4 源的 /api/:module 请求
 * 路由到 DrpySRuntime（QuickJS 执行本地缓存的 drpyS 规则）。
 *
 * 请求协议与 drpy-node 一致：
 * - filter=true            -> 首页 class_parse
 * - ac=detail&t=&pg=       -> 分类 一级
 * - ac=detail&ids=         -> 详情 二级
 * - wd=                    -> 搜索 搜索
 * - play=&flag=            -> 播放 lazy
 */
public class DrpySServer extends NanoHTTPD {

    private static final String TAG = "DrpySServer";
    private final File rulesDir;
    // 规则热更新支持：记录每个 runtime 加载时的文件 sha256，
    // getRuntime 时 sha 变化（DrpySRuleManager.sync 已覆盖文件）则销毁旧 runtime 重建。
    // 修复：App 启动时首页请求先于 sync 完成 -> 旧规则被 putIfAbsent 缓存 -> 
    //       sync 后文件已新但缓存仍是旧版（实测哔哩影视线路顺序 39ms 竞态）。
    private final java.util.Map<String, String> runtimeShas = new ConcurrentHashMap<>();
    private static final int MAX_RUNTIMES = 8;
    private final java.util.Map<String, DrpySRuntime> runtimes = new java.util.LinkedHashMap<String, DrpySRuntime>(16, 0.75f, true);
    private final java.util.Map<String, String> runtimeMeta = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Object> moduleLocks = new ConcurrentHashMap<>();

    public DrpySServer(Context context, File rulesDir) {
        // 严格绑定回环地址 127.0.0.1，防止局域网未授权访问与 SSRF
        super("127.0.0.1", 5757);
        this.rulesDir = rulesDir;
    }

    public static boolean isSafeModuleName(String module) {
        if (module == null || module.isEmpty()) return false;
        if (module.contains("/") || module.contains("\\") || module.contains("..")
                || module.indexOf('\0') >= 0 || module.startsWith(".")) {
            return false;
        }
        return true;
    }

    private Object lockFor(String module) {
        Object lock = moduleLocks.get(module);
        if (lock == null) {
            Object created = new Object();
            Object prev = moduleLocks.putIfAbsent(module, created);
            lock = prev != null ? prev : created;
        }
        return lock;
    }

    public synchronized void startQuietly() {
        if (isAlive()) return;
        try {
            start(10000, false);
            LOG.i("echo-drpys-server-started 5757");
        } catch (IOException e) {
            LOG.i("echo-drpys-server-start-error " + e.getMessage());
            try {
                stop();
            } catch (Throwable ignored) {}
        }
    }

    @Override
    public Response serve(IHTTPSession session) {
        try {
            String uri = session.getUri();
            if (uri == null) return notFound();
            String path = uri;
            int q = path.indexOf('?');
            if (q >= 0) path = path.substring(0, q);
            // /api/:module
            if (!path.startsWith("/api/")) return notFound();
            String module = path.substring(5);
            if (TextUtils.isEmpty(module)) return notFound();
            module = decodeModule(module);
            if (!isSafeModuleName(module)) return notFound();

            Map<String, String> params = session.getParms();
            String ac = params.get("ac");
            String wd = params.get("wd");
            String play = params.get("play");
            String t = params.get("t");
            String pg = params.get("pg");
            String ids = params.get("ids");
            String flag = params.get("flag");
            String filter = params.get("filter");

            DrpySRuntime runtime = acquireRuntime(module);
            if (runtime == null) return jsonError("rule not found: " + module);
            String result;
            try {
                if (!TextUtils.isEmpty(play)) {
                    // drpy-node: play(flag, id) -> lazy 的 this.input = id(=play 参数)，this.flag = flag
                    result = runtime.playContent(play, flag);
                } else if (!TextUtils.isEmpty(wd)) {
                    result = runtime.searchContent(wd, pg == null ? "1" : pg);
                } else if (!TextUtils.isEmpty(ids)) {
                    result = runtime.detailContent(ids);
                } else if ("detail".equals(ac) && !TextUtils.isEmpty(t)) {
                    // ext = base64(JSON) 筛选参数（TVBox type=4 协议），解析后传给规则一级 MY_FL
                    result = runtime.categoryContent(t, pg == null ? "1" : pg, decodeExtFilters(params.get("ext")));
                } else {
                    // filter=true 或缺省 -> 首页
                    result = runtime.homeContent("true".equals(filter) || "1".equals(filter));
                }
            } finally {
                runtime.release();
            }
            if (result == null) result = "{}";
            return json(result);
        } catch (Throwable e) {
            Log.e(TAG, "serve error: " + e.getMessage());
            return jsonError("internal error");
        }
    }

    private DrpySRuntime acquireRuntime(String module) {
        for (int attempt = 0; attempt < 2; attempt++) {
            DrpySRuntime rt = getRuntime(module);
            if (rt == null) return null;
            if (rt.retain()) return rt;
        }
        return null;
    }

    private DrpySRuntime getRuntime(String module) {
        if (!isSafeModuleName(module)) return null;
        File f;
        try {
            File baseDir = rulesDir.getCanonicalFile();
            f = new File(baseDir, module + ".js").getCanonicalFile();
            if (!f.getAbsolutePath().startsWith(baseDir.getAbsolutePath() + File.separator)) {
                return null;
            }
        } catch (IOException e) {
            return null;
        }
        if (!f.isFile()) return null;
        String meta = f.lastModified() + ":" + f.length();
        synchronized (runtimes) {
            DrpySRuntime cached = runtimes.get(module);
            if (cached != null && meta.equals(runtimeMeta.get(module))) {
                return cached;
            }
        }
        String js = readFile(f);
        if (js == null || js.trim().isEmpty()) return null;
        String sha = sha16(js);
        synchronized (lockFor(module)) {
            DrpySRuntime r;
            synchronized (runtimes) {
                r = runtimes.get(module);
                if (r != null && sha.equals(runtimeShas.get(module))) {
                    runtimeMeta.put(module, meta);
                    return r;
                }
            }
            DrpySRuntime rt = new DrpySRuntime();
            if (!rt.loadRule(js)) {
                rt.destroy();
                return null;
            }
            DrpySRuntime evicted = null;
            synchronized (runtimes) {
                runtimeShas.put(module, sha);
                runtimeMeta.put(module, meta);
                runtimes.put(module, rt);
                if (runtimes.size() > MAX_RUNTIMES) {
                    java.util.Iterator<java.util.Map.Entry<String, DrpySRuntime>> it = runtimes.entrySet().iterator();
                    if (it.hasNext()) {
                        java.util.Map.Entry<String, DrpySRuntime> oldest = it.next();
                        if (!module.equals(oldest.getKey())) {
                            evicted = oldest.getValue();
                            runtimeShas.remove(oldest.getKey());
                            runtimeMeta.remove(oldest.getKey());
                            it.remove();
                        }
                    }
                }
            }
            if (r != null && r != evicted) {
                try { r.destroy(); } catch (Throwable ignored) {}
            }
            if (evicted != null) {
                try { evicted.destroy(); } catch (Throwable ignored) {}
            }
            return rt;
        }
    }

    /** 内容指纹：sha256 前 16 个 hex 字符（快速变化检测）。 */
    private static String sha16(String s) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) sb.append(String.format("%02x", d[i]));
            return sb.toString();
        } catch (Throwable e) {
            return String.valueOf(s.hashCode());  // 兜底：退化用 hashCode
        }
    }

    /**
     * 解析 TVBox type=4 协议的 ext 筛选参数：base64({"key":"value",...})。
     * 值为空字符串的键（"全部"等占位）跳过，不传给规则。
     */
    private java.util.Map<String, String> decodeExtFilters(String ext) {
        if (ext == null || ext.trim().isEmpty()) return null;
        try {
            byte[] decoded;
            try {
                decoded = android.util.Base64.decode(ext, android.util.Base64.DEFAULT);
            } catch (IllegalArgumentException badBase64) {
                decoded = android.util.Base64.decode(ext, android.util.Base64.URL_SAFE | android.util.Base64.NO_WRAP);
            }
            String json = new String(decoded, "UTF-8");
            org.json.JSONObject obj = new org.json.JSONObject(json);
            java.util.Map<String, String> fl = new java.util.HashMap<>();
            java.util.Iterator<String> keys = obj.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                String v = obj.optString(k, "");
                if (!v.isEmpty()) fl.put(k, v);
            }
            return fl.isEmpty() ? null : fl;
        } catch (Throwable e) {
            Log.w(TAG, "decode ext filters failed: " + e.getMessage());
            return null;
        }
    }

    private String decodeModule(String module) {
        try {
            if (module.contains("%")) {
                return java.net.URLDecoder.decode(module, "UTF-8");
            }
        } catch (Throwable ignored) {}
        return module;
    }

    private String readFile(File f) {
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            byte[] bytes = new byte[(int) f.length()];
            int off = 0, n;
            while (off < bytes.length && (n = in.read(bytes, off, bytes.length - off)) >= 0) {
                off += n;
            }
            return new String(bytes, 0, off, java.nio.charset.StandardCharsets.UTF_8);
        } catch (Throwable e) {
            return null;
        }
    }

    private Response json(String body) {
        return NanoHTTPD.newFixedLengthResponse(
                Response.Status.OK, "application/json; charset=utf-8", body);
    }

    private Response jsonError(String msg) {
        String safe = msg == null ? "" : msg
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r");
        return NanoHTTPD.newFixedLengthResponse(
                Response.Status.OK, "application/json; charset=utf-8",
                "{\"error\":\"" + safe + "\"}");
    }

    private Response notFound() {
        return NanoHTTPD.newFixedLengthResponse(
                Response.Status.NOT_FOUND, NanoHTTPD.MIME_PLAINTEXT, "404");
    }

    public void destroyAll() {
        java.util.List<DrpySRuntime> toClose;
        synchronized (runtimes) {
            toClose = new java.util.ArrayList<>(runtimes.values());
            runtimes.clear();
            runtimeShas.clear();
            runtimeMeta.clear();
        }
        for (DrpySRuntime r : toClose) {
            try { r.destroy(); } catch (Throwable ignored) {}
        }
    }
}
