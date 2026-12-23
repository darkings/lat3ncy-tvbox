package com.github.tvbox.osc.util;

import com.github.tvbox.osc.bean.Movie;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Deduplicates search results while preferring richer metadata (poster/note). */
public final class SearchResultDeduper {
    private SearchResultDeduper() {
    }

    public static String normalizeTitle(String title) {
        if (title == null) return "";
        return title.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
    }

    public static List<Movie.Video> dedupeVideos(List<Movie.Video> input) {
        List<Movie.Video> out = new ArrayList<>();
        if (input == null || input.isEmpty()) return out;
        Map<String, Movie.Video> seen = new LinkedHashMap<>();
        for (Movie.Video item : input) {
            if (item == null) continue;
            String sourceKey = item.sourceKey == null ? "" : item.sourceKey.trim();
            String id = item.id == null ? "" : item.id.trim();
            String key = !id.isEmpty()
                    ? sourceKey + "::" + id
                    : sourceKey + "::title::" + normalizeTitle(item.name);
            Movie.Video existing = seen.get(key);
            if (existing == null || metadataScore(item) > metadataScore(existing)) {
                seen.put(key, item);
            }
        }
        out.addAll(seen.values());
        return out;
    }

    private static int metadataScore(Movie.Video video) {
        int score = 0;
        if (video.pic != null && !video.pic.trim().isEmpty()) score += 2;
        if (video.note != null && !video.note.trim().isEmpty()) score += 1;
        return score;
    }
}
