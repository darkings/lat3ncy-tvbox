package com.github.tvbox.osc.cache;

import android.util.LruCache;

import com.github.tvbox.osc.data.AppDataManager;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 类描述: 内存 LruCache + 单线程后台 Room 读写，避免主线程查询数据库。
 *
 * @author pj567
 * @since 2020/5/15
 */
public class CacheManager {
    private static final int MEM_CACHE_SIZE = 256;
    private static final long READ_TIMEOUT_MS = 1500L;
    private static final Object MISS_SENTINEL = new Object();
    private static final LruCache<String, Object> memCache = new LruCache<>(MEM_CACHE_SIZE);
    private static final ConcurrentHashMap<String, AtomicLong> keyVersions = new ConcurrentHashMap<>();
    private static volatile Thread ioThread;
    private static final ExecutorService ioExecutor = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "ponyo-cache-db");
            t.setDaemon(true);
            ioThread = t;
            return t;
        }
    });

    private static AtomicLong versionFor(String key) {
        AtomicLong v = keyVersions.get(key);
        if (v == null) {
            AtomicLong created = new AtomicLong(0L);
            AtomicLong existing = keyVersions.putIfAbsent(key, created);
            v = existing != null ? existing : created;
        }
        return v;
    }

    //反序列,把二进制数据转换成java object对象
    private static Object toObject(byte[] data) {
        ByteArrayInputStream bais = null;
        ObjectInputStream ois = null;
        try {
            bais = new ByteArrayInputStream(data);
            ois = new ObjectInputStream(bais);
            return ois.readObject();
        } catch (Exception e) {
            e.printStackTrace();
        } finally {
            try {
                if (bais != null) {
                    bais.close();
                }
                if (ois != null) {
                    ois.close();
                }
            } catch (Exception ignore) {
                ignore.printStackTrace();
            }
        }
        return null;
    }

    //序列化存储数据需要转换成二进制
    private static <T> byte[] toByteArray(T body) {
        ByteArrayOutputStream baos = null;
        ObjectOutputStream oos = null;
        try {
            baos = new ByteArrayOutputStream();
            oos = new ObjectOutputStream(baos);
            oos.writeObject(body);
            oos.flush();
            return baos.toByteArray();
        } catch (Exception e) {
            e.printStackTrace();
        } finally {
            try {
                if (baos != null) {
                    baos.close();
                }
                if (oos != null) {
                    oos.close();
                }
            } catch (Exception e) {
                e.printStackTrace();
            }
        }
        return new byte[0];
    }

    private static Object loadFromDb(String key) {
        try {
            Cache cache = AppDataManager.get().getCacheDao().getCache(key);
            if (cache != null && cache.data != null) {
                return toObject(cache.data);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    public static <T> void delete(final String key, final T body) {
        if (key == null) {
            return;
        }
        versionFor(key).incrementAndGet();
        memCache.put(key, MISS_SENTINEL);
        final byte[] serialized = toByteArray(body);
        ioExecutor.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    Cache cache = new Cache();
                    cache.key = key;
                    cache.data = serialized;
                    AppDataManager.get().getCacheDao().delete(cache);
                } catch (Throwable ignored) {
                }
            }
        });
    }

    public static <T> void save(final String key, final T body) {
        if (key == null) {
            return;
        }
        versionFor(key).incrementAndGet();
        memCache.put(key, body != null ? body : MISS_SENTINEL);
        // 在调用线程同步完成序列化，避免异步序列化可变对象产生竞态或 0 字节 BLOB
        final byte[] serialized = toByteArray(body);
        ioExecutor.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    Cache cache = new Cache();
                    cache.key = key;
                    cache.data = serialized;
                    AppDataManager.get().getCacheDao().save(cache);
                } catch (Throwable ignored) {
                }
            }
        });
    }

    public static Object getCache(final String key) {
        if (key == null) {
            return null;
        }
        Object cached = memCache.get(key);
        if (cached != null) {
            return cached == MISS_SENTINEL ? null : cached;
        }
        final long readVersion = versionFor(key).get();
        Object value;
        if (Thread.currentThread() == ioThread) {
            value = loadFromDb(key);
        } else {
            try {
                Future<Object> future = ioExecutor.submit(new Callable<Object>() {
                    @Override
                    public Object call() {
                        return loadFromDb(key);
                    }
                });
                value = future.get(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (Throwable ignored) {
                return null;
            }
        }
        // 若期间发生过 save/delete，丢弃旧读结果，防止覆盖新缓存
        if (versionFor(key).get() == readVersion) {
            memCache.put(key, value != null ? value : MISS_SENTINEL);
        }
        return value;
    }
}
