package com.github.tvbox.osc.util;

import android.content.Context;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Comparator;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * 本地崩溃诊断记录器：保留最近 5 条脱敏 JSON 崩溃摘要，供局域网调试端导出。
 */
public final class CrashLogHandler implements Thread.UncaughtExceptionHandler {
    private static final String CRASH_DIR_NAME = "crash_logs";
    private static final int MAX_CRASH_FILES = 5;
    private static final int MAX_TRACE_CHARS = 16384;
    private static final AtomicBoolean INSTALLED = new AtomicBoolean(false);

    private static final Pattern QUERY_SECRET_PATTERN = Pattern.compile(
            "(?i)\\b(token|key|password|pwd|authorization)=([^&\\s\"']+)"
    );
    private static final Pattern HEADER_AUTH_PATTERN = Pattern.compile(
            "(?i)(authorization\\s*[:=]\\s*)(?:bearer\\s+)?([^\\r\\n\"',;]+)"
    );
    private static final Pattern HEADER_SECRET_PATTERN = Pattern.compile(
            "(?i)\\b((?:x-ponyo-token|token|password|pwd)\\s*[:=]\\s*)([^\\r\\n\"',;&\\s]+)"
    );

    private final File crashDir;
    private final Thread.UncaughtExceptionHandler previousHandler;

    private CrashLogHandler(File crashDir, Thread.UncaughtExceptionHandler previousHandler) {
        this.crashDir = crashDir;
        this.previousHandler = previousHandler;
    }

    public static void install(Context context) {
        if (context == null || !INSTALLED.compareAndSet(false, true)) {
            return;
        }
        try {
            File dir = new File(context.getApplicationContext().getFilesDir(), CRASH_DIR_NAME);
            Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler(new CrashLogHandler(dir, prev));
        } catch (Throwable ignored) {
            INSTALLED.set(false);
        }
    }

    @Override
    public void uncaughtException(Thread thread, Throwable throwable) {
        try {
            writeCrashFile(crashDir, System.currentTimeMillis(),
                    thread != null ? thread.getName() : "unknown", throwable);
        } catch (Throwable ignored) {
        }
        if (previousHandler != null) {
            previousHandler.uncaughtException(thread, throwable);
        }
    }

    public static String sanitizeText(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String sanitized = QUERY_SECRET_PATTERN.matcher(raw).replaceAll("$1=[REDACTED]");
        sanitized = HEADER_AUTH_PATTERN.matcher(sanitized).replaceAll("$1[REDACTED]");
        sanitized = HEADER_SECRET_PATTERN.matcher(sanitized).replaceAll("$1[REDACTED]");
        if (sanitized.length() > MAX_TRACE_CHARS) {
            sanitized = sanitized.substring(0, MAX_TRACE_CHARS) + "\n...[truncated]";
        }
        return sanitized;
    }

    public static String formatCrashEntryJson(long timestampMs, String threadName, Throwable throwable) {
        JsonObject entry = new JsonObject();
        entry.addProperty("timestamp_ms", timestampMs);
        entry.addProperty("thread", sanitizeText(threadName == null ? "unknown" : threadName));
        if (throwable != null) {
            entry.addProperty("exception", throwable.getClass().getName());
            entry.addProperty("message", sanitizeText(throwable.getMessage()));
            StringWriter sw = new StringWriter();
            PrintWriter pw = new PrintWriter(sw);
            throwable.printStackTrace(pw);
            pw.flush();
            entry.addProperty("stacktrace", sanitizeText(sw.toString()));
        } else {
            entry.addProperty("exception", "unknown");
            entry.addProperty("message", "");
            entry.addProperty("stacktrace", "");
        }
        return entry.toString();
    }

    public static String readRecentCrashesJson(Context context) {
        JsonObject root = new JsonObject();
        JsonArray list = new JsonArray();
        try {
            if (context != null) {
                File dir = new File(context.getApplicationContext().getFilesDir(), CRASH_DIR_NAME);
                File[] files = dir.listFiles();
                if (files != null && files.length > 0) {
                    Arrays.sort(files, new Comparator<File>() {
                        @Override
                        public int compare(File a, File b) {
                            return Long.compare(b.lastModified(), a.lastModified());
                        }
                    });
                    int added = 0;
                    for (File file : files) {
                        if (added >= MAX_CRASH_FILES) {
                            break;
                        }
                        if (file == null || !file.isFile() || !file.getName().endsWith(".json")) {
                            continue;
                        }
                        String content = readFileUtf8(file, MAX_TRACE_CHARS * 2);
                        if (content.isEmpty()) {
                            continue;
                        }
                        try {
                            JsonElement parsed = JsonParser.parseString(content);
                            if (parsed != null && parsed.isJsonObject()) {
                                list.add(parsed.getAsJsonObject());
                                added++;
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        root.addProperty("count", list.size());
        root.add("crashes", list);
        return root.toString();
    }

    private static void writeCrashFile(File dir, long timestampMs, String threadName, Throwable throwable) {
        if (dir == null) {
            return;
        }
        if (!dir.exists() && !dir.mkdirs()) {
            return;
        }
        File outFile = new File(dir, "crash-" + timestampMs + ".json");
        String payload = formatCrashEntryJson(timestampMs, threadName, throwable);
        try (FileOutputStream fos = new FileOutputStream(outFile)) {
            fos.write(payload.getBytes(StandardCharsets.UTF_8));
            fos.flush();
        } catch (Throwable ignored) {
        }
        pruneOldFiles(dir);
    }

    private static void pruneOldFiles(File dir) {
        File[] files = dir.listFiles();
        if (files == null || files.length <= MAX_CRASH_FILES) {
            return;
        }
        Arrays.sort(files, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return Long.compare(b.lastModified(), a.lastModified());
            }
        });
        for (int i = MAX_CRASH_FILES; i < files.length; i++) {
            try {
                files[i].delete();
            } catch (Throwable ignored) {
            }
        }
    }

    private static String readFileUtf8(File file, int maxBytes) {
        try (FileInputStream fis = new FileInputStream(file);
             ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int total = 0;
            int n;
            while ((n = fis.read(buf)) > 0) {
                int toWrite = Math.min(n, maxBytes - total);
                if (toWrite <= 0) {
                    break;
                }
                baos.write(buf, 0, toWrite);
                total += toWrite;
            }
            return new String(baos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            return "";
        }
    }
}
