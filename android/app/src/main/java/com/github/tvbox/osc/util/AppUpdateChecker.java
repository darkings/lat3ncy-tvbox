package com.github.tvbox.osc.util;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;

import androidx.core.content.FileProvider;

import com.github.tvbox.osc.ui.dialog.TipDialog;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * Android TV 客户端 OTA 版本检查与安装助手。
 * 主地址走自有 api.ponyo.fun（no-store），失败时回退至 jsDelivr CDN。
 */
public final class AppUpdateChecker {
    public static final String PRIMARY_VERSION_URL = "https://api.ponyo.fun/version.json";
    public static final String BACKUP_VERSION_URL = "https://cdn.jsdelivr.net/gh/darkings/lat3ncy-tvbox@main/subscription/version.json";
    private static final String UPDATE_APK_NAME = "ponyo_update.apk";

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final ExecutorService IO_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ponyo-ota-checker");
        t.setDaemon(true);
        return t;
    });

    private AppUpdateChecker() {
    }

    public static final class UpdateInfo {
        public final int versionCode;
        public final String versionName;
        public final String apkUrl;
        public final String sha256;
        public final String notes;
        public final boolean force;

        public UpdateInfo(int versionCode, String versionName, String apkUrl, String sha256, String notes, boolean force) {
            this.versionCode = versionCode;
            this.versionName = versionName == null ? "" : versionName;
            this.apkUrl = apkUrl == null ? "" : apkUrl;
            this.sha256 = sha256 == null ? "" : sha256;
            this.notes = notes == null ? "" : notes;
            this.force = force;
        }
    }

    public static UpdateInfo parseUpdateInfo(String json) {
        if (json == null || json.trim().isEmpty()) return null;
        try {
            JsonElement rootEl = JsonParser.parseString(json);
            if (rootEl == null || !rootEl.isJsonObject()) return null;
            JsonObject obj = rootEl.getAsJsonObject();
            int versionCode = readInt(obj, "version_code", 0);
            String versionName = readString(obj, "version_name");
            String apkUrl = readString(obj, "apk_url");
            String sha256 = readString(obj, "sha256").toLowerCase(Locale.ROOT);
            String notes = readString(obj, "notes");
            boolean force = readBoolean(obj, "force", false);
            if (versionCode <= 0 || apkUrl.isEmpty()) return null;
            String lowerUrl = apkUrl.toLowerCase(Locale.ROOT);
            if (!lowerUrl.startsWith("https://") && !lowerUrl.startsWith("http://")) return null;
            return new UpdateInfo(versionCode, versionName, apkUrl, sha256, notes, force);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static boolean hasNewerVersion(int currentVersionCode, UpdateInfo info) {
        return info != null && info.versionCode > currentVersionCode;
    }

    public static String sha256Hex(File file) {
        if (file == null || !file.exists()) return "";
        InputStream in = null;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            in = new FileInputStream(file);
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) {
                md.update(buf, 0, n);
            }
            byte[] digest = md.digest();
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format(Locale.ROOT, "%02x", b & 0xff));
            }
            return sb.toString();
        } catch (Throwable ignored) {
            return "";
        } finally {
            closeQuietly(in);
        }
    }

    public static void checkForUpdate(Activity activity) {
        if (isActivityUnavailable(activity)) return;
        ToastUtil.info(activity, "正在检查更新...");
        final int currentCode = DefaultConfig.getAppVersionCode(activity);
        final String currentName = DefaultConfig.getAppVersionName(activity);
        IO_EXECUTOR.execute(() -> {
            String body = fetchString(PRIMARY_VERSION_URL);
            if (TextUtils.isEmpty(body)) {
                body = fetchString(BACKUP_VERSION_URL);
            }
            final UpdateInfo info = parseUpdateInfo(body);
            final boolean fetchFailed = TextUtils.isEmpty(body) || info == null;
            MAIN_HANDLER.post(() -> {
                if (isActivityUnavailable(activity)) return;
                if (fetchFailed) {
                    ToastUtil.info(activity, "检查更新失败，请稍后重试");
                    return;
                }
                if (!hasNewerVersion(currentCode, info)) {
                    String suffix = TextUtils.isEmpty(currentName) ? "" : " (" + currentName + ")";
                    ToastUtil.info(activity, "当前已是最新版本" + suffix);
                    return;
                }
                showUpdateDialog(activity, currentName, info);
            });
        });
    }

    private static void showUpdateDialog(Activity activity, String currentName, UpdateInfo info) {
        StringBuilder msg = new StringBuilder();
        msg.append("发现新版本：").append(info.versionName.isEmpty() ? info.versionCode : info.versionName);
        if (!TextUtils.isEmpty(currentName)) {
            msg.append("\n当前版本：").append(currentName);
        }
        if (!TextUtils.isEmpty(info.notes)) {
            msg.append("\n\n").append(info.notes);
        }
        final TipDialog[] holder = new TipDialog[1];
        TipDialog dialog = new TipDialog(
                activity,
                msg.toString(),
                "立即更新",
                info.force ? "退出" : "稍后再说",
                new TipDialog.OnListener() {
                    @Override
                    public void left() {
                        if (holder[0] != null && holder[0].isShowing()) holder[0].dismiss();
                        downloadAndInstall(activity, info);
                    }

                    @Override
                    public void right() {
                        if (holder[0] != null && holder[0].isShowing()) holder[0].dismiss();
                        if (info.force && !isActivityUnavailable(activity)) {
                            activity.finish();
                        }
                    }

                    @Override
                    public void cancel() {
                        if (info.force && !isActivityUnavailable(activity)) {
                            activity.finish();
                        }
                    }
                }
        );
        dialog.setCancelable(!info.force);
        holder[0] = dialog;
        dialog.show();
    }

    private static void downloadAndInstall(Activity activity, UpdateInfo info) {
        ToastUtil.info(activity, "正在下载新版本安装包...");
        final File target = new File(activity.getCacheDir(), UPDATE_APK_NAME);
        IO_EXECUTOR.execute(() -> {
            File temp = new File(activity.getCacheDir(), UPDATE_APK_NAME + ".tmp");
            String error = "";
            Response resp = null;
            InputStream in = null;
            FileOutputStream out = null;
            try {
                if (temp.exists()) temp.delete();
                Request req = new Request.Builder().url(info.apkUrl).build();
                resp = httpClient().newCall(req).execute();
                if (!resp.isSuccessful() || resp.body() == null) {
                    error = "HTTP " + resp.code();
                } else {
                    in = resp.body().byteStream();
                    out = new FileOutputStream(temp);
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        out.write(buf, 0, n);
                    }
                    out.flush();
                    closeQuietly(out);
                    out = null;
                    if (!TextUtils.isEmpty(info.sha256)) {
                        String actual = sha256Hex(temp);
                        if (!info.sha256.equalsIgnoreCase(actual)) {
                            error = "安装包校验失败（SHA256不匹配）";
                        }
                    }
                    if (TextUtils.isEmpty(error)) {
                        if (target.exists()) target.delete();
                        if (!temp.renameTo(target)) {
                            FileUtils.copyFile(temp, target);
                            temp.delete();
                        }
                    }
                }
            } catch (Throwable th) {
                error = th.getMessage();
                if (TextUtils.isEmpty(error)) error = "下载异常";
            } finally {
                closeQuietly(in);
                closeQuietly(out);
                if (resp != null) closeQuietly(resp.body());
                if (!TextUtils.isEmpty(error) && temp.exists()) temp.delete();
            }
            final String finalError = error;
            MAIN_HANDLER.post(() -> {
                if (isActivityUnavailable(activity)) return;
                if (!TextUtils.isEmpty(finalError)) {
                    ToastUtil.info(activity, "更新失败：" + finalError);
                    return;
                }
                installApk(activity, target);
            });
        });
    }

    private static void installApk(Activity activity, File apkFile) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            Uri uri;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                uri = FileProvider.getUriForFile(activity, activity.getPackageName() + ".fileprovider", apkFile);
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } else {
                uri = Uri.fromFile(apkFile);
            }
            intent.setDataAndType(uri, "application/vnd.android.package-archive");
            activity.startActivity(intent);
        } catch (Throwable th) {
            ToastUtil.info(activity, "无法拉起安装器：" + th.getMessage());
        }
    }

    private static String fetchString(String url) {
        Response resp = null;
        try {
            Request req = new Request.Builder()
                    .url(url)
                    .header("Cache-Control", "no-cache")
                    .build();
            resp = httpClient().newCall(req).execute();
            if (!resp.isSuccessful() || resp.body() == null) return "";
            return resp.body().string();
        } catch (Throwable ignored) {
            return "";
        } finally {
            if (resp != null) closeQuietly(resp.body());
        }
    }

    private static OkHttpClient httpClient() {
        OkHttpClient client = OkGoHelper.getDefaultClient();
        if (client == null) client = com.github.catvod.net.OkHttp.client();
        return client;
    }

    private static String readString(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return "";
        try {
            return obj.get(key).getAsString().trim();
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static int readInt(JsonObject obj, String key, int def) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return def;
        try {
            return obj.get(key).getAsInt();
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static boolean readBoolean(JsonObject obj, String key, boolean def) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return def;
        try {
            return obj.get(key).getAsBoolean();
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static boolean isActivityUnavailable(Activity activity) {
        return activity == null
                || activity.isFinishing()
                || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && activity.isDestroyed());
    }

    private static void closeQuietly(java.io.Closeable c) {
        try {
            if (c != null) c.close();
        } catch (Throwable ignored) {
        }
    }
}
