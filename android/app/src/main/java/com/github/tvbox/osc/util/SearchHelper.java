package com.github.tvbox.osc.util;

import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.bean.SourceBean;
import com.github.tvbox.osc.ui.activity.SearchActivity;
import com.orhanobut.hawk.Hawk;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class SearchHelper {

    /**
     * Pure-JVM helper: reconciles saved search-source checkboxes with current subscription sources.
     * - Preserves user-explicit disables ("0") for existing sources.
     * - Automatically enables newly added searchable sources ("1").
     * - Removes sources no longer present in the subscription.
     */
    public static HashMap<String, String> mergeSearchSources(
            Map<String, String> saved,
            Map<String, String> currentAll) {
        HashMap<String, String> merged = new HashMap<>();
        if (currentAll == null || currentAll.isEmpty()) {
            return merged;
        }
        for (Map.Entry<String, String> entry : currentAll.entrySet()) {
            String key = entry.getKey();
            if (key == null) continue;
            if (saved != null && saved.containsKey(key)) {
                String savedVal = saved.get(key);
                merged.put(key, "0".equals(savedVal) ? "0" : "1");
            } else {
                merged.put(key, "1");
            }
        }
        return merged;
    }

    public static HashMap<String, String> getSourcesForSearch() {
        HashMap<String, String> saved = null;
        try {
            String api = Hawk.get(HawkConfig.API_URL, "");
            if (api.isEmpty()) return null;
            HashMap<String, HashMap<String, String>> mCheckSourcesForApi = Hawk.get(HawkConfig.SOURCES_FOR_SEARCH, new HashMap<>());
            saved = mCheckSourcesForApi.get(api);
        } catch (Exception e) {
            return null;
        }
        HashMap<String, String> currentAll = getSources();
        HashMap<String, String> merged = mergeSearchSources(saved, currentAll);
        HashMap<String, String> enabledOnly = new HashMap<>();
        for (Map.Entry<String, String> entry : merged.entrySet()) {
            if ("1".equals(entry.getValue())) {
                enabledOnly.put(entry.getKey(), "1");
            }
        }
        return enabledOnly.isEmpty() ? currentAll : enabledOnly;
    }

    public static void putCheckedSources(HashMap<String, String> mCheckSources, boolean isAll) {
        String api = Hawk.get(HawkConfig.API_URL, "");
        if (api.isEmpty()) {
            return;
        }
        HashMap<String, HashMap<String, String>> mCheckSourcesForApi = Hawk.get(HawkConfig.SOURCES_FOR_SEARCH, null);

        if (isAll) {
            if (mCheckSourcesForApi == null) return;
            if (mCheckSourcesForApi.containsKey(api)) mCheckSourcesForApi.remove(api);
        } else {
            if (mCheckSourcesForApi == null) mCheckSourcesForApi = new HashMap<>();
            mCheckSourcesForApi.put(api, mCheckSources);
        }
        SearchActivity.setCheckedSourcesForSearch(mCheckSources);
        Hawk.put(HawkConfig.SOURCES_FOR_SEARCH, mCheckSourcesForApi);
    }

    public static HashMap<String, String> getSources() {
        HashMap<String, String> mCheckSources = new HashMap<>();
        for (SourceBean bean : ApiConfig.get().getSourceBeanList()) {
            if (!bean.isSearchable()) {
                continue;
            }
            mCheckSources.put(bean.getKey(), "1");
        }
        return mCheckSources;
    }

    public static List<String> splitWords(String text) {
        List<String> result = new ArrayList<>();
        result.add(text);
        String[] parts = text.split("\\W+");
        if (parts.length > 1) {
            result.addAll(Arrays.asList(parts));
        }
        return result;
    }
}
