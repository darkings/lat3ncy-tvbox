package com.github.tvbox.osc.util;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.TransitionDrawable;
import android.text.TextUtils;
import android.util.LruCache;
import android.view.View;
import android.widget.ImageView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.bumptech.glide.Glide;
import com.bumptech.glide.load.model.GlideUrl;
import com.bumptech.glide.load.model.LazyHeaders;
import com.bumptech.glide.request.target.CustomTarget;
import com.bumptech.glide.request.transition.Transition;

import java.util.Map;

/**
 * Pure-Java offscreen blurred backdrop & cinema radial aura extractor.
 * Works down to API 19 (including 32-bit Android 11 TV) with zero extra Gradle deps
 * and never uses live RenderEffect blur over video layers.
 */
public final class AmbientBackdropHelper {
    public static final int DEFAULT_AURA_RGB = 0x56322E; // muted Ponyo coral obsidian fallback
    private static final int BLUR_RADIUS = 10;
    private static final int SAMPLE_W = 72;
    private static final int SAMPLE_H = 108;

    private static final class CachedAmbient {
        final Bitmap blurred;
        final int auraRgb;

        CachedAmbient(Bitmap blurred, int auraRgb) {
            this.blurred = blurred;
            this.auraRgb = auraRgb;
        }
    }

    private static final LruCache<String, CachedAmbient> CACHE = new LruCache<>(16);

    private AmbientBackdropHelper() {
    }

    /**
     * Pure-JVM helper: clamps an arbitrary RGB color into a dark, cinema-safe ambient tint
     * (saturation <= 0.58, brightness/value in [0.22, 0.48]) so posters always feel rich
     * without overpowering #0A0A0C obsidian UI chrome.
     */
    public static int clampCinemaAuraColor(int rgb) {
        int r = (rgb >> 16) & 0xFF;
        int g = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;

        float rf = r / 255f;
        float gf = g / 255f;
        float bf = b / 255f;

        float max = Math.max(rf, Math.max(gf, bf));
        float min = Math.min(rf, Math.min(gf, bf));
        float delta = max - min;

        float h = 0f;
        if (delta > 0.0001f) {
            if (max == rf) {
                h = ((gf - bf) / delta) % 6f;
            } else if (max == gf) {
                h = ((bf - rf) / delta) + 2f;
            } else {
                h = ((rf - gf) / delta) + 4f;
            }
            h *= 60f;
            if (h < 0f) h += 360f;
        }

        float s = max <= 0.0001f ? 0f : delta / max;
        float v = max;

        // Clamp into cinema envelope
        if (s > 0.58f) s = 0.58f;
        if (s < 0.16f && v > 0.05f) s = 0.16f;
        if (v < 0.22f) v = 0.22f;
        if (v > 0.48f) v = 0.48f;

        float c = v * s;
        float x = c * (1f - Math.abs(((h / 60f) % 2f) - 1f));
        float m = v - c;

        float nr, ng, nb;
        if (h < 60f) {
            nr = c; ng = x; nb = 0f;
        } else if (h < 120f) {
            nr = x; ng = c; nb = 0f;
        } else if (h < 180f) {
            nr = 0f; ng = c; nb = x;
        } else if (h < 240f) {
            nr = 0f; ng = x; nb = c;
        } else if (h < 300f) {
            nr = x; ng = 0f; nb = c;
        } else {
            nr = c; ng = 0f; nb = x;
        }

        int ir = Math.min(255, Math.max(0, Math.round((nr + m) * 255f)));
        int ig = Math.min(255, Math.max(0, Math.round((ng + m) * 255f)));
        int ib = Math.min(255, Math.max(0, Math.round((nb + m) * 255f)));
        return (0xFF << 24) | (ir << 16) | (ig << 8) | ib;
    }

    /** Loads a poster URL offscreen, blurs it for backdrop ambience, and updates the radial aura. */
    public static void loadBackdropAndAura(
            @Nullable Context context,
            @Nullable String rawUrl,
            @Nullable final ImageView backdropView,
            @Nullable final View auraView) {
        if (context == null || (backdropView == null && auraView == null)) return;
        final String key = rawUrl == null ? "" : rawUrl.trim();
        if (backdropView != null) {
            backdropView.setTag(key);
        }
        if (TextUtils.isEmpty(key)) {
            applyAura(auraView, 0xFF000000 | DEFAULT_AURA_RGB);
            if (backdropView != null) {
                backdropView.setImageDrawable(null);
            }
            return;
        }
        CachedAmbient cached = CACHE.get(key);
        if (cached != null) {
            applyBackdrop(backdropView, cached.blurred);
            applyAura(auraView, cached.auraRgb);
            return;
        }

        Object model = buildGlideModel(key);
        try {
            Glide.with(context.getApplicationContext())
                    .asBitmap()
                    .load(model)
                    .override(SAMPLE_W, SAMPLE_H)
                    .centerCrop()
                    .into(new CustomTarget<Bitmap>(SAMPLE_W, SAMPLE_H) {
                        @Override
                        public void onResourceReady(@NonNull Bitmap resource, @Nullable Transition<? super Bitmap> transition) {
                            int auraRgb = extractAmbientColor(resource);
                            Bitmap blurred = blurBitmap(resource, BLUR_RADIUS);
                            CachedAmbient entry = new CachedAmbient(blurred, auraRgb);
                            CACHE.put(key, entry);
                            if (backdropView != null && key.equals(backdropView.getTag())) {
                                applyBackdrop(backdropView, blurred);
                                applyAura(auraView, auraRgb);
                            } else if (backdropView == null) {
                                applyAura(auraView, auraRgb);
                            }
                        }

                        @Override
                        public void onLoadCleared(@Nullable Drawable placeholder) {
                        }

                        @Override
                        public void onLoadFailed(@Nullable Drawable errorDrawable) {
                            if (backdropView != null && key.equals(backdropView.getTag())) {
                                applyAura(auraView, 0xFF000000 | DEFAULT_AURA_RGB);
                            }
                        }
                    });
        } catch (Throwable ignored) {
            applyAura(auraView, 0xFF000000 | DEFAULT_AURA_RGB);
        }
    }

    private static Object buildGlideModel(String rawUrl) {
        if (!rawUrl.contains("@")) {
            return rawUrl;
        }
        String[] parts = rawUrl.split("@");
        String url = parts[0];
        LazyHeaders.Builder headers = new LazyHeaders.Builder();
        for (int i = 1; i < parts.length; i++) {
            int eq = parts[i].indexOf('=');
            if (eq > 0) {
                headers.addHeader(parts[i].substring(0, eq).trim(), parts[i].substring(eq + 1).trim());
            }
        }
        return new GlideUrl(url, headers.build());
    }

    private static void applyBackdrop(@Nullable ImageView view, @Nullable Bitmap bmp) {
        if (view == null || bmp == null) return;
        Drawable next = new BitmapDrawable(view.getResources(), bmp);
        Drawable prev = view.getDrawable();
        if (prev == null) {
            prev = new ColorDrawable(0xFF0A0A0C);
        }
        TransitionDrawable td = new TransitionDrawable(new Drawable[]{prev, next});
        td.setCrossFadeEnabled(true);
        view.setImageDrawable(td);
        td.startTransition(260);
    }

    private static void applyAura(@Nullable View auraView, int argb) {
        if (auraView == null) return;
        final int w = auraView.getWidth();
        final int h = auraView.getHeight();
        if (w <= 0 || h <= 0) {
            auraView.setBackground(null);
            final int color = argb;
            auraView.post(() -> {
                if (auraView.getWidth() > 0 && auraView.getHeight() > 0) {
                    applyAura(auraView, color);
                }
            });
            return;
        }
        int rgb = argb & 0x00FFFFFF;
        int center = 0xA2000000 | rgb; // ~63% alpha for rich cinema glow
        int mid = 0x3C000000 | rgb;    // ~24% alpha
        int edge = 0x00000000 | rgb;
        GradientDrawable gd = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{center, mid, edge});
        gd.setShape(GradientDrawable.OVAL);
        gd.setGradientType(GradientDrawable.RADIAL_GRADIENT);
        gd.setGradientCenter(0.5f, 0.5f);
        gd.setGradientRadius(Math.min(w, h) * 0.48f);
        auraView.setBackground(gd);
    }

    /** Computes average RGB from center area and clamps into cinema aura envelope. */
    public static int extractAmbientColor(@Nullable Bitmap src) {
        if (src == null || src.isRecycled()) {
            return 0xFF000000 | DEFAULT_AURA_RGB;
        }
        int w = src.getWidth();
        int h = src.getHeight();
        if (w <= 0 || h <= 0) return 0xFF000000 | DEFAULT_AURA_RGB;
        long sr = 0, sg = 0, sb = 0, count = 0;
        int stepX = Math.max(1, w / 16);
        int stepY = Math.max(1, h / 16);
        for (int y = h / 6; y < (h * 5) / 6; y += stepY) {
            for (int x = w / 6; x < (w * 5) / 6; x += stepX) {
                int p = src.getPixel(x, y);
                sr += (p >> 16) & 0xFF;
                sg += (p >> 8) & 0xFF;
                sb += p & 0xFF;
                count++;
            }
        }
        if (count == 0) return 0xFF000000 | DEFAULT_AURA_RGB;
        int avg = ((int) (sr / count) << 16) | ((int) (sg / count) << 8) | (int) (sb / count);
        return clampCinemaAuraColor(avg);
    }

    /** Fast CPU box/stack blur on small offscreen bitmap (<3ms on TV CPU). */
    public static Bitmap blurBitmap(@NonNull Bitmap sentBitmap, int radius) {
        Bitmap bitmap = sentBitmap.copy(Bitmap.Config.ARGB_8888, true);
        if (bitmap == null || radius < 1) {
            return sentBitmap;
        }
        int w = bitmap.getWidth();
        int h = bitmap.getHeight();
        int[] pix = new int[w * h];
        bitmap.getPixels(pix, 0, w, 0, 0, w, h);

        int wm = w - 1;
        int hm = h - 1;
        int wh = w * h;
        int div = radius + radius + 1;

        int[] r = new int[wh];
        int[] g = new int[wh];
        int[] b = new int[wh];
        int rsum, gsum, bsum, x, y, i, p, yp, yi, yw;
        int[] vmin = new int[Math.max(w, h)];

        int divsum = (div + 1) >> 1;
        divsum *= divsum;
        int[] dv = new int[256 * divsum];
        for (i = 0; i < 256 * divsum; i++) {
            dv[i] = (i / divsum);
        }

        yw = yi = 0;
        int[][] stack = new int[div][3];
        int stackpointer;
        int stackstart;
        int[] sir;
        int rbs;
        int r1 = radius + 1;
        int routsum, goutsum, boutsum;
        int rinsum, ginsum, binsum;

        for (y = 0; y < h; y++) {
            rinsum = ginsum = binsum = routsum = goutsum = boutsum = rsum = gsum = bsum = 0;
            for (i = -radius; i <= radius; i++) {
                p = pix[yi + Math.min(wm, Math.max(i, 0))];
                sir = stack[i + radius];
                sir[0] = (p & 0xff0000) >> 16;
                sir[1] = (p & 0x00ff00) >> 8;
                sir[2] = (p & 0x0000ff);
                rbs = r1 - Math.abs(i);
                rsum += sir[0] * rbs;
                gsum += sir[1] * rbs;
                bsum += sir[2] * rbs;
                if (i > 0) {
                    rinsum += sir[0];
                    ginsum += sir[1];
                    binsum += sir[2];
                } else {
                    routsum += sir[0];
                    goutsum += sir[1];
                    boutsum += sir[2];
                }
            }
            stackpointer = radius;

            for (x = 0; x < w; x++) {
                r[yi] = dv[rsum];
                g[yi] = dv[gsum];
                b[yi] = dv[bsum];

                rsum -= routsum;
                gsum -= goutsum;
                bsum -= boutsum;

                stackstart = stackpointer - radius + div;
                sir = stack[stackstart % div];

                routsum -= sir[0];
                goutsum -= sir[1];
                boutsum -= sir[2];

                if (y == 0) {
                    vmin[x] = Math.min(x + radius + 1, wm);
                }
                p = pix[yw + vmin[x]];

                sir[0] = (p & 0xff0000) >> 16;
                sir[1] = (p & 0x00ff00) >> 8;
                sir[2] = (p & 0x0000ff);

                rinsum += sir[0];
                ginsum += sir[1];
                binsum += sir[2];

                rsum += rinsum;
                gsum += ginsum;
                bsum += binsum;

                stackpointer = (stackpointer + 1) % div;
                sir = stack[(stackpointer) % div];

                routsum += sir[0];
                goutsum += sir[1];
                boutsum += sir[2];

                rinsum -= sir[0];
                ginsum -= sir[1];
                binsum -= sir[2];

                yi++;
            }
            yw += w;
        }
        for (x = 0; x < w; x++) {
            rinsum = ginsum = binsum = routsum = goutsum = boutsum = rsum = gsum = bsum = 0;
            yp = -radius * w;
            for (i = -radius; i <= radius; i++) {
                yi = Math.max(0, yp) + x;
                sir = stack[i + radius];
                sir[0] = r[yi];
                sir[1] = g[yi];
                sir[2] = b[yi];
                rbs = r1 - Math.abs(i);
                rsum += r[yi] * rbs;
                gsum += g[yi] * rbs;
                bsum += b[yi] * rbs;
                if (i > 0) {
                    rinsum += sir[0];
                    ginsum += sir[1];
                    binsum += sir[2];
                } else {
                    routsum += sir[0];
                    goutsum += sir[1];
                    boutsum += sir[2];
                }
                if (i < hm) {
                    yp += w;
                }
            }
            yi = x;
            stackpointer = radius;
            for (y = 0; y < h; y++) {
                pix[yi] = (0xff000000 & pix[yi]) | (dv[rsum] << 16) | (dv[gsum] << 8) | dv[bsum];

                rsum -= routsum;
                gsum -= goutsum;
                bsum -= boutsum;

                stackstart = stackpointer - radius + div;
                sir = stack[stackstart % div];

                routsum -= sir[0];
                goutsum -= sir[1];
                boutsum -= sir[2];

                if (x == 0) {
                    vmin[y] = Math.min(y + r1, hm) * w;
                }
                p = x + vmin[y];

                sir[0] = r[p];
                sir[1] = g[p];
                sir[2] = b[p];

                rinsum += sir[0];
                ginsum += sir[1];
                binsum += sir[2];

                rsum += rinsum;
                gsum += ginsum;
                bsum += binsum;

                stackpointer = (stackpointer + 1) % div;
                sir = stack[stackpointer];

                routsum += sir[0];
                goutsum += sir[1];
                boutsum += sir[2];

                rinsum -= sir[0];
                ginsum -= sir[1];
                binsum -= sir[2];

                yi += w;
            }
        }
        bitmap.setPixels(pix, 0, w, 0, 0, w, h);
        return bitmap;
    }
}
