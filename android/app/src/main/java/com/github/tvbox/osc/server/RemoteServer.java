package com.github.tvbox.osc.server;

import static com.github.tvbox.osc.util.RegexUtils.getPattern;

import android.annotation.SuppressLint;
import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.Environment;
import android.text.TextUtils;
import android.util.Base64;

import com.github.tvbox.osc.R;
import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.base.App;
import com.github.tvbox.osc.bean.VodInfo;
import com.github.tvbox.osc.event.RefreshEvent;
import com.github.tvbox.osc.event.ServerEvent;
import com.github.tvbox.osc.receiver.PushReceiver;
import com.github.tvbox.osc.util.FileUtils;
import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.util.LOG;
import com.orhanobut.hawk.Hawk;
import com.github.tvbox.osc.util.OkGoHelper;
import com.github.tvbox.osc.util.Proxy;
import com.google.gson.JsonArray;
import com.google.gson.Gson;
import com.google.gson.JsonObject;

import org.greenrobot.eventbus.EventBus;

import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UnsupportedEncodingException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.security.SecureRandom;
import java.util.Locale;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Comparator;
import java.util.Date;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import fi.iki.elonen.NanoHTTPD;

/**
 * @author pj567
 * @date :2021/1/5
 * @description:
 */
public class RemoteServer extends NanoHTTPD {
    private Context mContext;
    public static int serverPort = 9978;
    private boolean isStarted = false;
    private final String pairingPin = generatePairingPin();
    private DataReceiver mDataReceiver;
    public static String m3u8Content;
    private ArrayList<RequestProcess> getRequestList = new ArrayList<>();
    private ArrayList<RequestProcess> postRequestList = new ArrayList<>();

    public RemoteServer(int port, Context context) {
        super(port);
        mContext = context;
        addGetRequestProcess();
        addPostRequestProcess();
    }

    private void addGetRequestProcess() {
        getRequestList.add(new RawRequestProcess(this.mContext, "/", R.raw.index, NanoHTTPD.MIME_HTML));
        getRequestList.add(new RawRequestProcess(this.mContext, "/index.html", R.raw.index, NanoHTTPD.MIME_HTML));
        getRequestList.add(new RawRequestProcess(this.mContext, "/style.css", R.raw.style, "text/css"));
        getRequestList.add(new RawRequestProcess(this.mContext, "/ui.css", R.raw.ui, "text/css"));
        getRequestList.add(new RawRequestProcess(this.mContext, "/jquery.js", R.raw.jquery, "application/x-javascript"));
        getRequestList.add(new RawRequestProcess(this.mContext, "/script.js", R.raw.script, "application/x-javascript"));
        getRequestList.add(new RawRequestProcess(this.mContext, "/favicon.ico", R.drawable.app_icon, "image/x-icon"));
        getRequestList.add(new CacheRequestProcess());
    }

    private void addPostRequestProcess() {
        postRequestList.add(new InputRequestProcess(this));
        postRequestList.add(new CacheRequestProcess());
    }

    public String getPairingPin() {
        return pairingPin;
    }

    private static String generatePairingPin() {
        int code = new SecureRandom().nextInt(1_000_000);
        return String.format("%06d", code);
    }

    public static boolean isPairingRequiredPath(String path) {
        if (path == null) return false;
        return "/action".equals(path)
                || "/upload".equals(path)
                || "/newFolder".equals(path)
                || "/delFolder".equals(path)
                || "/delFile".equals(path)
                || "/api/backup/export".equals(path)
                || "/api/backup/import".equals(path)
                || "/api/diag/crash".equals(path)
                || path.startsWith("/file/")
                || path.startsWith("/push/");
    }

    public static boolean verifyPairingToken(String expectedPin, String queryToken, String headerToken) {
        if (expectedPin == null || expectedPin.isEmpty()) return false;
        String supplied = (headerToken != null && !headerToken.isEmpty()) ? headerToken : queryToken;
        if (supplied == null || supplied.length() != expectedPin.length()) return false;
        int diff = 0;
        for (int i = 0; i < expectedPin.length(); i++) {
            diff |= expectedPin.charAt(i) ^ supplied.charAt(i);
        }
        return diff == 0;
    }

    @Override
    public void start(int timeout, boolean daemon) throws IOException {
        isStarted = true;
        super.start(timeout, daemon);
        EventBus.getDefault().post(new ServerEvent(ServerEvent.SERVER_SUCCESS));
    }

    @Override
    public void stop() {
        super.stop();
        isStarted = false;
    }

    private Response getProxy(Object[] rs){
        try {
            if (rs == null || rs.length < 3) {
                LOG.e("echo-proxy error: empty proxy result");
                return NanoHTTPD.newFixedLengthResponse(Response.Status.INTERNAL_ERROR, NanoHTTPD.MIME_PLAINTEXT, "500");
            }
            if (rs[0] instanceof NanoHTTPD.Response) return (NanoHTTPD.Response) rs[0];
            int code = (int) rs[0];
            String mime = (String) rs[1];
            InputStream stream = rs[2] != null ? (InputStream) rs[2] : null;
            Response response = NanoHTTPD.newChunkedResponse(
                    Response.Status.lookup(code),
                    mime,
                    stream
            );
            // 添加头部信息
            if (rs.length >= 4 && rs[3] instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, String> mapHeader = (Map<String, String>) rs[3];
                if(!mapHeader.isEmpty()){
                    for (String key : mapHeader.keySet()) {
                        response.addHeader(key, mapHeader.get(key));
                    }
                }
            }
            return response;
        } catch (Throwable th) {
            LOG.e("echo-proxy error: " + th.getMessage());
            return NanoHTTPD.newFixedLengthResponse(Response.Status.INTERNAL_ERROR, NanoHTTPD.MIME_PLAINTEXT, "500");
        }
    }

    public static Response buildHlsResponse(Object[] rs) {
        if (rs == null || rs.length < 3) {
            return NanoHTTPD.newFixedLengthResponse(Response.Status.INTERNAL_ERROR, NanoHTTPD.MIME_PLAINTEXT, "500");
        }
        int code = (int) rs[0];
        String mime = (String) rs[1];
        InputStream stream = rs[2] != null ? (InputStream) rs[2] : new ByteArrayInputStream(new byte[0]);
        Response.Status status = Response.Status.lookup(code);
        long contentLength = (rs.length >= 4 && rs[3] instanceof Number) ? ((Number) rs[3]).longValue() : -1L;
        if (contentLength >= 0) {
            return NanoHTTPD.newFixedLengthResponse(status, mime, stream, contentLength);
        }
        return NanoHTTPD.newChunkedResponse(status, mime, stream);
    }

    public static boolean isPathWithinBase(File baseDir, File targetFile) {
        if (baseDir == null || targetFile == null) {
            return false;
        }
        try {
            String basePath = baseDir.getCanonicalPath();
            String targetPath = targetFile.getCanonicalPath();
            return targetPath.equals(basePath) || targetPath.startsWith(basePath + File.separator);
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public Response serve(IHTTPSession session) {
        EventBus.getDefault().post(new ServerEvent(ServerEvent.SERVER_CONNECTION));
        // G09: 严格来源校验（fail-closed）：remoteIp 为空或非回环/局域网地址一律拒绝
        String remoteIp = session.getRemoteIpAddress();
        if (remoteIp == null || remoteIp.trim().isEmpty() || !isLocalOrLanAddress(remoteIp)) {
            LOG.i("echo-remote-server-denied ip:" + remoteIp);
            return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.FORBIDDEN, NanoHTTPD.MIME_PLAINTEXT, "Access denied");
        }
        if (!session.getUri().isEmpty()) {
            String fileName = session.getUri().trim();
            if (fileName.indexOf('?') >= 0) {
                fileName = fileName.substring(0, fileName.indexOf('?'));
            }
            // 内部代理端点仅允许本机回环访问，阻断局域网开放 SSRF 代理
            if (isLoopbackOnlyPath(fileName) && !isLoopbackAddress(remoteIp)) {
                LOG.i("echo-remote-server-loopback-only path:" + fileName + " ip:" + remoteIp);
                return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.FORBIDDEN, NanoHTTPD.MIME_PLAINTEXT, "Loopback only");
            }
            // 可选局域网配对码保护（默认关闭兼容旧推送流程；开启后非回环敏感接口需携带 6 位 PIN）
            if (!isLoopbackAddress(remoteIp)
                    && isPairingRequiredPath(fileName)
                    && Hawk.get(HawkConfig.REMOTE_PAIRING_ENABLED, false)) {
                Map<String, String> parms = session.getParms();
                Map<String, String> hdrs = session.getHeaders();
                String queryToken = parms != null ? parms.get("token") : null;
                String headerToken = hdrs != null ? hdrs.get("x-ponyo-token") : null;
                if (!verifyPairingToken(pairingPin, queryToken, headerToken)) {
                    return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.UNAUTHORIZED, NanoHTTPD.MIME_PLAINTEXT, "Pairing token required");
                }
            }
            if (session.getMethod() == Method.GET) {
                if (isProxyRequest(fileName, session.getParms())) {
                    if (!isLoopbackAddress(remoteIp)) {
                        return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.FORBIDDEN, NanoHTTPD.MIME_PLAINTEXT, "Loopback only");
                    }
                    return handleProxy(session);
                }
                for (RequestProcess process : getRequestList) {
                    if (process.isRequest(session, fileName)) {
                        return process.doResponse(session, fileName, session.getParms(), null);
                    }
                }
                if (fileName.startsWith("/file/")) {
                    try {
                        String f = fileName.substring(6);
                        String root = Environment.getExternalStorageDirectory().getAbsolutePath();
                        // G10: 规范化路径校验，允许外部存储根目录本身，同时防止 ../ 或同前缀目录越界
                        File baseDir = new File(root).getCanonicalFile();
                        File localFile = new File(baseDir, f).getCanonicalFile();
                        if (!isPathWithinBase(baseDir, localFile)) {
                            return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.FORBIDDEN, NanoHTTPD.MIME_PLAINTEXT, "Access denied");
                        }
                        if (localFile.exists()) {
                            if (localFile.isFile()) {
                                return NanoHTTPD.newChunkedResponse(NanoHTTPD.Response.Status.OK, "application/octet-stream", new FileInputStream(localFile));
                            } else {
                                return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, NanoHTTPD.MIME_PLAINTEXT, fileList(root, f));
                            }
                        } else {
                            return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.INTERNAL_ERROR, NanoHTTPD.MIME_PLAINTEXT, "File " + localFile.getAbsolutePath() + " not found!");
                        }
                    } catch (Throwable th) {
                        return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.INTERNAL_ERROR, NanoHTTPD.MIME_PLAINTEXT, th.getMessage());
                    }
                } else if (fileName.equals("/dns-query")) {
                    String name = session.getParms().get("name");
                    byte[] rs = null;
                    try {
                        rs = OkGoHelper.dnsOverHttps.lookupHttpsForwardSync(name);
                    } catch (Throwable th) {
                        rs = new byte[0];
                    }
                    return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "application/dns-message", new ByteArrayInputStream(rs), rs.length);
                } else if (fileName.startsWith("/push/")) {
                    String url = fileName.substring(6);
                    if (url.startsWith("b64:")) {
                        try {
                            url = new String(Base64.decode(url.substring(4), Base64.DEFAULT | Base64.URL_SAFE | Base64.NO_WRAP), "UTF-8");
                        } catch (UnsupportedEncodingException e) {
                            e.printStackTrace();
                        }
                    } else {
                        url = URLDecoder.decode(url);
                    }
                    PushReceiver.send(mContext, url);
                    return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, NanoHTTPD.MIME_PLAINTEXT, "ok");    
                } else if (fileName.equals("/api/backup/export")) {
                    try {
                        org.json.JSONObject out = new org.json.JSONObject();
                        out.put("version", 2);
                        org.json.JSONArray collects = new org.json.JSONArray();
                        java.util.List<com.github.tvbox.osc.cache.VodCollect> cList = com.github.tvbox.osc.cache.RoomDataManger.getAllVodCollect();
                        if (cList != null) {
                            for (com.github.tvbox.osc.cache.VodCollect c : cList) {
                                if (c == null) continue;
                                org.json.JSONObject item = new org.json.JSONObject();
                                item.put("sourceKey", c.sourceKey == null ? "" : c.sourceKey);
                                item.put("vodId", c.vodId == null ? "" : c.vodId);
                                item.put("name", c.name == null ? "" : c.name);
                                item.put("pic", c.pic == null ? "" : c.pic);
                                collects.put(item);
                            }
                        }
                        org.json.JSONArray histories = new org.json.JSONArray();
                        java.util.List<VodInfo> hList = com.github.tvbox.osc.cache.RoomDataManger.getAllVodRecord(100);
                        if (hList != null) {
                            for (VodInfo h : hList) {
                                if (h == null) continue;
                                org.json.JSONObject item = new org.json.JSONObject();
                                item.put("sourceKey", h.sourceKey == null ? "" : h.sourceKey);
                                item.put("id", h.id == null ? "" : h.id);
                                item.put("name", h.name == null ? "" : h.name);
                                item.put("pic", h.pic == null ? "" : h.pic);
                                item.put("playNote", h.playNote == null ? "" : h.playNote);
                                item.put("playFlag", h.playFlag == null ? "" : h.playFlag);
                                item.put("playIndex", Math.max(0, h.playIndex));
                                item.put("reverseSort", h.reverseSort);
                                histories.put(item);
                            }
                        }
                        org.json.JSONObject prefs = new org.json.JSONObject();
                        prefs.put("reduce_motion", Boolean.TRUE.equals(Hawk.get(HawkConfig.REDUCE_MOTION, false)));
                        prefs.put("auto_switch_line", Boolean.TRUE.equals(Hawk.get(HawkConfig.AUTO_SWITCH_LINE, false)));
                        prefs.put("show_preview", Boolean.TRUE.equals(Hawk.get(HawkConfig.SHOW_PREVIEW, true)));
                        prefs.put("fast_search_mode", Boolean.TRUE.equals(Hawk.get(HawkConfig.FAST_SEARCH_MODE, false)));
                        prefs.put("home_rec", Hawk.get(HawkConfig.HOME_REC, HawkConfig.DEFAULT_HOME_REC));
                        out.put("collects", collects);
                        out.put("histories", histories);
                        out.put("preferences", prefs);
                        return NanoHTTPD.newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", out.toString());
                    } catch (Throwable th) {
                        return NanoHTTPD.newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json; charset=utf-8", "{\"error\":\"export failed\"}");
                    }
                } else if (fileName.equals("/api/diag/crash")) {
                    String crashJson = com.github.tvbox.osc.util.CrashLogHandler.readRecentCrashesJson(mContext);
                    return NanoHTTPD.newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", crashJson);
                } else if (fileName.equals("/action")) {
                    return handleAction(session.getParms());
                } else if (fileName.equals("/hls")) {
                    Object[] rs = com.github.tvbox.osc.util.HlsCacheProxy.serve(session.getParms());
                    return buildHlsResponse(rs);
                }  else if (fileName.startsWith("/proxyM3u8")) {
//                    com.github.tvbox.osc.util.LOG.i("echo-proxyM3u8 length:" + (m3u8Content == null ? 0 : m3u8Content.length()));
                    return NanoHTTPD.newFixedLengthResponse(Response.Status.OK, "application/vnd.apple.mpegurl", m3u8Content == null ? "" : m3u8Content);
                }
                 else if (fileName.startsWith("/dash/")) {
                    String dashData = App.getInstance().getDashData();
                    try {
                        String data = new String(Base64.decode(dashData, Base64.DEFAULT | Base64.NO_WRAP), "UTF-8");
                        return NanoHTTPD.newFixedLengthResponse(
                                Response.Status.OK,
                                "application/dash+xml",
                                data
                        );
                    } catch (Throwable th) {
                        return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.INTERNAL_ERROR, NanoHTTPD.MIME_PLAINTEXT, dashData);
                    }
                }
            } else if (session.getMethod() == Method.POST) {
                Map<String, String> files = new HashMap<String, String>();
                try {
                    if (session.getHeaders().containsKey("content-type")) {
                        String hd = session.getHeaders().get("content-type");
                        if (hd != null) {
                            // cuke: 修正中文乱码问题
                            if (hd.toLowerCase().contains("multipart/form-data") && !hd.toLowerCase().contains("charset=")) {
                                Matcher matcher = getPattern("[ |\t]*(boundary[ |\t]*=[ |\t]*['|\"]?[^\"^'^;^,]*['|\"]?)", Pattern.CASE_INSENSITIVE).matcher(hd);
                                String boundary = matcher.find() ? matcher.group(1) : null;
                                if (boundary != null) {
                                    session.getHeaders().put("content-type", "multipart/form-data; charset=utf-8; " + boundary);
                                }
                            }
                        }
                    }
                    session.parseBody(files);
                } catch (IOException IOExc) {
                    return createPlainTextResponse(NanoHTTPD.Response.Status.INTERNAL_ERROR, "SERVER INTERNAL ERROR: IOException: " + IOExc.getMessage());
                } catch (NanoHTTPD.ResponseException rex) {
                    return createPlainTextResponse(rex.getStatus(), rex.getMessage());
                }
                for (RequestProcess process : postRequestList) {
                    if (process.isRequest(session, fileName)) {
                        return process.doResponse(session, fileName, session.getParms(), files);
                    }
                }
                try {
                    Map<String, String> params = session.getParms();
                    if (fileName.equals("/api/backup/import")) {
                        String body = files.get("postData");
                        if (body == null || body.length() > 2 * 1024 * 1024) {
                            return NanoHTTPD.newFixedLengthResponse(Response.Status.BAD_REQUEST, "application/json; charset=utf-8", "{\"error\":\"invalid or oversized body\"}");
                        }
                        org.json.JSONObject doc = new org.json.JSONObject(body);
                        org.json.JSONArray collects = doc.optJSONArray("collects");
                        int importedCollects = 0;
                        if (collects != null) {
                            for (int i = 0; i < collects.length(); i++) {
                                org.json.JSONObject item = collects.optJSONObject(i);
                                if (item == null) continue;
                                String sourceKey = item.optString("sourceKey", "").trim();
                                String vodId = item.optString("vodId", "").trim();
                                String name = item.optString("name", "").trim();
                                if (sourceKey.isEmpty() || vodId.isEmpty() || name.isEmpty()) continue;
                                VodInfo info = new VodInfo();
                                info.sourceKey = sourceKey;
                                info.id = vodId;
                                info.name = name;
                                info.pic = item.optString("pic", "");
                                com.github.tvbox.osc.cache.RoomDataManger.insertVodCollect(sourceKey, info);
                                importedCollects++;
                            }
                            if (importedCollects > 0) {
                                EventBus.getDefault().post(new RefreshEvent(RefreshEvent.TYPE_COLLECT_REFRESH));
                            }
                        }
                        org.json.JSONArray histories = doc.optJSONArray("histories");
                        int importedHistories = 0;
                        if (histories != null) {
                            int maxHistories = Math.min(histories.length(), 200);
                            for (int i = 0; i < maxHistories; i++) {
                                org.json.JSONObject item = histories.optJSONObject(i);
                                if (item == null) continue;
                                String sourceKey = item.optString("sourceKey", "").trim();
                                String vodId = item.optString("id", "").trim();
                                String name = item.optString("name", "").trim();
                                if (sourceKey.isEmpty() || vodId.isEmpty() || name.isEmpty()) continue;
                                VodInfo info = new VodInfo();
                                info.sourceKey = sourceKey;
                                info.id = vodId;
                                info.name = name;
                                info.pic = item.optString("pic", "");
                                info.playNote = item.optString("playNote", "");
                                String playFlag = item.optString("playFlag", "");
                                if (!playFlag.isEmpty()) {
                                    info.playFlag = playFlag;
                                }
                                info.playIndex = Math.max(0, item.optInt("playIndex", 0));
                                info.reverseSort = item.optBoolean("reverseSort", false);
                                com.github.tvbox.osc.cache.RoomDataManger.insertVodRecord(sourceKey, info);
                                importedHistories++;
                            }
                            if (importedHistories > 0) {
                                EventBus.getDefault().post(new RefreshEvent(RefreshEvent.TYPE_HISTORY_REFRESH));
                            }
                        }
                        org.json.JSONObject prefs = doc.optJSONObject("preferences");
                        int importedPrefs = 0;
                        if (prefs != null) {
                            if (prefs.has("reduce_motion") && prefs.opt("reduce_motion") instanceof Boolean) {
                                Hawk.put(HawkConfig.REDUCE_MOTION, prefs.optBoolean("reduce_motion"));
                                importedPrefs++;
                            }
                            if (prefs.has("auto_switch_line") && prefs.opt("auto_switch_line") instanceof Boolean) {
                                Hawk.put(HawkConfig.AUTO_SWITCH_LINE, prefs.optBoolean("auto_switch_line"));
                                importedPrefs++;
                            }
                            if (prefs.has("show_preview") && prefs.opt("show_preview") instanceof Boolean) {
                                Hawk.put(HawkConfig.SHOW_PREVIEW, prefs.optBoolean("show_preview"));
                                importedPrefs++;
                            }
                            if (prefs.has("fast_search_mode") && prefs.opt("fast_search_mode") instanceof Boolean) {
                                Hawk.put(HawkConfig.FAST_SEARCH_MODE, prefs.optBoolean("fast_search_mode"));
                                importedPrefs++;
                            }
                            if (prefs.has("home_rec") && prefs.opt("home_rec") instanceof Number) {
                                int homeRec = prefs.optInt("home_rec", -1);
                                if (homeRec >= 0 && homeRec <= 2) {
                                    Hawk.put(HawkConfig.HOME_REC, homeRec);
                                    importedPrefs++;
                                }
                            }
                        }
                        String respJson = "{\"imported_collects\":" + importedCollects
                                + ",\"imported_histories\":" + importedHistories
                                + ",\"imported_prefs\":" + importedPrefs + "}";
                        return NanoHTTPD.newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", respJson);
                    }
                    if (fileName.equals("/upload")) {
                        String path = params.get("path");
                        String root = Environment.getExternalStorageDirectory().getAbsolutePath();
                        // G10: 规范化路径校验
                        File baseDir = new File(root).getCanonicalFile();
                        File targetDir = new File(baseDir, path == null ? "" : path).getCanonicalFile();
                        if (!targetDir.getAbsolutePath().startsWith(baseDir.getAbsolutePath() + File.separator)
                                && !targetDir.getAbsolutePath().equals(baseDir.getAbsolutePath())) {
                            return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.FORBIDDEN, NanoHTTPD.MIME_PLAINTEXT, "Access denied");
                        }
                        for (String k : files.keySet()) {
                            if (k.startsWith("files-")) {
                                String fn = params.get(k);
                                String tmpFile = files.get(k);
                                File tmp = new File(tmpFile);
                                File file = new File(targetDir, fn).getCanonicalFile();
                                if (!file.getAbsolutePath().startsWith(baseDir.getAbsolutePath() + File.separator)) {
                                    continue;
                                }
                                if (file.exists())
                                    file.delete();
                                if (tmp.exists()) {
                                    if (fn.toLowerCase().endsWith(".zip")) {
                                        unzip(tmp, targetDir.getAbsolutePath());
                                    } else {
                                        FileUtils.copyFile(tmp, file);
                                    }
                                }
                                if (tmp.exists())
                                    tmp.delete();
                            }
                        }
                        return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, NanoHTTPD.MIME_PLAINTEXT, "OK");
                    } else if (fileName.equals("/newFolder")) {
                        String path = params.get("path");
                        String name = params.get("name");
                        String root = Environment.getExternalStorageDirectory().getAbsolutePath();
                        // G10: 规范化路径校验
                        File baseDir = new File(root).getCanonicalFile();
                        File file = new File(baseDir, (path == null ? "" : path) + "/" + name).getCanonicalFile();
                        if (!file.getAbsolutePath().startsWith(baseDir.getAbsolutePath() + File.separator)) {
                            return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.FORBIDDEN, NanoHTTPD.MIME_PLAINTEXT, "Access denied");
                        }
                        if (!file.exists()) {
                            file.mkdirs();
                            File flag = new File(file, ".tvbox_folder");
                            if (!flag.exists())
                                flag.createNewFile();
                        }
                        return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, NanoHTTPD.MIME_PLAINTEXT, "OK");
                    } else if (fileName.equals("/delFolder")) {
                        String path = params.get("path");
                        String root = Environment.getExternalStorageDirectory().getAbsolutePath();
                        // G10: 规范化路径校验
                        File baseDir = new File(root).getCanonicalFile();
                        File file = new File(baseDir, path == null ? "" : path).getCanonicalFile();
                        if (!file.getAbsolutePath().startsWith(baseDir.getAbsolutePath() + File.separator)) {
                            return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.FORBIDDEN, NanoHTTPD.MIME_PLAINTEXT, "Access denied");
                        }
                        if (file.exists()) {
                            FileUtils.recursiveDelete(file);
                        }
                        return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, NanoHTTPD.MIME_PLAINTEXT, "OK");
                    } else if (fileName.equals("/delFile")) {
                        String path = params.get("path");
                        String root = Environment.getExternalStorageDirectory().getAbsolutePath();
                        // G10: 规范化路径校验
                        File baseDir = new File(root).getCanonicalFile();
                        File file = new File(baseDir, path == null ? "" : path).getCanonicalFile();
                        if (!file.getAbsolutePath().startsWith(baseDir.getAbsolutePath() + File.separator)) {
                            return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.FORBIDDEN, NanoHTTPD.MIME_PLAINTEXT, "Access denied");
                        }
                        if (file.exists()) {
                            file.delete();
                        }
                        return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, NanoHTTPD.MIME_PLAINTEXT, "OK");
                    }
                } catch (Throwable th) {
                    return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, NanoHTTPD.MIME_PLAINTEXT, "OK");
                }
            }
        }
        //default page: index.html
        return getRequestList.get(0).doResponse(session, "", null, null);
    }

    private boolean isProxyRequest(String fileName, Map<String, String> params) {
        if (params == null) return false;
        if (!params.containsKey("do") && !params.containsKey("go")) return false;
        return fileName.equals("/proxy") || fileName.equals("/");
    }

    private Response handleProxy(IHTTPSession session) {
        Map<String, String> params = session.getParms();
        params.putAll(session.getHeaders());
        if (params.containsKey("do")) {
            boolean isDanmuProxy = "danmu".equals(params.get("do"));
            if (isDanmuProxy) normalizeDanmuParams(params);
            if (isDanmuProxy) LOG.i("echo-proxy-danmu params: " + params.toString());
            Object[] rs = ApiConfig.get().proxyLocal(params);
            return getProxy(rs);
        }
        if (params.containsKey("go")) {
            Object[] rs = Proxy.proxy(params);
            return getProxy(rs);
        }
        return getProxy(null);
    }

    private Response handleAction(Map<String, String> params) {
        if (params == null) return createPlainTextResponse(Response.Status.OK, "ok");
        String action = params.get("do");
        if ("refresh".equals(action)) {
            handleRefreshAction(params);
        }
        return createPlainTextResponse(Response.Status.OK, "ok");
    }

    private void handleRefreshAction(Map<String, String> params) {
        String type = params.get("type");
        if ("danmaku".equals(type)) {
            String path = params.get("path");
            EventBus.getDefault().post(new RefreshEvent(RefreshEvent.TYPE_DANMU_REFRESH, path == null ? "" : path));
        }
    }

    private void normalizeDanmuParams(Map<String, String> params) {
        try {
            VodInfo vodInfo = App.getInstance().getVodInfo();
            if (vodInfo == null) return;
            if (!TextUtils.isEmpty(vodInfo.name)) params.put("vodName", vodInfo.name);
            if (!isNumeric(params.get("vodIndex"))) {
                String episode = getCurrentEpisodeIndex(vodInfo);
                if (!TextUtils.isEmpty(episode)) params.put("vodIndex", episode);
            }
        } catch (Throwable th) {
            LOG.e("echo-proxy-danmu normalize error: " + th.getMessage());
        }
    }

    private String getCurrentEpisodeIndex(VodInfo vodInfo) {
        if (vodInfo.seriesMap != null && !TextUtils.isEmpty(vodInfo.playFlag)) {
            java.util.List<VodInfo.VodSeries> series = vodInfo.seriesMap.get(vodInfo.playFlag);
            if (series != null && vodInfo.playIndex >= 0 && vodInfo.playIndex < series.size()) {
                VodInfo.VodSeries current = series.get(vodInfo.playIndex);
                if (current != null && !TextUtils.isEmpty(current.name)) {
                    String number = extractNumber(current.name);
                    return TextUtils.isEmpty(number) ? current.name : number;
                }
            }
        }
        return String.valueOf(Math.max(0, vodInfo.playIndex) + 1);
    }

    private boolean isNumeric(String text) {
        return !TextUtils.isEmpty(text) && text.matches("\\d+");
    }

    private String extractNumber(String text) {
        if (TextUtils.isEmpty(text)) return "";
        Matcher matcher = getPattern("\\d+").matcher(text);
        return matcher.find() ? matcher.group() : "";
    }

    public void setDataReceiver(DataReceiver receiver) {
        mDataReceiver = receiver;
    }

    public DataReceiver getDataReceiver() {
        return mDataReceiver;
    }

    public boolean isStarting() {
        return isStarted;
    }

    public String getServerAddress() {
        String ipAddress = getLocalIPAddress(mContext);
        return "http://" + ipAddress + ":" + RemoteServer.serverPort + "/";
    }

    public String getLoadAddress() {
        return "http://127.0.0.1:" + RemoteServer.serverPort + "/";
    }

    public static Response createPlainTextResponse(Response.IStatus status, String text) {
        return newFixedLengthResponse(status, NanoHTTPD.MIME_PLAINTEXT, text);
    }

    public static Response createJSONResponse(Response.IStatus status, String text) {
        return newFixedLengthResponse(status, "application/json", text);
    }

    @SuppressLint("DefaultLocale")
    public static String getLocalIPAddress(Context context) {
        WifiManager wifiManager = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
        int ipAddress = 0;
        if (wifiManager != null && wifiManager.getConnectionInfo() != null) {
            ipAddress = wifiManager.getConnectionInfo().getIpAddress();
        }
        if (ipAddress != 0) {
            return String.format("%d.%d.%d.%d", (ipAddress & 0xff), (ipAddress >> 8 & 0xff), (ipAddress >> 16 & 0xff), (ipAddress >> 24 & 0xff));
        }
        String fallback = null;
        try {
            Enumeration<NetworkInterface> enumerationNi = NetworkInterface.getNetworkInterfaces();
            while (enumerationNi != null && enumerationNi.hasMoreElements()) {
                NetworkInterface networkInterface = enumerationNi.nextElement();
                if (networkInterface == null || !networkInterface.isUp() || networkInterface.isLoopback()) {
                    continue;
                }
                String interfaceName = networkInterface.getName() == null ? "" : networkInterface.getName().toLowerCase(Locale.US);
                boolean preferred = interfaceName.startsWith("eth")
                        || interfaceName.startsWith("enp")
                        || interfaceName.startsWith("wlan")
                        || interfaceName.startsWith("usb");
                Enumeration<InetAddress> enumIpAddr = networkInterface.getInetAddresses();
                while (enumIpAddr.hasMoreElements()) {
                    InetAddress inetAddress = enumIpAddr.nextElement();
                    if (!inetAddress.isLoopbackAddress() && inetAddress instanceof Inet4Address) {
                        String host = inetAddress.getHostAddress();
                        if (preferred && inetAddress.isSiteLocalAddress()) {
                            return host;
                        }
                        if (fallback == null || (inetAddress.isSiteLocalAddress() && preferred)) {
                            fallback = host;
                        }
                    }
                }
            }
        } catch (SocketException e) {
            e.printStackTrace();
        }
        return fallback != null ? fallback : "0.0.0.0";
    }

    String fileTime(long time, String fmt) {
        Calendar calendar = Calendar.getInstance();
        calendar.setTimeInMillis(time);
        Date date = calendar.getTime();
        SimpleDateFormat sdf = new SimpleDateFormat(fmt);
        return sdf.format(date);
    }

    String fileList(String root, String path) {
        File file = new File(root + "/" + path);
        File[] list = file.listFiles();
        JsonObject info = new JsonObject();
        info.addProperty("remote", getServerAddress().replace("http://", "clan://"));
        info.addProperty("del", 0);
        if (path.isEmpty()) {
            info.addProperty("parent", ".");
        } else {
            info.addProperty("parent", file.getParentFile().getAbsolutePath().replace(root + "/", "").replace(root, ""));
        }
        if (list == null || list.length == 0) {
            info.add("files", new JsonArray());
            return info.toString();
        }
        Arrays.sort(list, new Comparator<File>() {
            @Override
            public int compare(File o1, File o2) {
                if (o1.isDirectory() && o2.isFile()) return -1;
                return o1.isFile() && o2.isDirectory() ? 1 : o1.getName().compareTo(o2.getName());
            }
        });
        JsonArray result = new JsonArray();
        for (File f : list) {
            if (f.getName().startsWith(".")) {
                if (f.getName().equals(".tvbox_folder")) {
                    info.addProperty("del", 1);
                }
                continue;
            }
            JsonObject fileObj = new JsonObject();
            fileObj.addProperty("name", f.getName());
            fileObj.addProperty("path", f.getAbsolutePath().replace(root + "/", ""));
            fileObj.addProperty("time", fileTime(f.lastModified(), "yyyy/MM/dd aHH:mm:ss"));
            fileObj.addProperty("dir", f.isDirectory() ? 1 : 0);
            result.add(fileObj);
        }
        info.add("files", result);
        return info.toString();
    }

    void unzip(File zipFilePath, String destDirectory) throws Throwable {
        File destDir = new File(destDirectory).getCanonicalFile();
        if (!destDir.exists()) {
            destDir.mkdirs();
        }
        final int MAX_ENTRIES = 2000;
        final long MAX_TOTAL_BYTES = 256L * 1024L * 1024L;
        int entryCount = 0;
        long totalBytes = 0L;
        try (ZipFile zip = new ZipFile(zipFilePath)) {
            Enumeration<? extends ZipEntry> iter = zip.entries();
            while (iter.hasMoreElements()) {
                if (++entryCount > MAX_ENTRIES) {
                    throw new SecurityException("ZIP 条目过多");
                }
                ZipEntry entry = iter.nextElement();
                // G10: ZIP entry 规范化校验，防止 ../ 越出目标目录
                File outFile = new File(destDir, entry.getName()).getCanonicalFile();
                if (!outFile.getAbsolutePath().startsWith(destDir.getAbsolutePath() + File.separator)) {
                    throw new SecurityException("ZIP entry 越界: " + entry.getName());
                }
                if (!entry.isDirectory()) {
                    if (outFile.getParentFile() != null && !outFile.getParentFile().exists()) {
                        outFile.getParentFile().mkdirs();
                    }
                    try (InputStream is = zip.getInputStream(entry)) {
                        totalBytes += extractFile(is, outFile.getAbsolutePath(), MAX_TOTAL_BYTES - totalBytes);
                    }
                } else {
                    if (!outFile.exists())
                        outFile.mkdirs();
                    File flag = new File(outFile, ".tvbox_folder");
                    if (!flag.exists())
                        flag.createNewFile();
                }
            }
        }
    }

    long extractFile(InputStream inputStream, String destFilePath, long maxBytes) throws Throwable {
        File dst = new File(destFilePath);
        if (dst.exists())
            dst.delete();
        long written = 0L;
        try (BufferedOutputStream bos = new BufferedOutputStream(new FileOutputStream(destFilePath))) {
            byte[] bytesIn = new byte[4096];
            int len;
            while ((len = inputStream.read(bytesIn)) > 0) {
                written += len;
                if (written > maxBytes) {
                    throw new SecurityException("ZIP 解压体积超限");
                }
                bos.write(bytesIn, 0, len);
            }
        }
        return written;
    }

    public static boolean isLoopbackOnlyPath(String path) {
        if (path == null) return false;
        return "/hls".equals(path)
                || "/proxy".equals(path)
                || "/dns-query".equals(path)
                || "/cache".equals(path)
                || path.startsWith("/proxyM3u8")
                || path.startsWith("/dash/");
    }

    public static boolean isLoopbackAddress(String ip) {
        if (ip == null || ip.isEmpty()) return false;
        return "127.0.0.1".equals(ip)
                || "::1".equals(ip)
                || "0:0:0:0:0:0:0:1".equals(ip)
                || "localhost".equalsIgnoreCase(ip);
    }

    /**
     * G09: 判断是否为回环或局域网（RFC1918）地址。
     */
    public static boolean isLocalOrLanAddress(String ip) {
        if (ip == null || ip.isEmpty()) return false;
        String normalized = ip.trim().toLowerCase(Locale.US);
        if (normalized.startsWith("::ffff:")) {
            normalized = normalized.substring(7);
        }
        int zoneIdx = normalized.indexOf('%');
        if (zoneIdx > 0) {
            normalized = normalized.substring(0, zoneIdx);
        }
        if ("127.0.0.1".equals(normalized)
                || "::1".equals(normalized)
                || "0:0:0:0:0:0:0:1".equals(normalized)
                || "localhost".equals(normalized)) {
            return true;
        }
        // IPv6 link-local (fe80::/10) and unique-local (fc00::/7)
        if (normalized.startsWith("fe80:") || normalized.startsWith("fc") || normalized.startsWith("fd")) {
            return true;
        }
        // IPv4 RFC1918
        if (normalized.startsWith("10.") || normalized.startsWith("192.168.")) {
            return true;
        }
        if (normalized.startsWith("172.")) {
            try {
                int second = Integer.parseInt(normalized.split("\\.")[1]);
                if (second >= 16 && second <= 31) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

}
