package com.github.catvod.crawler;


import android.util.Log;

import com.github.tvbox.osc.base.App;

import com.github.tvbox.osc.util.FileUtils;
import com.github.tvbox.osc.util.LOG;
import com.github.tvbox.osc.util.MD5;

import com.github.catvod.crawler.js.JsSpider;
import com.lzy.okgo.OkGo;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import dalvik.system.DexClassLoader;
import okhttp3.Response;

public class JsLoader {
    private static final ConcurrentHashMap<String, Spider> spiders = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Class<?>> classes = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Object> keyLocks = new ConcurrentHashMap<>();
    //当前的Js爬虫key
    private volatile String recentKey = "";

    private Object lockForKey(String key) {
        String safeKey = key == null ? "" : key;
        Object existing = keyLocks.get(safeKey);
        if (existing != null) return existing;
        Object created = new Object();
        Object prev = keyLocks.putIfAbsent(safeKey, created);
        return prev != null ? prev : created;
    }

    public static void destroy() {
        for (Spider spider : spiders.values()){
            spider.cancelByTag();
            spider.destroy();
        }
    }

    public synchronized void clear() {
        for (Spider spider : spiders.values()) {
            spider.cancelByTag();
            spider.destroy();
        }
        spiders.clear();
        classes.clear();
        keyLocks.clear();
        recentKey = "";
    }

    public static void stopAll() {
        for (Spider spider : spiders.values()){
            spider.cancelByTag();
        }
    }

    private boolean loadClassLoader(String jar, String key) {
        boolean success = false;
        Class<?> classInit = null;
        try {
            File cacheDir = new File(App.getInstance().getCacheDir().getAbsolutePath() + "/catvod_jsapi");
            if (!cacheDir.exists())
                cacheDir.mkdirs();
            DexClassLoader classLoader = new DexClassLoader(jar, cacheDir.getAbsolutePath(), null, App.getInstance().getClassLoader());
            int count = 0;
            do {
                try {
                    try {
                        classInit = classLoader.loadClass("com.github.catvod.js.Function");
                        classInit.getDeclaredConstructor(com.whl.quickjs.wrapper.QuickJSContext.class);
                        Log.i("JSLoader", "echo-load_com.github.catvod.js.Function");
                    } catch (Throwable ignored) {
                        classInit = classLoader.loadClass("com.github.catvod.js.Method");
                        classInit.getDeclaredConstructor(com.whl.quickjs.wrapper.QuickJSContext.class);
                        Log.i("JSLoader", "echo-load_com.github.catvod.js.Method");
                    }
                    if (classInit != null) {
                        Log.i("JSLoader", "echo-自定义jsapi代码加载成功!");
                        success = true;
                        break;
                    }
                    Thread.sleep(200);
                } catch (Throwable th) {
                    th.printStackTrace();
                }
                count++;
            } while (count < 5);

            if (success) {
                classes.put(key, classInit);
            }
        } catch (Throwable th) {
            th.printStackTrace();
        }
        return success;
    }

    private Class<?> loadJarInternal(String jar, String md5, String key) {
        Class<?> cachedClass = classes.get(key);
        if (cachedClass != null){
            Log.i("JSLoader", "echo-loadJarInternal cached");
            return cachedClass;
        }
        synchronized (lockForKey("jar:" + key)) {
            cachedClass = classes.get(key);
            if (cachedClass != null){
                Log.i("JSLoader", "echo-loadJarInternal cached");
                return cachedClass;
            }
            return loadJarInternalLocked(jar, md5, key);
        }
    }

    private Class<?> loadJarInternalLocked(String jar, String md5, String key) {
        File cache = new File(App.getInstance().getFilesDir().getAbsolutePath() + "/csp/" + key + ".jar");
        if (!md5.isEmpty()) {
            if (cache.exists() && MD5.getFileMd5(cache).equalsIgnoreCase(md5)) {
                loadClassLoader(cache.getAbsolutePath(), key);
                return classes.get(key);
            }
        }else {
            if (cache.exists() && !FileUtils.isWeekAgo(cache)) {
                if(loadClassLoader(cache.getAbsolutePath(), key)){
                    return classes.get(key);
                }
            }
        }
        try (Response response = OkGo.<File>get(jar).execute()) {
            if (response.body() == null) return null;
            if (cache.getParentFile() != null && !cache.getParentFile().exists()) {
                cache.getParentFile().mkdirs();
            }
            if (cache.exists()) {
                try { cache.setWritable(true); } catch (Throwable ignored) {}
                cache.delete();
            }
            try (InputStream is = response.body().byteStream();
                 OutputStream os = new FileOutputStream(cache)) {
                byte[] buffer = new byte[4096];
                int length;
                while ((length = is.read(buffer)) > 0) {
                    os.write(buffer, 0, length);
                }
            }
            if (!md5.isEmpty() && !MD5.getFileMd5(cache).equalsIgnoreCase(md5)) {
                cache.delete();
                return null;
            }
            try { cache.setReadOnly(); } catch (Throwable ignored) {}
            loadClassLoader(cache.getAbsolutePath(), key);
            return classes.get(key);
        } catch (Throwable e) {
            e.printStackTrace();
        }
        return null;
    }

    public Spider getSpider(String key, String api, String ext, String jar) {
        String safeKey = key == null ? "" : key;
        String safeApi = api == null ? "" : api;
        String safeExt = ext == null ? "" : ext;
        String safeJar = jar == null ? "" : jar;
        recentKey = safeKey;
        Spider cached = spiders.get(safeKey);
        if (cached != null) {
            Log.i("JSLoader", "echo-getSpider cached " + safeKey);
            return cached;
        }
        synchronized (lockForKey(safeKey)) {
            cached = spiders.get(safeKey);
            if (cached != null) {
                Log.i("JSLoader", "echo-getSpider cached " + safeKey);
                return cached;
            }
            Class<?> classLoader = null;
            if (!safeJar.isEmpty()) {
                String[] urls = safeJar.split(";md5;");
                String jarUrl = urls[0];
                String jarKey = MD5.string2MD5(jarUrl);
                String jarMd5 = urls.length > 1 ? urls[1].trim() : "";
                classLoader = loadJarInternal(jarUrl, jarMd5, jarKey);
            }
            try {
                Log.i("JSLoader", "echo-getSpider load");
                Spider sp = new JsSpider(safeKey, safeApi, classLoader);
                sp.siteKey = safeKey;
                sp.init(App.getInstance(), safeExt);
                spiders.put(safeKey, sp);
                return sp;
            } catch (Throwable th) {
                LOG.i("echo-getSpider-error " + th.getMessage());
            }
            return new SpiderNull();
        }
    }

    public Object[] proxyInvoke(Map<String, String> params) {
        try {
            Spider proxyFun = spiders.get(recentKey);
            if (proxyFun != null) {
                return proxyFun.proxyLocal(params);
            }
        } catch (Throwable th) {
        }
        return null;
    }
}
