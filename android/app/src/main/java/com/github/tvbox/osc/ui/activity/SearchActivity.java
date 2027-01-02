package com.github.tvbox.osc.ui.activity;

import android.app.Activity;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.speech.RecognizerIntent;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.GridLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.lifecycle.ViewModelProvider;

import com.chad.library.adapter.base.BaseQuickAdapter;
import com.github.catvod.crawler.JsLoader;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.base.BaseActivity;
import com.github.tvbox.osc.callback.EmptyCallback;
import com.github.tvbox.osc.callback.SearchLoadingCallback;
import com.github.tvbox.osc.bean.AbsXml;
import com.github.tvbox.osc.bean.Movie;
import com.github.tvbox.osc.bean.SourceBean;
import com.github.tvbox.osc.event.RefreshEvent;
import com.github.tvbox.osc.event.ServerEvent;
import com.github.tvbox.osc.ui.adapter.PinyinAdapter;
import com.github.tvbox.osc.ui.adapter.SearchAdapter;
import com.github.tvbox.osc.ui.dialog.RemoteDialog;
import com.github.tvbox.osc.ui.dialog.SearchCheckboxDialog;
import com.github.tvbox.osc.ui.tv.widget.SearchKeyboard;
import com.github.tvbox.osc.util.FastClickCheckUtil;
import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.util.HistoryHelper;
import com.github.tvbox.osc.util.SearchHelper;
import com.github.tvbox.osc.viewmodel.SourceViewModel;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.lzy.okgo.OkGo;
import com.lzy.okgo.callback.AbsCallback;
import com.lzy.okgo.model.Response;
import com.orhanobut.hawk.Hawk;
import com.owen.tvrecyclerview.widget.TvRecyclerView;
import com.owen.tvrecyclerview.widget.V7GridLayoutManager;
import com.owen.tvrecyclerview.widget.V7LinearLayoutManager;

import org.greenrobot.eventbus.EventBus;
import org.greenrobot.eventbus.Subscribe;
import org.greenrobot.eventbus.ThreadMode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import com.github.tvbox.osc.util.ToastUtil;

/**
 * @author pj567
 * @date :2020/12/23
 * @description:
 */
public class SearchActivity extends BaseActivity {

    @Override
    protected Class<? extends com.kingja.loadsir.callback.Callback> getLoadingCallbackClass() {
        // 搜索页使用搜索专用加载动画, 不用换源/内容加载动画
        return SearchLoadingCallback.class;
    }

    private static final String HOT_SEARCH_URL = "https://movie.douban.com/j/search_subjects?type=tv&tag=%E7%83%AD%E9%97%A8&sort=recommend&page_limit=20&page_start=0";
    private static final int SEARCH_THREAD_COUNT = 4;
    private static final int MAX_RESULT_PER_SOURCE = 20;
    private static final int MAX_TOTAL_RESULT = 200;
    private static final int SEARCH_MAX_THREAD_COUNT = Build.VERSION.SDK_INT >= 30 ? 18 : 12;
    private static final int SEARCH_NEXT_BATCH_SECONDS = 3;
    private static final int SEARCH_SITE_TIMEOUT_SECONDS = 10;
    private static final int REQUEST_VOICE_SEARCH = 2026;
    private static final String[] DEFAULT_HOT_WORDS = {
            "\u5bb6\u4e1a",
            "\u4e3b\u89d2",
            "\u4f4e\u667a\u5546\u72af\u7f6a",
            "\u82cf\u8d85",
            "\u4e66\u5377\u4e00\u68a6",
            "\u7f8e\u4eba\u4f59",
            "\u85cf\u6d77\u4f20",
            "\u957f\u5b89\u7684\u8354\u679d",
            "\u5e86\u4f59\u5e74",
            "\u51e1\u4eba\u4fee\u4ed9\u4f20"
    };
    private LinearLayout llLayout;
    private LinearLayout llHistoryWord;
    private TvRecyclerView mGridView;
    private TvRecyclerView mGridViewWord;
    private TvRecyclerView rvSearchHotPosters;
    private com.github.tvbox.osc.ui.adapter.HomeHotVodAdapter hotPosterAdapter;
    private GridLayout historyWordGrid;
    SourceViewModel sourceViewModel;
    private RemoteDialog remoteDialog;
    private EditText etSearch;
    private TextView tvSearch;
    private TextView tvClear;
    private TextView tvKeyBackspace;
    private TextView btnVoiceSearch;
    private TextView btnRemoteSearch;
    private ImageView tvHistoryClear;
    private SearchKeyboard keyboard;
    private SearchAdapter searchAdapter;
    private PinyinAdapter wordAdapter;
    private PinyinAdapter hotWordAdapter;
    private String searchTitle = "";
    private String lastRecQuery = "";
    private TextView tvSearchCheckboxBtn;

    private static HashMap<String, String> mCheckSources = null;
    private SearchCheckboxDialog mSearchCheckboxDialog = null;

    private TextView wordsSwitch;
    private boolean aggregateSearchMode;
    private boolean aggregateSearchModeInited = false;

    @Override
    protected int getLayoutResID() {
        return R.layout.activity_search;
    }


    private static Boolean hasKeyBoard;
    private static Boolean isSearchBack;
    @Override
    protected void init() {
        initView();
        initViewModel();
        initData();
        hasKeyBoard = true;
        isSearchBack = false;
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (searchPaused) {
            resumePausedSearches();
        }
        if (searchAdapter == null || searchAdapter.getData().isEmpty()) {
            requestSearchFocusWhenReady();
        }
        applySearchWordMode();
        if (aggregateSearchMode) {
            refreshSearchHistoryWords();
        }
        syncSuggestionsForCurrentInput();
    }

    @Override
    protected void onRestoreInstanceState(Bundle savedInstanceState) {
        super.onRestoreInstanceState(savedInstanceState);
        if (etSearch != null) {
            etSearch.post(new Runnable() {
                @Override
                public void run() {
                    if (!isFinishing() && !isDestroyed()) {
                        syncSuggestionsForCurrentInput();
                    }
                }
            });
        }
    }

    private void syncSuggestionsForCurrentInput() {
        if (!aggregateSearchMode) return;
        String current = etSearch == null ? "" : etSearch.getText().toString().trim();
        if (!TextUtils.isEmpty(current)) {
            if (wordsSwitch != null) {
                wordsSwitch.setText("猜你想搜");
            }
            if (!TextUtils.equals(current, lastRecQuery) || hotWordAdapter == null || hotWordAdapter.getItemCount() == 0) {
                loadRec(current);
            }
        } else {
            OkGo.getInstance().cancelTag("search_rec");
            lastRecQuery = "";
            setAggregateHotTitle();
            if (hots != null && !hots.isEmpty()) {
                hotWordAdapter.setNewData(capHotWords(hots));
            }
        }
    }

    private void requestSearchFocusWhenReady() {
        if (hasKeyBoard || isSearchBack) {
            if (keyboard != null && keyboard.requestFirstKeyFocus()) {
                return;
            }
        }
        final View focusView = hasKeyBoard || isSearchBack ? tvSearch : etSearch;
        if (focusView == null) return;
        focusView.post(new Runnable() {
            @Override
            public void run() {
                if (isFinishing()) return;
                focusView.requestFocus();
                focusView.requestFocusFromTouch();
            }
        });
    }

    private void initView() {
        EventBus.getDefault().register(this);
        llLayout = findViewById(R.id.llLayout);
        llHistoryWord = findViewById(R.id.llHistoryWord);
        etSearch = findViewById(R.id.etSearch);
        tvSearch = findViewById(R.id.tvSearch);
        tvSearchCheckboxBtn = findViewById(R.id.tvSearchCheckboxBtn);
        if (tvSearchCheckboxBtn != null) {
            int cnt = ApiConfig.get().getSearchSourceBeanList().size();
            tvSearchCheckboxBtn.setText(cnt > 0 ? ("默认并发全部 " + cnt + " 个可用源") : "默认并发全部可用源");
        }
        tvClear = findViewById(R.id.tvClear);
        tvKeyBackspace = findViewById(R.id.tvKeyBackspace);
        btnVoiceSearch = findViewById(R.id.btnVoiceSearch);
        btnRemoteSearch = findViewById(R.id.btnRemoteSearch);
        rvSearchHotPosters = findViewById(R.id.rvSearchHotPosters);
        mGridView = findViewById(R.id.mGridView);
        keyboard = findViewById(R.id.keyBoardRoot);
        mGridViewWord = findViewById(R.id.mGridViewWord);
        historyWordGrid = findViewById(R.id.historyWordGrid);
        tvHistoryClear = findViewById(R.id.tvHistoryClear);
        wordAdapter = new PinyinAdapter();
        hotWordAdapter = new PinyinAdapter();
        wordsSwitch = findViewById(R.id.wordSwitch);
        applySearchWordMode();
        wordAdapter.setOnItemClickListener(new BaseQuickAdapter.OnItemClickListener() {
            @Override
            public void onItemClick(BaseQuickAdapter adapter, View view, int position) {
                startSearch(wordAdapter.getItem(position));
            }
        });
        hotWordAdapter.setOnItemClickListener(new BaseQuickAdapter.OnItemClickListener() {
            @Override
            public void onItemClick(BaseQuickAdapter adapter, View view, int position) {
                startSearch(hotWordAdapter.getItem(position));
            }
        });
        mGridView.setHasFixedSize(true);
        // lite
        if (Hawk.get(HawkConfig.SEARCH_VIEW, HawkConfig.DEFAULT_SEARCH_VIEW) == 0)
            mGridView.setLayoutManager(new com.github.tvbox.osc.ui.tv.widget.SafeLinearLayoutManager(this.mContext, 1, false));
            // with preview
        else
            mGridView.setLayoutManager(new com.github.tvbox.osc.ui.tv.widget.SafeGridLayoutManager(this.mContext, 3));
        searchAdapter = new SearchAdapter();
        mGridView.setAdapter(searchAdapter);
        mGridView.setOnItemListener(new TvRecyclerView.OnItemListener() {
            @Override
            public void onItemPreSelected(TvRecyclerView parent, View itemView, int position) {
                com.github.tvbox.osc.util.MotionHelper.applyFocusScale(itemView, false);
            }

            @Override
            public void onItemSelected(TvRecyclerView parent, View itemView, int position) {
                com.github.tvbox.osc.util.MotionHelper.applyFocusScale(itemView, true);
            }

            @Override
            public void onItemClick(TvRecyclerView parent, View itemView, int position) {
            }
        });
        searchAdapter.setOnItemClickListener(new BaseQuickAdapter.OnItemClickListener() {
            @Override
            public void onItemClick(BaseQuickAdapter adapter, View view, int position) {
                FastClickCheckUtil.check(view);
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                List<Movie.Video> data = searchAdapter.getData();
                if (position < 0 || position >= data.size()) {
                    return;
                }
                Movie.Video video = data.get(position);
                if (video == null || !com.github.tvbox.osc.util.VodPlayData.isValidSearchVideo(video)) {
                    return;
                }
                long now = android.os.SystemClock.elapsedRealtime();
                if (now - lastDetailLaunchAtMs < 500L) {
                    return;
                }
                lastDetailLaunchAtMs = now;
                pauseSearchTasks();
                hasKeyBoard = false;
                isSearchBack = true;
                Bundle bundle = new Bundle();
                bundle.putString("id", video.id);
                bundle.putString("sourceKey", video.sourceKey);
                bundle.putString("title", video.name);
                bundle.putString("picture", video.pic);
                jumpActivity(DetailActivity.class, bundle);
            }
        });
        wordsSwitch.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (aggregateSearchMode) {
                    return;
                }
                FastClickCheckUtil.check(v);
                String wd = wordsSwitch.getText().toString().trim();
                if(wd.contains("热词")){
                    ArrayList<String> hisWord= Hawk.get(HawkConfig.SEARCH_HISTORY, new ArrayList<String>());
                    if (hisWord.isEmpty()){
                        ToastUtil.error(mContext, "暂无历史搜索");
                    }else {
                        wordsSwitch.setText("历史 搜索");
                        wordAdapter.setNewData(hisWord);
                    }
                }
                if(wd.equals("历史 搜索")){
                    wordsSwitch.setText("热词 搜索");
                    if(hots!=null && !hots.isEmpty()){
                        wordAdapter.setNewData(hots);
                    }
                }
            }
        });
        tvHistoryClear.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                FastClickCheckUtil.check(v);
                ArrayList<String> his = Hawk.get(HawkConfig.SEARCH_HISTORY, new ArrayList<String>());
                if (his == null || his.isEmpty()) {
                    ToastUtil.info(mContext, "暂无搜索历史");
                    return;
                }
                new com.github.tvbox.osc.ui.dialog.ConfirmClearDialog(
                        mContext,
                        "清空搜索历史？",
                        "清空后无法恢复",
                        "清空",
                        new com.github.tvbox.osc.ui.dialog.ConfirmClearDialog.Listener() {
                            @Override
                            public void onConfirm() {
                                HistoryHelper.clearSearchHistory();
                                refreshSearchHistoryWords();
                                ToastUtil.info(mContext, "已清空搜索历史");
                            }

                            @Override
                            public void onCancel() {
                            }
                        }
                ).show();
            }
        });
        tvSearch.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                FastClickCheckUtil.check(v);
                hasKeyBoard = true;
                String wd = etSearch.getText().toString().trim();
                if (!TextUtils.isEmpty(wd)) {
                    if(Hawk.get(HawkConfig.FAST_SEARCH_MODE, true)){
                        Bundle bundle = new Bundle();
                        bundle.putString("title", wd);
                        jumpActivity(FastSearchActivity.class, bundle);
                    }else {
                        search(wd);
                    }
                } else {
                    ToastUtil.error(mContext, "输入内容不能为空");
                }
            }
        });
        tvClear.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                FastClickCheckUtil.check(v);
                searchTitle = "";
                etSearch.setText("");
                if (searchAdapter != null) {
                    searchAdapter.setNewData(new ArrayList<>());
                }
                syncSuggestionsForCurrentInput();
            }
        });

        View.OnKeyListener confirmClickListener = new View.OnKeyListener() {
            @Override
            public boolean onKey(View v, int keyCode, KeyEvent event) {
                if (keyCode != KeyEvent.KEYCODE_DPAD_CENTER
                        && keyCode != KeyEvent.KEYCODE_ENTER
                        && keyCode != KeyEvent.KEYCODE_NUMPAD_ENTER) {
                    return false;
                }
                if (event.getAction() == KeyEvent.ACTION_DOWN) {
                    v.performClick();
                }
                return true;
            }
        };
        if (tvKeyBackspace != null) {
            tvKeyBackspace.setOnClickListener(v -> {
                FastClickCheckUtil.check(v);
                String text = etSearch.getText().toString().trim();
                if (text.length() > 0) {
                    text = text.substring(0, text.length() - 1);
                    etSearch.setText(text);
                    syncSuggestionsForCurrentInput();
                }
            });
            tvKeyBackspace.setOnKeyListener(confirmClickListener);
        }
        if (btnVoiceSearch != null) {
            Intent voiceProbe = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            boolean hasVoice = false;
            try {
                hasVoice = !getPackageManager().queryIntentActivities(voiceProbe, 0).isEmpty();
            } catch (Throwable ignored) {
            }
            if (hasVoice) {
                btnVoiceSearch.setVisibility(View.VISIBLE);
                btnVoiceSearch.setOnClickListener(v -> {
                    FastClickCheckUtil.check(v);
                    launchVoiceSearch();
                });
                btnVoiceSearch.setOnKeyListener(confirmClickListener);
            } else {
                btnVoiceSearch.setVisibility(View.GONE);
            }
        }
        if (btnRemoteSearch != null) {
            btnRemoteSearch.setOnClickListener(v -> {
                FastClickCheckUtil.check(v);
                remoteDialog = new RemoteDialog(mContext);
                remoteDialog.show();
            });
            btnRemoteSearch.setOnKeyListener(confirmClickListener);
        }
        initSearchHotPosters();
        tvSearch.setOnKeyListener(confirmClickListener);
        tvClear.setOnKeyListener(confirmClickListener);

        //软键盘

        etSearch.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override
            public boolean onEditorAction(TextView v, int actionId, KeyEvent event) {
                if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_SEARCH || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER)) {
                    String wd = etSearch.getText().toString().trim();
                    if (!TextUtils.isEmpty(wd)) {
                        if (Hawk.get(HawkConfig.FAST_SEARCH_MODE, true)) {
                            Bundle bundle = new Bundle();
                            bundle.putString("title", wd);
                            jumpActivity(FastSearchActivity.class, bundle);
                        } else {
                            hiddenImm();
                            search(wd);
                        }
                    } else {
                        ToastUtil.error(mContext, "输入内容不能为空");
                    }
                    return true;
                }
                return false;
            }
        });

        // 监听遥控器
        etSearch.setOnKeyListener(new View.OnKeyListener() {
            @Override
            public boolean onKey(View v, int keyCode, KeyEvent event) {
                if (event.getAction() == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                    if (keyboard != null && keyboard.requestFirstKeyFocus()) {
                        return true;
                    }
                    tvSearch.requestFocus();
                    return true;
                }
                if (event.getAction() == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                    tvSearchCheckboxBtn.requestFocus();
                    return true;
                }
                if (event.getAction() == KeyEvent.ACTION_DOWN && (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)) {
                    String wd = etSearch.getText().toString().trim();
                    if (!TextUtils.isEmpty(wd)) {
                        if (Hawk.get(HawkConfig.FAST_SEARCH_MODE, true)) {
                            Bundle bundle = new Bundle();
                            bundle.putString("title", wd);
                            jumpActivity(FastSearchActivity.class, bundle);
                        } else {
                            hiddenImm();
                            search(wd);
                        }
                    } else {
                        ToastUtil.error(mContext, "输入内容不能为空");
                    }
                    return true;
                }
                return false;
            }
        });
        keyboard.setOnSearchKeyListener(new SearchKeyboard.OnSearchKeyListener() {
            @Override
            public void onSearchKey(int pos, String key) {
                String text = etSearch.getText().toString().trim();
                text += key;
                etSearch.setText(text);
                if (text.length() > 0) {
                    loadRec(text);
                }
            }
        });
        setLoadSir(llLayout);
        tvSearchCheckboxBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                List<SourceBean> searchAbleSource = ApiConfig.get().getSearchSourceBeanList();
                if (mSearchCheckboxDialog == null) {
                    mSearchCheckboxDialog = new SearchCheckboxDialog(SearchActivity.this, searchAbleSource, mCheckSources);
                }else {
                    if(searchAbleSource.size()!=mSearchCheckboxDialog.mSourceList.size()){
                        mSearchCheckboxDialog.setMSourceList(searchAbleSource);
                    }
                }
                mSearchCheckboxDialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
                    @Override
                    public void onDismiss(DialogInterface dialog) {
                        dialog.dismiss();
                    }
                });
                mSearchCheckboxDialog.show();
            }
        });
        tvSearchCheckboxBtn.setOnKeyListener(confirmClickListener);
    }

    private void startSearch(String wd) {
        if (TextUtils.isEmpty(wd)) {
            return;
        }
        if (Hawk.get(HawkConfig.FAST_SEARCH_MODE, true)) {
            Bundle bundle = new Bundle();
            bundle.putString("title", wd);
            jumpActivity(FastSearchActivity.class, bundle);
        } else {
            search(wd);
        }
    }

    private boolean isAggregateSearchMode() {
        return Hawk.get(HawkConfig.FAST_SEARCH_MODE, true);
    }

    private void setAggregateHotTitle() {
        wordsSwitch.setText("大家都在搜");
    }

    private void setNormalWordTitle() {
        wordsSwitch.setText("热词 | 历史");
    }

    private void applySearchWordMode() {
        boolean aggregateMode = isAggregateSearchMode();
        if (aggregateSearchModeInited && aggregateSearchMode == aggregateMode) {
            return;
        }
        aggregateSearchModeInited = true;
        aggregateSearchMode = aggregateMode;
        if (aggregateSearchMode) {
            llHistoryWord.setVisibility(View.VISIBLE);
            llLayout.setVisibility(View.GONE);
            if (llLayout.getParent() instanceof com.kingja.loadsir.core.LoadLayout) {
                ((View) llLayout.getParent()).setVisibility(View.GONE);
            }
            mGridView.setVisibility(View.GONE);
            setAggregateHotTitle();
            wordsSwitch.setFocusable(false);
            wordsSwitch.setBackground(null);
            mGridViewWord.setLayoutManager(new com.github.tvbox.osc.ui.tv.widget.SafeGridLayoutManager(this.mContext, 4));
            mGridViewWord.setAdapter(hotWordAdapter);
            refreshSearchHistoryWords();
        } else {
            llHistoryWord.setVisibility(View.GONE);
            if (llLayout.getParent() instanceof com.kingja.loadsir.core.LoadLayout) {
                ((View) llLayout.getParent()).setVisibility(View.VISIBLE);
            }
            llLayout.setVisibility(View.VISIBLE);
            if (mGridView.getVisibility() == View.GONE) {
                mGridView.setVisibility(View.INVISIBLE);
            }
            setNormalWordTitle();
            wordsSwitch.setFocusable(true);
            wordsSwitch.setBackgroundResource(R.drawable.shape_search_row);
            mGridViewWord.setLayoutManager(new com.github.tvbox.osc.ui.tv.widget.SafeLinearLayoutManager(this.mContext, 1, false));
            mGridViewWord.setAdapter(wordAdapter);
        }
    }

    private void initSearchHotPosters() {
        if (rvSearchHotPosters == null) return;
        hotPosterAdapter = new com.github.tvbox.osc.ui.adapter.HomeHotVodAdapter(
                R.layout.item_search_trending_poster, 156, 234);
        rvSearchHotPosters.setLayoutManager(new com.github.tvbox.osc.ui.tv.widget.SafeGridLayoutManager(this.mContext, 4));
        rvSearchHotPosters.setAdapter(hotPosterAdapter);
        hotPosterAdapter.setOnItemClickListener((adapter, view, position) -> {
            Movie.Video vod = hotPosterAdapter.getItem(position);
            if (vod != null && !TextUtils.isEmpty(vod.name)) {
                startSearch(vod.name);
            }
        });
        rvSearchHotPosters.setOnItemListener(new TvRecyclerView.OnItemListener() {
            @Override
            public void onItemPreSelected(TvRecyclerView parent, View itemView, int position) {
                com.github.tvbox.osc.util.MotionHelper.applyFocusScale(itemView, false);
            }

            @Override
            public void onItemSelected(TvRecyclerView parent, View itemView, int position) {
                com.github.tvbox.osc.util.MotionHelper.applyFocusScale(itemView, true);
            }

            @Override
            public void onItemClick(TvRecyclerView parent, View itemView, int position) {
            }
        });
        loadSearchTrendingPosters();
    }

    private boolean trendingPostersRequested = false;

    private ArrayList<Movie.Video> parseTrendingPosters(String json) {
        ArrayList<Movie.Video> items = new ArrayList<>();
        if (TextUtils.isEmpty(json)) return items;
        try {
            JsonObject infoJson = new Gson().fromJson(json, JsonObject.class);
            JsonArray array = infoJson != null && infoJson.has("data") ? infoJson.getAsJsonArray("data") : null;
            if (array == null || array.size() == 0) return items;
            int limit = Math.min(array.size(), 4);
            for (int i = 0; i < limit; i++) {
                JsonObject obj = array.get(i).getAsJsonObject();
                Movie.Video vod = new Movie.Video();
                vod.name = obj.has("title") && !obj.get("title").isJsonNull() ? obj.get("title").getAsString() : "";
                vod.note = obj.has("rate") && !obj.get("rate").isJsonNull() ? obj.get("rate").getAsString() : "";
                if (!TextUtils.isEmpty(vod.note)) vod.note += " 分";
                String cover = obj.has("cover") && !obj.get("cover").isJsonNull() ? obj.get("cover").getAsString() : "";
                vod.pic = TextUtils.isEmpty(cover) ? "" : (cover
                        + "@User-Agent=" + com.github.tvbox.osc.util.UA.randomOne()
                        + "@Referer=https://www.douban.com/");
                if (!TextUtils.isEmpty(vod.name)) items.add(vod);
            }
        } catch (Throwable ignored) {
        }
        return items;
    }

    private void loadSearchTrendingPosters() {
        if (hotPosterAdapter == null) return;
        ArrayList<Movie.Video> cachedItems = parseTrendingPosters(Hawk.get("home_hot", ""));
        if (!cachedItems.isEmpty()) {
            hotPosterAdapter.setNewData(cachedItems);
            return;
        }
        if (trendingPostersRequested) return;
        trendingPostersRequested = true;
        // Fallback: fetch Douban hot list directly once if home_hot cache isn't warm yet
        try {
            int year = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR);
            String url = "https://movie.douban.com/j/new_search_subjects?sort=U&range=0,10&tags=&playable=1&start=0&year_range=" + year + "," + year;
            OkGo.<String>get(url)
                    .tag("search_trending")
                    .headers("User-Agent", com.github.tvbox.osc.util.UA.randomOne())
                    .execute(new AbsCallback<String>() {
                        @Override
                        public void onSuccess(Response<String> response) {
                            try {
                                String body = response.body();
                                ArrayList<Movie.Video> items = parseTrendingPosters(body);
                                if (items.isEmpty()) return;
                                Hawk.put("home_hot", body);
                                runOnUiThread(() -> {
                                    if (!isFinishing() && !isDestroyed() && hotPosterAdapter != null) {
                                        hotPosterAdapter.setNewData(items);
                                    }
                                });
                            } catch (Throwable ignored) {
                            }
                        }

                        @Override
                        public String convertResponse(okhttp3.Response response) throws Throwable {
                            return readSuccessfulBody(response);
                        }
                    });
        } catch (Throwable ignored) {
        }
    }

    private static String readSuccessfulBody(okhttp3.Response response) throws java.io.IOException {
        if (response == null) {
            throw new java.io.IOException("empty response");
        }
        try (okhttp3.Response r = response) {
            if (!r.isSuccessful() || r.body() == null) {
                throw new java.io.IOException("HTTP " + r.code());
            }
            return r.body().string();
        }
    }

    private ArrayList<String> capHotWords(ArrayList<String> data) {
        if (data == null || data.size() <= 8) return data;
        return new ArrayList<>(data.subList(0, 8));
    }

    private void setHotWordsData(ArrayList<String> data) {
        if (aggregateSearchMode) {
            hotWordAdapter.setNewData(capHotWords(data));
        } else {
            wordAdapter.setNewData(data);
        }
        if (mGridViewWord != null) {
            mGridViewWord.requestLayout();
        }
    }

    private void refreshSearchHistoryWords() {
        ArrayList<String> history = Hawk.get(HawkConfig.SEARCH_HISTORY, new ArrayList<String>());
        historyWordGrid.removeAllViews();
        final int cols = 4;
        final int limit = Math.min(history.size(), 8);
        int itemHeight = getResources().getDimensionPixelSize(R.dimen.vs_36);
        int gapHalf = getResources().getDimensionPixelSize(R.dimen.vs_10) / 2;
        int gapBottom = getResources().getDimensionPixelSize(R.dimen.vs_8);
        int paddingH = getResources().getDimensionPixelSize(R.dimen.vs_10);
        float textSize = getResources().getDimension(R.dimen.ts_15);
        android.content.res.ColorStateList textColors = getResources().getColorStateList(R.color.cinema_secondary_btn_text);
        historyWordGrid.setColumnCount(cols);
        for (int i = 0; i < limit; i++) {
            final String word = history.get(i);
            int row = i / cols;
            int col = i % cols;
            TextView item = new TextView(this);
            item.setText(word);
            item.setSingleLine(true);
            item.setEllipsize(TextUtils.TruncateAt.END);
            item.setGravity(Gravity.CENTER);
            item.setIncludeFontPadding(false);
            item.setFocusable(true);
            item.setTextColor(textColors);
            item.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSize);
            item.setPadding(paddingH, 0, paddingH, 0);
            item.setBackgroundResource(R.drawable.bg_fast_search_word);
            item.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    startSearch(word);
                }
            });
            GridLayout.LayoutParams params = new GridLayout.LayoutParams(
                    GridLayout.spec(row, Gravity.TOP),
                    GridLayout.spec(col, 1f)
            );
            params.width = 0;
            params.height = itemHeight;
            params.setGravity(Gravity.FILL_HORIZONTAL | Gravity.TOP);
            int leftMargin = col == 0 ? 0 : gapHalf;
            int rightMargin = col == cols - 1 ? 0 : gapHalf;
            params.setMargins(leftMargin, 0, rightMargin, gapBottom);
            historyWordGrid.addView(item, params);
        }
        // Pad incomplete first row with invisible Space cells so GridLayout always keeps 4 equal 25% columns.
        if (limit > 0 && limit < cols) {
            for (int col = limit; col < cols; col++) {
                View spacer = new android.widget.Space(this);
                GridLayout.LayoutParams params = new GridLayout.LayoutParams(
                        GridLayout.spec(0, Gravity.TOP),
                        GridLayout.spec(col, 1f)
                );
                params.width = 0;
                params.height = itemHeight;
                params.setGravity(Gravity.FILL_HORIZONTAL | Gravity.TOP);
                int leftMargin = col == 0 ? 0 : gapHalf;
                int rightMargin = col == cols - 1 ? 0 : gapHalf;
                params.setMargins(leftMargin, 0, rightMargin, gapBottom);
                historyWordGrid.addView(spacer, params);
            }
        }
    }

    private void initViewModel() {
        sourceViewModel = new ViewModelProvider(this).get(SourceViewModel.class);
    }

    /**
     * 拼音联想
     */
    private void loadRec(String key) {
        final String reqKey = key == null ? "" : key.trim();
        if (TextUtils.isEmpty(reqKey)) {
            syncSuggestionsForCurrentInput();
            return;
        }
        OkGo.getInstance().cancelTag("search_rec");
        OkGo.get("https://tv.aiseet.atianqi.com/i-tvbin/qtv_video/search/get_search_smart_box")
                .tag("search_rec")
                .params("format", "json")
                .params("page_num", 0)
                .params("page_size", 20)
                .params("key", reqKey)
                .execute(new AbsCallback() {
                    @Override
                    public void onSuccess(Response response) {
                        try {
                            if (isFinishing() || isDestroyed()) return;
                            String live = etSearch == null ? "" : etSearch.getText().toString().trim();
                            if (!TextUtils.equals(reqKey, live)) return;
                            ArrayList hots = new ArrayList<>();
                            String result = (String) response.body();
                            Gson gson = new Gson();
                            JsonElement json = gson.fromJson(result, JsonElement.class);
                            JsonArray groupDataArr = json.getAsJsonObject()
                                    .get("data").getAsJsonObject()
                                    .get("search_data").getAsJsonObject()
                                    .get("vecGroupData").getAsJsonArray()
                                    .get(0).getAsJsonObject()
                                    .get("group_data").getAsJsonArray();
                            for (JsonElement groupDataElement : groupDataArr) {
                                JsonObject groupData = groupDataElement.getAsJsonObject();
                                String keywordTxt = groupData.getAsJsonObject("dtReportInfo")
                                        .getAsJsonObject("reportData")
                                        .get("keyword_txt").getAsString();
                                hots.add(keywordTxt.trim());
                            }
                            lastRecQuery = reqKey;
                            wordsSwitch.setText("猜你想搜");
                            setHotWordsData(hots);
                            mGridViewWord.smoothScrollToPosition(0);
                        } catch (Throwable th) {
                            th.printStackTrace();
                        }
                    }

                    @Override
                    public String convertResponse(okhttp3.Response response) throws Throwable {
                        return readSuccessfulBody(response);
                    }
                });
    }

    private static ArrayList<String> hots;
    private static boolean hotWordsRequested;

    private void useDefaultHotWords() {
        ArrayList<String> data = new ArrayList<>();
        for (String word : DEFAULT_HOT_WORDS) {
            data.add(word);
        }
        cacheHotWords(data);
    }

    private void cacheHotWords(ArrayList<String> data) {
        hots = data;
        setHotWordsData(hots);
    }

    private String cleanHotWord(String title) {
        if (TextUtils.isEmpty(title)) return "";
        return title.trim().replaceAll("<|>|《|》|-", "").split(" ")[0];
    }

    private void addHotWord(ArrayList<String> data, String title) {
        String word = cleanHotWord(title);
        if (!TextUtils.isEmpty(word) && !data.contains(word)) {
            data.add(word);
        }
    }

    private void initData() {
        if (ApiConfig.get().getSourceBeanList().isEmpty()) {
            ApiConfig.get().loadConfig(true, new ApiConfig.LoadConfigCallback() {
                @Override
                public void success() {
                    runOnUiThread(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        initCheckedSourcesForSearch();
                        if (tvSearchCheckboxBtn != null) {
                            int cnt = ApiConfig.get().getSearchSourceBeanList().size();
                            tvSearchCheckboxBtn.setText(cnt > 0 ? ("默认并发全部 " + cnt + " 个可用源") : "默认并发全部可用源");
                        }
                    });
                }

                @Override
                public void error(String msg) {
                }

                @Override
                public void notice(String msg) {
                }
            }, this);
        } else {
            initCheckedSourcesForSearch();
        }
        applySearchWordMode();
        Intent intent = getIntent();
        if (intent != null && intent.hasExtra("title")) {
            String title = intent.getStringExtra("title");
            if (Hawk.get(HawkConfig.FAST_SEARCH_MODE, true)) {
                Bundle bundle = new Bundle();
                bundle.putString("title", title);
                jumpActivity(FastSearchActivity.class, bundle);
                finish();
                return;
            } else {
                showLoading();
                search(title);
            }
        }
        if (aggregateSearchMode) {
            setAggregateHotTitle();
            refreshSearchHistoryWords();
        } else {
            setNormalWordTitle();
        }
        if(hots!=null && !hots.isEmpty()){
            setHotWordsData(hots);
            return;
        }
        if (hotWordsRequested) {
            return;
        }
        hotWordsRequested = true;
        // 加载热词
        OkGo.<String>get(HOT_SEARCH_URL)
                .tag("search_hot")
//        OkGo.<String>get("https://api.web.360kan.com/v1/rank")
//                .params("cat", "1")
                .headers("User-Agent", com.github.tvbox.osc.util.UA.randomOne())
                .execute(new AbsCallback<String>() {
                    @Override
                    public void onSuccess(Response<String> response) {
                        if (isFinishing() || isDestroyed()) return;
                        try {
                            ArrayList<String> data = new ArrayList<String>();
                            JsonArray itemList = JsonParser.parseString(response.body()).getAsJsonObject().get("subjects").getAsJsonArray();
//                            JsonArray itemList = JsonParser.parseString(response.body()).getAsJsonObject().get("data").getAsJsonArray();
                            for (JsonElement ele : itemList) {
                                JsonObject obj = (JsonObject) ele;
                                if (obj.has("title")) {
                                    addHotWord(data, obj.get("title").getAsString());
                                }
                            }
                            if (data.isEmpty()) {
                                useDefaultHotWords();
                                return;
                            }
                            cacheHotWords(data);
                        } catch (Throwable th) {
                            th.printStackTrace();
                            useDefaultHotWords();
                        }
                    }

                    @Override
                    public void onError(Response<String> response) {
                        super.onError(response);
                        if (isFinishing() || isDestroyed()) return;
                        useDefaultHotWords();
                    }

                    @Override
                    public String convertResponse(okhttp3.Response response) throws Throwable {
                        return readSuccessfulBody(response);
                    }
                });

    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void server(ServerEvent event) {
        if (event.type == ServerEvent.SERVER_SEARCH) {
            String title = (String) event.obj;
            if (Hawk.get(HawkConfig.FAST_SEARCH_MODE, true)) {
                Bundle bundle = new Bundle();
                bundle.putString("title", title);
                jumpActivity(FastSearchActivity.class, bundle);
            } else {
                showLoading();
                search(title);
            }
        }
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void refresh(RefreshEvent event) {
        if (event.type == RefreshEvent.TYPE_SEARCH_RESULT) {
            try {
                searchData(event.obj == null ? null : (AbsXml) event.obj);
            } catch (Exception e) {
                searchData(null);
            }
        }
    }

    private void initCheckedSourcesForSearch() {
        mCheckSources = SearchHelper.getSourcesForSearch();
    }

    public static void setCheckedSourcesForSearch(HashMap<String,String> checkedSources) {
        mCheckSources = checkedSources;
    }

    private void search(String title) {
        cancel();
        if (remoteDialog != null) {
            remoteDialog.dismiss();
            remoteDialog = null;
        }
        showLoading();
        etSearch.setText(title);

        //写入历史记录
        HistoryHelper.setSearchHistory(title);


        this.searchTitle = title;
        mGridView.setVisibility(View.INVISIBLE);
        searchAdapter.setNewData(new ArrayList<>());
        searchResult();
    }

    private ExecutorService searchExecutorService = null;
    private ScheduledExecutorService searchTimeoutExecutor = null;
    private AtomicInteger allRunCount = new AtomicInteger(0);
    private final Set<String> pendingSearchKeys = Collections.synchronizedSet(new HashSet<String>());
    private final List<SearchTask> waitingSearchTasks = Collections.synchronizedList(new ArrayList<SearchTask>());
    private final Set<String> startedSearchKeys = Collections.synchronizedSet(new HashSet<String>());
    private final Set<String> releasedSearchKeys = Collections.synchronizedSet(new HashSet<String>());
    private final AtomicInteger searchTokenSeq = new AtomicInteger(0);
    private final AtomicInteger inFlightSearchCount = new AtomicInteger(0);
    private final Set<String> shownSearchKeys = Collections.synchronizedSet(new HashSet<String>());
    private String currentSearchToken = "";
    private boolean searchPaused = false;

    private void searchResult() {
        try {
            if (searchExecutorService != null) {
                searchExecutorService.shutdownNow();
                searchExecutorService = null;
                JsLoader.stopAll();
            }
            if (searchTimeoutExecutor != null) {
                searchTimeoutExecutor.shutdownNow();
                searchTimeoutExecutor = null;
            }
        } catch (Throwable th) {
            th.printStackTrace();
        } finally {
            searchAdapter.setNewData(new ArrayList<>());
            allRunCount.set(0);
            pendingSearchKeys.clear();
            waitingSearchTasks.clear();
            startedSearchKeys.clear();
            releasedSearchKeys.clear();
            inFlightSearchCount.set(0);
            shownSearchKeys.clear();
            currentSearchToken = String.valueOf(searchTokenSeq.incrementAndGet());
            searchPaused = false;
        }
        List<SourceBean> searchRequestList = new ArrayList<>();
        searchRequestList.addAll(ApiConfig.get().getSourceBeanList());
        SourceBean home = ApiConfig.get().getHomeSourceBean();
        searchRequestList.remove(home);
        searchRequestList.add(0, home);

        ArrayList<SearchTask> searchTasks = new ArrayList<>();
        for (SourceBean bean : searchRequestList) {
            if (!bean.isSearchable()) {
                continue;
            }
            if (mCheckSources != null && !mCheckSources.containsKey(bean.getKey())) {
                continue;
            }
            searchTasks.add(new SearchTask(bean.getKey(), searchTitle, currentSearchToken, isBlockingSearchSource(bean)));
        }
        if (searchTasks.size() <= 0) {
            ToastUtil.error(mContext, "没有指定搜索源");
            showEmpty();
            return;
        }
        for (SearchTask task : searchTasks) {
            pendingSearchKeys.add(task.sourceKey);
        }
        allRunCount.set(searchTasks.size());
        searchExecutorService = createSearchExecutor();
        searchTimeoutExecutor = Executors.newSingleThreadScheduledExecutor();
        startFastSearchTasks(searchTasks);
        waitingSearchTasks.addAll(searchTasks);
        startNextSearchBatch(currentSearchToken);
    }

    private boolean matchSearchResult(String name, String searchTitle) {
        if (TextUtils.isEmpty(name) || TextUtils.isEmpty(searchTitle)) return false;
        String lowerName = name.toLowerCase(java.util.Locale.ROOT);
        String[] arr = searchTitle.trim().toLowerCase(java.util.Locale.ROOT).split("\\s+");
        int matchNum = 0;
        for (String one : arr) {
            if (!one.isEmpty() && lowerName.contains(one)) matchNum++;
        }
        return arr.length > 0 && matchNum == arr.length;
    }

    private void searchData(AbsXml absXml) {
        if (!isCurrentSearchResult(absXml)) {
            return;
        }
        String sourceKey = absXml == null ? "" : absXml.sourceKey;
        boolean finished = markSearchFinished(sourceKey, absXml.searchToken);
        if (finished) {
            releaseSearchSlotAndStartNext(sourceKey, absXml.searchToken);
        }
        // 超时/取消后到的结果不丢弃，仍展示（每个源只展示一次）
        if (!TextUtils.isEmpty(sourceKey) && shownSearchKeys.add(sourceKey)) {
            if (absXml != null && absXml.movie != null && absXml.movie.videoList != null && absXml.movie.videoList.size() > 0) {
                List<Movie.Video> data = new ArrayList<>();
                List<Movie.Video> deduped = com.github.tvbox.osc.util.SearchResultDeduper.dedupeVideos(absXml.movie.videoList);
                for (Movie.Video video : deduped) {
                    if (!com.github.tvbox.osc.util.VodPlayData.isValidSearchVideo(video)) continue;
                    if (!matchSearchResult(video.name, searchTitle)) continue;
                    if (data.size() >= MAX_RESULT_PER_SOURCE) break;
                    if (searchAdapter.getData().size() + data.size() >= MAX_TOTAL_RESULT) break;
                    data.add(video);
                }
                if (!data.isEmpty()) {
                    final List<Movie.Video> batch = new ArrayList<>(data);
                    runWhenGridIdle(mGridView, absXml.searchToken, new Runnable() {
                        @Override
                        public void run() {
                            if (searchAdapter.getData().size() > 0) {
                                searchAdapter.addData(batch);
                            } else {
                                showSuccess();
                                mGridView.setVisibility(View.VISIBLE);
                                searchAdapter.setNewData(batch);
                            }
                        }
                    });
                }
            }
        }
        if (finished) {
            finishSearchIfDone();
        }
    }

    private long lastDetailLaunchAtMs = 0L;

    private void runWhenGridIdle(final TvRecyclerView rv, final String token, final Runnable action) {
        if (action == null) return;
        if (rv == null) {
            if (!isFinishing() && !isDestroyed() && isCurrentSearchToken(token)) {
                action.run();
            }
            return;
        }
        if (rv.isComputingLayout()) {
            rv.post(new Runnable() {
                @Override
                public void run() {
                    runWhenGridIdle(rv, token, action);
                }
            });
            return;
        }
        if (!isFinishing() && !isDestroyed() && isCurrentSearchToken(token)) {
            action.run();
        }
    }

    private void scheduleSearchAdvance(final String sourceKey, final String searchToken) {
        if (searchTimeoutExecutor == null || searchTimeoutExecutor.isShutdown()) return;
        try {
            searchTimeoutExecutor.schedule(new Runnable() {
                @Override
                public void run() {
                    if (!isCurrentSearchToken(searchToken)) return;
                    if (isSearchPending(sourceKey, searchToken) && releaseSearchSlot(sourceKey, searchToken)) {
                        startNextSearchTask(searchToken);
                    }
                }
            }, SEARCH_NEXT_BATCH_SECONDS, TimeUnit.SECONDS);
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
        }
    }

    private void scheduleSearchTimeout(final String sourceKey, final String searchToken) {
        if (searchTimeoutExecutor == null || searchTimeoutExecutor.isShutdown()) return;
        try {
            searchTimeoutExecutor.schedule(new Runnable() {
                @Override
                public void run() {
                    if (!isCurrentSearchToken(searchToken)) return;
                    if (markSearchFinished(sourceKey, searchToken)) {
                        releaseSearchSlotAndStartNext(sourceKey, searchToken);
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                finishSearchIfDone();
                            }
                        });
                    }
                }
            }, SEARCH_SITE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
        }
    }

    private boolean submitSearchTask(SearchTask task) {
        if (!isSearchPending(task.sourceKey, task.searchToken)) return false;
        if (searchExecutorService == null || searchExecutorService.isShutdown()) return false;
        try {
            searchExecutorService.execute(task);
        } catch (RejectedExecutionException e) {
            return false;
        }
        inFlightSearchCount.incrementAndGet();
        scheduleSearchAdvance(task.sourceKey, task.searchToken);
        return true;
    }

    private ExecutorService createSearchExecutor() {
        // corePoolSize 设为上限并允许超时回收，避免无界队列下永远只开 4 线程导致排队饥饿
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                SEARCH_MAX_THREAD_COUNT, SEARCH_MAX_THREAD_COUNT,
                30L, TimeUnit.SECONDS, new LinkedBlockingQueue<Runnable>());
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    private void startNextSearchBatch(String searchToken) {
        for (int i = 0; i < SEARCH_THREAD_COUNT; i++) {
            if (!startNextSearchTask(searchToken)) {
                return;
            }
        }
    }

    private boolean startNextSearchTask(String searchToken) {
        if (!isCurrentSearchToken(searchToken)) return false;
        // 在途任务数达到并发上限时不再加塞，等待已有任务完成/超时释放槽位
        if (inFlightSearchCount.get() >= SEARCH_THREAD_COUNT) return false;
        SearchTask task = takeNextSearchTask(searchToken);
        if (task == null) {
            return false;
        }
        if (!submitSearchTask(task)) {
            startedSearchKeys.remove(task.sourceKey);
            synchronized (waitingSearchTasks) {
                waitingSearchTasks.add(0, task);
            }
            return false;
        }
        return true;
    }

    private SearchTask takeNextSearchTask(String searchToken) {
        synchronized (waitingSearchTasks) {
            while (!waitingSearchTasks.isEmpty()) {
                SearchTask task = waitingSearchTasks.remove(0);
                if (!isSearchPending(task.sourceKey, searchToken) || !startedSearchKeys.add(task.sourceKey)) {
                    continue;
                }
                return task;
            }
        }
        return null;
    }

    private void resumePausedSearches() {
        if (!searchPaused) {
            return;
        }
        searchPaused = false;
        List<String> sourceKeys = getPendingSearchKeys();
        if (sourceKeys.isEmpty()) {
            finishSearchIfDone();
            return;
        }
        currentSearchToken = String.valueOf(searchTokenSeq.incrementAndGet());
        waitingSearchTasks.clear();
        startedSearchKeys.clear();
        releasedSearchKeys.clear();
        inFlightSearchCount.set(0);
        for (String sourceKey : sourceKeys) {
            SourceBean bean = ApiConfig.get().getSource(sourceKey);
            waitingSearchTasks.add(new SearchTask(sourceKey, searchTitle, currentSearchToken, isBlockingSearchSource(bean)));
        }
        if (searchExecutorService == null || searchExecutorService.isShutdown()) {
            searchExecutorService = createSearchExecutor();
        }
        if (searchTimeoutExecutor == null || searchTimeoutExecutor.isShutdown()) {
            searchTimeoutExecutor = Executors.newSingleThreadScheduledExecutor();
        }
        startNextSearchBatch(currentSearchToken);
    }

    private void pauseSearchTasks() {
        try {
            if (searchExecutorService != null) {
                searchExecutorService.shutdownNow();
                searchExecutorService = null;
                JsLoader.stopAll();
            }
            if (searchTimeoutExecutor != null) {
                searchTimeoutExecutor.shutdownNow();
                searchTimeoutExecutor = null;
            }
            searchPaused = allRunCount.get() > 0;
            if (searchPaused) {
                cancel();
                currentSearchToken = "";
            }
        } catch (Throwable th) {
            th.printStackTrace();
        }
    }

    private boolean isCurrentSearchResult(AbsXml absXml) {
        return absXml != null && isCurrentSearchToken(absXml.searchToken);
    }

    private boolean isCurrentSearchToken(String searchToken) {
        return !TextUtils.isEmpty(searchToken) && searchToken.equals(currentSearchToken);
    }

    private boolean markSearchFinished(String sourceKey, String searchToken) {
        if (!isCurrentSearchToken(searchToken)) return false;
        synchronized (pendingSearchKeys) {
            if (TextUtils.isEmpty(sourceKey)) {
                return false;
            }
            if (!pendingSearchKeys.remove(sourceKey)) {
                return false;
            }
            allRunCount.set(pendingSearchKeys.size());
            return true;
        }
    }

    private boolean releaseSearchSlot(String sourceKey, String searchToken) {
        if (!isCurrentSearchToken(searchToken) || TextUtils.isEmpty(sourceKey)) return false;
        if (!startedSearchKeys.contains(sourceKey)) return false;
        if (releasedSearchKeys.add(sourceKey)) {
            int remaining = inFlightSearchCount.decrementAndGet();
            if (remaining < 0) {
                inFlightSearchCount.compareAndSet(remaining, 0);
            }
            return true;
        }
        return false;
    }

    private void releaseSearchSlotAndStartNext(String sourceKey, String searchToken) {
        if (releaseSearchSlot(sourceKey, searchToken)) {
            startNextSearchTask(searchToken);
        }
    }

    private boolean isSearchPending(String sourceKey, String searchToken) {
        if (!isCurrentSearchToken(searchToken) || TextUtils.isEmpty(sourceKey)) return false;
        synchronized (pendingSearchKeys) {
            return pendingSearchKeys.contains(sourceKey);
        }
    }

    private boolean isBlockingSearchSource(SourceBean bean) {
        return bean == null || bean.getType() == 3;
    }

    private void startFastSearchTasks(List<SearchTask> tasks) {
        for (SearchTask task : tasks) {
            if (task.blocking) {
                continue;
            }
            if (startedSearchKeys.add(task.sourceKey)) {
                submitDirectSearchTask(task);
            }
        }
    }

    private void submitDirectSearchTask(SearchTask task) {
        if (!isSearchPending(task.sourceKey, task.searchToken)) return;
        scheduleSearchTimeout(task.sourceKey, task.searchToken);
        try {
            sourceViewModel.getSearch(task.sourceKey, task.title, task.searchToken);
        } catch (Throwable th) {
            th.printStackTrace();
            if (markSearchFinished(task.sourceKey, task.searchToken)) {
                finishSearchIfDone();
            }
        }
    }

    private List<String> getPendingSearchKeys() {
        synchronized (pendingSearchKeys) {
            return new ArrayList<>(pendingSearchKeys);
        }
    }

    private void showSearchEmpty() {
        String word = etSearch.getText().toString().trim();
        String body = TextUtils.isEmpty(word)
                ? "换个关键词再试一次"
                : String.format("换个关键词，或为「%s」搜索更多来源", word);
        EmptyCallback.bind(mContext, "没有找到相关影片", body, "搜索更多来源", "修改关键词",
                new EmptyCallback.EmptyActionListener() {
                    @Override
                    public void onPrimary() {
                        startSearch(etSearch.getText().toString().trim());
                    }

                    @Override
                    public void onSecondary() {
                        etSearch.requestFocus();
                    }
                });
        showEmpty();
    }

    private void finishSearchIfDone() {
        if (allRunCount.get() > 0) return;
        searchPaused = false;
        runWhenGridIdle(mGridView, currentSearchToken, new Runnable() {
            @Override
            public void run() {
                if (searchAdapter.getData().size() <= 0) {
                    showSearchEmpty();
                }
            }
        });
        cancel();
        if (searchTimeoutExecutor != null) {
            searchTimeoutExecutor.shutdownNow();
            searchTimeoutExecutor = null;
        }
        // 回收搜索线程池，避免卡死的 JS 源线程跨搜索泄漏
        if (searchExecutorService != null) {
            searchExecutorService.shutdownNow();
            searchExecutorService = null;
            JsLoader.stopAll();
        }
    }

    private class SearchTask implements Runnable {
        private final String sourceKey;
        private final String title;
        private final String searchToken;
        private final boolean blocking;

        private SearchTask(String sourceKey, String title, String searchToken, boolean blocking) {
            this.sourceKey = sourceKey;
            this.title = title;
            this.searchToken = searchToken;
            this.blocking = blocking;
        }

        @Override
        public void run() {
            if (!isSearchPending(sourceKey, searchToken)) return;
            // 在任务真正获得线程开始执行时才启动单站超时计时，避免排队时假超时
            scheduleSearchTimeout(sourceKey, searchToken);
            try {
                sourceViewModel.getSearch(sourceKey, title, searchToken);
            } catch (Throwable th) {
                th.printStackTrace();
                if (markSearchFinished(sourceKey, searchToken)) {
                    releaseSearchSlotAndStartNext(sourceKey, searchToken);
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            finishSearchIfDone();
                        }
                    });
                }
            }
        }
    }


    private void cancel() {
        OkGo.getInstance().cancelTag("search");
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        try {
            if (remoteDialog != null && remoteDialog.isShowing()) {
                remoteDialog.dismiss();
            }
            remoteDialog = null;
            if (mSearchCheckboxDialog != null && mSearchCheckboxDialog.isShowing()) {
                mSearchCheckboxDialog.dismiss();
            }
            mSearchCheckboxDialog = null;
        } catch (Throwable ignored) {
        }
        cancel();
        OkGo.getInstance().cancelTag("search_rec");
        OkGo.getInstance().cancelTag("search_trending");
        OkGo.getInstance().cancelTag("search_hot");
        if (hots == null || hots.isEmpty()) {
            hotWordsRequested = false;
        }
        try {
            if (searchExecutorService != null) {
                searchExecutorService.shutdownNow();
                searchExecutorService = null;
                JsLoader.stopAll();
            }
            if (searchTimeoutExecutor != null) {
                searchTimeoutExecutor.shutdownNow();
                searchTimeoutExecutor = null;
            }
        } catch (Throwable th) {
            th.printStackTrace();
        }
        EventBus.getDefault().unregister(this);
    }

    private void launchVoiceSearch() {
        try {
            Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            intent.putExtra(RecognizerIntent.EXTRA_PROMPT, "请说出片名或演员");
            startActivityForResult(intent, REQUEST_VOICE_SEARCH);
        } catch (Throwable th) {
            ToastUtil.error(mContext, "当前设备不支持语音搜索");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_VOICE_SEARCH && resultCode == Activity.RESULT_OK && data != null) {
            ArrayList<String> results = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
            if (results != null) {
                for (String candidate : results) {
                    if (candidate != null) {
                        String spoken = candidate.trim();
                        if (!spoken.isEmpty()) {
                            if (etSearch != null) {
                                etSearch.setText(spoken);
                                etSearch.setSelection(spoken.length());
                            }
                            startSearch(spoken);
                            break;
                        }
                    }
                }
            }
        }
    }

    private void hiddenImm()
    {
        InputMethodManager imm = (InputMethodManager) mContext.getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.hideSoftInputFromWindow(etSearch.getWindowToken(), 0);
        }
    }
}
