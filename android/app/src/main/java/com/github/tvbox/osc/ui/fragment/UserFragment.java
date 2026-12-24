package com.github.tvbox.osc.ui.fragment;

import android.annotation.SuppressLint;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.lifecycle.Observer;
import androidx.lifecycle.ViewModelProvider;

import com.chad.library.adapter.base.BaseQuickAdapter;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.base.BaseLazyFragment;
import com.github.tvbox.osc.bean.Movie;
import com.github.tvbox.osc.bean.SourceBean;
import com.github.tvbox.osc.bean.VodInfo;
import com.github.tvbox.osc.cache.RoomDataManger;
import com.github.tvbox.osc.event.ServerEvent;
import com.github.tvbox.osc.ui.activity.DetailActivity;
import com.github.tvbox.osc.ui.activity.FastSearchActivity;
import com.github.tvbox.osc.ui.activity.HomeActivity;
import com.github.tvbox.osc.ui.activity.SearchActivity;
import com.github.tvbox.osc.ui.adapter.HomeContinueAdapter;
import com.github.tvbox.osc.ui.adapter.HomeHotVodAdapter;
import com.github.tvbox.osc.util.AmbientBackdropHelper;
import com.github.tvbox.osc.util.FastClickCheckUtil;
import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.util.ImgUtil;
import com.github.tvbox.osc.util.MotionHelper;
import com.github.tvbox.osc.util.ToastUtil;
import com.github.tvbox.osc.util.UA;
import com.github.tvbox.osc.viewmodel.SourceViewModel;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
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
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import me.jessyan.autosize.utils.AutoSizeUtils;

/**
 * 首页（90/10 影院黑曜石 + Ponyo 品牌）：
 * - 离屏模糊氛围背景 + 右侧完整 2:3 竖海报 + 动态径向光晕
 * - 货架 1：继续观看（左 2:3 小竖海报 + 右片名/进度条，空时自动隐藏）
 * - 货架 2：精选推荐（干净 2:3 竖海报，标题与评分位于海报下方）
 */
public class UserFragment extends BaseLazyFragment {
    private ImageView ivHomeBackdrop;
    private View heroPosterAura;
    private ImageView ivHeroPoster;
    private TextView tvHeroEyebrow;
    private TextView tvHeroTitle;
    private TextView tvHeroMeta;
    private TextView tvHeroDesc;
    private TextView btnHeroPlay;
    private TextView btnHeroDetail;

    private View continueSection;
    private TvRecyclerView rvContinueList;
    private HomeContinueAdapter continueAdapter;

    private TextView tvFeaturedHeading;
    private TextView tvFeaturedIndex;
    private View btnHomeContinuePill;
    private TextView tvHomeContinueText;
    private android.widget.ProgressBar pbHomeContinue;
    private TvRecyclerView tvHotList;
    private HomeHotVodAdapter homeHotVodAdapter;

    private final List<Movie.Video> continueHistoryList = new ArrayList<>();
    private int continueHistoryIdx = 0;
    private Movie.Video latestContinueVod;

    private List<Movie.Video> homeSourceRec;
    private SourceViewModel sourceViewModel;
    private Movie.Video currentHeroVod;
    private boolean heroIsContinue;
    private ImgUtil.Style style;
    private Boolean lastRecStyle;

    private final ExecutorService historyExecutor = Executors.newSingleThreadExecutor();
    private final Handler heroHandler = new Handler(Looper.getMainLooper());
    private Runnable pendingHeroRunnable;

    public static UserFragment newInstance() {
        return new UserFragment();
    }

    public static UserFragment newInstance(List<Movie.Video> recVod) {
        return new UserFragment().setArguments(recVod);
    }

    public UserFragment setArguments(List<Movie.Video> recVod) {
        this.homeSourceRec = recVod;
        return this;
    }

    public void notifyHotVodChanged() {
        if (homeHotVodAdapter != null) {
            homeHotVodAdapter.notifyDataSetChanged();
        }
        if (continueAdapter != null) {
            continueAdapter.notifyDataSetChanged();
        }
    }

    public boolean canScrollHotListUp() {
        View scroll = getView() == null ? null : getView().findViewById(R.id.homeScroll);
        return (scroll != null && scroll.canScrollVertically(-1))
                || (tvHotList != null && tvHotList.canScrollVertically(-1));
    }

    public void scrollHotListToTop() {
        View scroll = getView() == null ? null : getView().findViewById(R.id.homeScroll);
        if (scroll != null) {
            scroll.scrollTo(0, 0);
        }
        if (tvHotList != null) {
            tvHotList.scrollToPosition(0);
        }
    }

    public void updateHotVodData(List<Movie.Video> list) {
        if (homeHotVodAdapter != null && list != null) {
            homeHotVodAdapter.setNewData(list);
            if (currentHeroVod == null && !list.isEmpty()) {
                bindHeroImmediate(list.get(0), false);
            }
        }
    }

    @Override
    protected int getLayoutResID() {
        return R.layout.fragment_user;
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        TvRecyclerView hotList = view.findViewById(R.id.tvHotList);
        if (hotList != null) {
            hotList.setNestedScrollingEnabled(false);
            if (hotList.getLayoutManager() == null) {
                hotList.setLayoutManager(new V7GridLayoutManager(mContext, 6));
            }
        }
        androidx.core.widget.NestedScrollView homeScroll = view.findViewById(R.id.homeScroll);
        if (homeScroll != null) {
            homeScroll.setOnScrollChangeListener((androidx.core.widget.NestedScrollView.OnScrollChangeListener)
                    (v, scrollX, scrollY, oldScrollX, oldScrollY) -> {
                        if (getActivity() instanceof HomeActivity) {
                            ((HomeActivity) getActivity()).setTopBarScrolled(scrollY > 12);
                        }
                    });
        }
        TvRecyclerView contList = view.findViewById(R.id.rvContinueList);
        if (contList != null && contList.getLayoutManager() == null) {
            contList.setLayoutManager(new V7LinearLayoutManager(mContext, V7LinearLayoutManager.HORIZONTAL, false));
        }
    }

    @Override
    protected void onFragmentResume() {
        super.onFragmentResume();
        if (tvHotList != null && !(tvHotList.getLayoutManager() instanceof V7GridLayoutManager)) {
            tvHotList.setVisibility(View.VISIBLE);
            tvHotList.setHasFixedSize(true);
            tvHotList.setLayoutManager(new V7GridLayoutManager(this.mContext, 6));
        }
        refreshContinueWatchingShelf();
    }

    private void refreshContinueWatchingShelf() {
        if (historyExecutor.isShutdown()) return;
        historyExecutor.execute(() -> {
            List<VodInfo> allVodRecord = null;
            try {
                allVodRecord = RoomDataManger.getAllVodRecord(12);
            } catch (Throwable ignored) {
            }
            final List<Movie.Video> contList = new ArrayList<>();
            if (allVodRecord != null) {
                for (VodInfo vodInfo : allVodRecord) {
                    if (vodInfo == null || TextUtils.isEmpty(vodInfo.name)) continue;
                    Movie.Video vod = new Movie.Video();
                    vod.id = vodInfo.id;
                    vod.sourceKey = vodInfo.sourceKey;
                    vod.name = vodInfo.name;
                    vod.pic = vodInfo.pic;
                    vod.note = (!TextUtils.isEmpty(vodInfo.playNote))
                            ? "继续 " + vodInfo.playNote
                            : "上次观看";
                    vod.tag = resolveHistoryProgressTag(vodInfo);
                    contList.add(vod);
                }
            }
            if (mActivity == null) return;
            mActivity.runOnUiThread(() -> {
                if (!isAdded()) return;
                continueHistoryList.clear();
                continueHistoryList.addAll(contList);
                if (continueHistoryIdx >= continueHistoryList.size()) {
                    continueHistoryIdx = 0;
                }
                boolean hasHistory = !continueHistoryList.isEmpty();
                latestContinueVod = hasHistory ? continueHistoryList.get(continueHistoryIdx) : null;
                updateContinuePillUI();
                if (continueSection != null) {
                    continueSection.setVisibility(View.GONE);
                }
                if (currentHeroVod == null && homeHotVodAdapter != null && !homeHotVodAdapter.getData().isEmpty()) {
                    bindHeroImmediate(homeHotVodAdapter.getData().get(0), false);
                }
            });
        });
    }

    private String resolveHistoryProgressTag(VodInfo vodInfo) {
        if (vodInfo == null || vodInfo.playIndex < 0) return "";
        try {
            if (vodInfo.seriesMap != null && vodInfo.playFlag != null) {
                List<VodInfo.VodSeries> list = vodInfo.seriesMap.get(vodInfo.playFlag);
                if (list != null && !list.isEmpty()) {
                    int pct = Math.max(5, Math.min(100, (int) (((vodInfo.playIndex + 1L) * 100L) / list.size())));
                    return String.valueOf(pct);
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private void updateContinuePillUI() {
        if (btnHomeContinuePill == null) return;
        if (latestContinueVod == null || continueHistoryList.isEmpty()) {
            btnHomeContinuePill.setVisibility(View.GONE);
            return;
        }
        String note = latestContinueVod.note == null ? "" : latestContinueVod.note.replaceFirst("^继续\\s*", "").trim();
        String label = TextUtils.isEmpty(note)
                ? latestContinueVod.name
                : (latestContinueVod.name + "  ·  " + note);
        if (tvHomeContinueText != null) {
            tvHomeContinueText.setText(label);
        }
        if (pbHomeContinue != null) {
            int progress = 0;
            try {
                if (!TextUtils.isEmpty(latestContinueVod.tag)) {
                    progress = Integer.parseInt(latestContinueVod.tag);
                }
            } catch (NumberFormatException ignored) {
            }
            if (progress > 0) {
                pbHomeContinue.setVisibility(View.VISIBLE);
                pbHomeContinue.setProgress(Math.max(5, Math.min(100, progress)));
            } else {
                pbHomeContinue.setVisibility(View.GONE);
            }
            try {
                if (!TextUtils.isEmpty(latestContinueVod.tag)) {
                    progress = Math.max(8, Math.min(100, Integer.parseInt(latestContinueVod.tag)));
                }
            } catch (NumberFormatException ignored) {
            }
            pbHomeContinue.setProgress(progress);
        }
        btnHomeContinuePill.setVisibility(View.VISIBLE);
    }

    @Override
    protected void init() {
        EventBus.getDefault().register(this);
        sourceViewModel = new ViewModelProvider(this).get(SourceViewModel.class);

        ivHomeBackdrop = findViewById(R.id.ivHomeBackdrop);
        heroPosterAura = findViewById(R.id.heroPosterAura);
        ivHeroPoster = findViewById(R.id.ivHeroPoster);
        tvHeroEyebrow = findViewById(R.id.tvHeroEyebrow);
        tvHeroTitle = findViewById(R.id.tvHeroTitle);
        tvHeroMeta = findViewById(R.id.tvHeroMeta);
        tvHeroDesc = findViewById(R.id.tvHeroDesc);
        btnHeroPlay = findViewById(R.id.btnHeroPlay);
        btnHeroDetail = findViewById(R.id.btnHeroDetail);
        continueSection = findViewById(R.id.continueSection);
        rvContinueList = findViewById(R.id.rvContinueList);
        tvFeaturedHeading = findViewById(R.id.tvFeaturedHeading);
        tvFeaturedIndex = findViewById(R.id.tvFeaturedIndex);
        btnHomeContinuePill = findViewById(R.id.btnHomeContinuePill);
        tvHomeContinueText = findViewById(R.id.tvHomeContinueText);
        pbHomeContinue = findViewById(R.id.pbHomeContinue);
        tvHotList = findViewById(R.id.tvHotList);

        if (btnHomeContinuePill != null) {
            btnHomeContinuePill.setOnFocusChangeListener((v, hasFocus) -> {
                MotionHelper.applyFocusScale(v, hasFocus);
                if (hasFocus && latestContinueVod != null) {
                    if (getActivity() instanceof HomeActivity) {
                        ((HomeActivity) getActivity()).showPonyoReview();
                    }
                }
            });
            btnHomeContinuePill.setOnClickListener(v -> {
                FastClickCheckUtil.check(v);
                if (latestContinueVod != null) {
                    openVideo(latestContinueVod, true);
                }
            });
            btnHomeContinuePill.setOnKeyListener((v, keyCode, event) -> {
                if (event.getAction() != android.view.KeyEvent.ACTION_DOWN) return false;
                if (continueHistoryList.size() > 1) {
                    if (keyCode == android.view.KeyEvent.KEYCODE_DPAD_RIGHT) {
                        continueHistoryIdx = (continueHistoryIdx + 1) % continueHistoryList.size();
                        latestContinueVod = continueHistoryList.get(continueHistoryIdx);
                        updateContinuePillUI();
                        return true;
                    }
                    if (keyCode == android.view.KeyEvent.KEYCODE_DPAD_LEFT) {
                        continueHistoryIdx = (continueHistoryIdx - 1 + continueHistoryList.size()) % continueHistoryList.size();
                        latestContinueVod = continueHistoryList.get(continueHistoryIdx);
                        updateContinuePillUI();
                        return true;
                    }
                }
                return false;
            });
        }

        View.OnFocusChangeListener heroBtnFocus = (v, hasFocus) -> {
            MotionHelper.applyFocusScale(v, hasFocus);
            if (hasFocus && getActivity() instanceof HomeActivity) {
                ((HomeActivity) getActivity()).showPonyoReview();
            }
        };
        if (btnHeroPlay != null) {
            btnHeroPlay.setOnFocusChangeListener(heroBtnFocus);
            btnHeroPlay.setOnClickListener(v -> {
                FastClickCheckUtil.check(v);
                if (currentHeroVod != null) {
                    openVideo(currentHeroVod, heroIsContinue);
                }
            });
        }
        if (btnHeroDetail != null) {
            btnHeroDetail.setOnFocusChangeListener(heroBtnFocus);
            btnHeroDetail.setOnClickListener(v -> {
                FastClickCheckUtil.check(v);
                if (currentHeroVod != null) {
                    openVideo(currentHeroVod, false);
                }
            });
        }

        // Shelf 1: Continue Watching
        continueAdapter = new HomeContinueAdapter();
        continueAdapter.setOnItemClickListener((adapter, view, position) -> {
            Movie.Video vod = (Movie.Video) adapter.getItem(position);
            if (vod == null) return;
            if (HawkConfig.hotVodDelete && !TextUtils.isEmpty(vod.id)) {
                continueAdapter.remove(position);
                if (continueAdapter.getItemCount() == 0) {
                    HawkConfig.hotVodDelete = false;
                    if (continueSection != null) continueSection.setVisibility(View.GONE);
                }
                final String delSourceKey = vod.sourceKey;
                final String delVodId = vod.id;
                historyExecutor.execute(() -> {
                    VodInfo info = RoomDataManger.getVodInfo(delSourceKey, delVodId);
                    if (info != null) {
                        RoomDataManger.deleteVodRecord(delSourceKey, info);
                    }
                });
                ToastUtil.info(mContext, "已删除当前记录");
                return;
            }
            openVideo(vod, true);
        });
        continueAdapter.setOnItemLongClickListener((adapter, view, position) -> {
            HawkConfig.hotVodDelete = !HawkConfig.hotVodDelete;
            continueAdapter.notifyDataSetChanged();
            ToastUtil.info(mContext, HawkConfig.hotVodDelete
                    ? "已进入删除模式：点击记录删除，再次长按退出"
                    : "已退出删除模式");
            return true;
        });
        if (rvContinueList != null) {
            rvContinueList.setLayoutManager(new V7LinearLayoutManager(mContext, V7LinearLayoutManager.HORIZONTAL, false));
            rvContinueList.setOnItemListener(new TvRecyclerView.OnItemListener() {
                @Override
                public void onItemPreSelected(TvRecyclerView parent, View itemView, int position) {
                    MotionHelper.applyFocusScale(itemView, false);
                }

                @Override
                public void onItemSelected(TvRecyclerView parent, View itemView, int position) {
                    MotionHelper.applyFocusScale(itemView, true);
                    Movie.Video vod = continueAdapter.getItem(position);
                    if (vod != null) scheduleHeroUpdate(vod, true);
                }

                @Override
                public void onItemClick(TvRecyclerView parent, View itemView, int position) {
                }
            });
            rvContinueList.setAdapter(continueAdapter);
        }

        // Shelf 2: Featured Recommendations
        if (Hawk.get(HawkConfig.HOME_REC, HawkConfig.DEFAULT_HOME_REC) == 1 && homeSourceRec != null) {
            style = ImgUtil.initStyle();
        }
        String recLabel = (Hawk.get(HawkConfig.HOME_REC, HawkConfig.DEFAULT_HOME_REC) == 1 && homeSourceRec != null)
                ? "站点推荐" : "豆瓣热播";
        if (tvFeaturedHeading != null) {
            tvFeaturedHeading.setText("精选推荐");
        }
        homeHotVodAdapter = new HomeHotVodAdapter(style, recLabel);
        homeHotVodAdapter.setOnItemClickListener((adapter, view, position) -> {
            if (ApiConfig.get().getSourceBeanList().isEmpty()) return;
            Movie.Video vod = (Movie.Video) adapter.getItem(position);
            if (vod == null) return;
            if (Hawk.get(HawkConfig.HOME_REC, HawkConfig.DEFAULT_HOME_REC) == 1 && homeSourceRec != null && vod.action != null) {
                sourceViewModel.action(vod.sourceKey, vod.action);
                return;
            }
            openVideo(vod, false);
        });
        homeHotVodAdapter.setOnItemLongClickListener((adapter, view, position) -> {
            Movie.Video vod = (Movie.Video) adapter.getItem(position);
            if (vod == null) return false;
            Bundle bundle = new Bundle();
            bundle.putString("title", vod.name);
            jumpActivity(FastSearchActivity.class, bundle);
            return true;
        });
        if (tvHotList != null) {
            tvHotList.setOnInBorderKeyEventListener((direction, view) -> {
                if (direction == View.FOCUS_UP && btnHomeContinuePill != null
                        && btnHomeContinuePill.getVisibility() == View.VISIBLE) {
                    btnHomeContinuePill.requestFocus();
                    return true;
                }
                return false;
            });
            tvHotList.setOnItemListener(new TvRecyclerView.OnItemListener() {
                @Override
                public void onItemPreSelected(TvRecyclerView parent, View itemView, int position) {
                    MotionHelper.applyFocusScale(itemView, false);
                    if (itemView != null) {
                        View bar = itemView.findViewById(R.id.posterFocusBar);
                        if (bar != null) bar.setVisibility(View.INVISIBLE);
                        View frame = itemView.findViewById(R.id.mItemFrame);
                        if (frame != null) frame.animate().alpha(0.84f).setDuration(140L).start();
                    }
                }

                @Override
                public void onItemSelected(TvRecyclerView parent, View itemView, int position) {
                    MotionHelper.applyFocusScale(itemView, true);
                    if (itemView != null) {
                        View bar = itemView.findViewById(R.id.posterFocusBar);
                        if (bar != null) bar.setVisibility(View.VISIBLE);
                        View frame = itemView.findViewById(R.id.mItemFrame);
                        if (frame != null) frame.animate().alpha(1.0f).setDuration(140L).start();
                    }
                    updateFeaturedIndex(position);
                    if (position < 6) {
                        View scroll = getView() == null ? null : getView().findViewById(R.id.homeScroll);
                        if (scroll instanceof androidx.core.widget.NestedScrollView && scroll.getScrollY() > 0) {
                            ((androidx.core.widget.NestedScrollView) scroll).smoothScrollTo(0, 0);
                        }
                    }
                    Movie.Video vod = homeHotVodAdapter.getItem(position);
                    if (vod != null) scheduleHeroUpdate(vod, false);
                }

                @Override
                public void onItemClick(TvRecyclerView parent, View itemView, int position) {
                }
            });
            tvHotList.setAdapter(homeHotVodAdapter);
        }

        initHomeHotVod(homeHotVodAdapter);
        sourceViewModel.actionResult.observe(this, new Observer<JSONObject>() {
            @Override
            public void onChanged(JSONObject jsonObject) {
                if (jsonObject == null) return;
                String msg = jsonObject.optString("msg");
                if (!msg.isEmpty()) ToastUtil.info(getContext(), msg);
            }
        });
    }

    private void openVideo(Movie.Video vod, boolean fromContinue) {
        HawkConfig.hotVodDelete = false;
        if (getActivity() instanceof HomeActivity) {
            ((HomeActivity) getActivity()).showPonyoJump();
        }
        if (!TextUtils.isEmpty(vod.id)) {
            Bundle bundle = new Bundle();
            bundle.putString("id", vod.id);
            bundle.putString("sourceKey", vod.sourceKey);
            SourceBean sourceBean = ApiConfig.get().getSource(vod.sourceKey);
            if (sourceBean != null && !vod.id.startsWith("msearch:")) {
                bundle.putString("title", vod.name);
                bundle.putString("picture", vod.pic);
                jumpActivity(DetailActivity.class, bundle);
            } else {
                jumpSearch(vod);
            }
        } else {
            jumpSearch(vod);
        }
    }

    private void scheduleHeroUpdate(Movie.Video vod, boolean isContinue) {
        if (pendingHeroRunnable != null) {
            heroHandler.removeCallbacks(pendingHeroRunnable);
        }
        pendingHeroRunnable = () -> bindHeroImmediate(vod, isContinue);
        heroHandler.postDelayed(pendingHeroRunnable, 180);
    }

    private void bindHeroImmediate(Movie.Video vod, boolean isContinue) {
        if (!isAdded() || vod == null || getContext() == null) return;
        currentHeroVod = vod;
        heroIsContinue = isContinue;

        if (tvHeroEyebrow != null) {
            tvHeroEyebrow.setText(isContinue ? "继续观看" : "今日精选 · 豆瓣热播");
        }
        if (tvHeroTitle != null) {
            tvHeroTitle.setText(TextUtils.isEmpty(vod.name) ? "Ponyo TV" : vod.name);
        }
        if (tvHeroMeta != null) {
            String note = vod.note == null ? "" : vod.note.trim();
            String positive = com.github.tvbox.osc.util.PosterTextUtil.positiveScore(note);
            int gold = androidx.core.content.ContextCompat.getColor(getContext(), R.color.ponyo_gold);
            if (!TextUtils.isEmpty(positive)) {
                String scorePart = "★ " + positive;
                String metaText = scorePart + "     " + (isContinue ? "最近观看" : "今日精选");
                android.text.SpannableString ss = new android.text.SpannableString(metaText);
                ss.setSpan(new android.text.style.ForegroundColorSpan(gold),
                        0, scorePart.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                tvHeroMeta.setText(ss);
                tvHeroMeta.setVisibility(View.VISIBLE);
            } else if (!TextUtils.isEmpty(note) && !note.matches("^[0-9]+(\\.[0-9]+)?(\\s*分)?$")) {
                tvHeroMeta.setText(note);
                tvHeroMeta.setVisibility(View.VISIBLE);
            } else {
                tvHeroMeta.setText(isContinue ? "最近观看" : "今日精选");
                tvHeroMeta.setVisibility(View.VISIBLE);
            }
        }
        if (tvHeroDesc != null) {
            String realDesc = vod.type == null ? "" : vod.type.trim();
            if (TextUtils.isEmpty(realDesc) && !TextUtils.isEmpty(vod.des)) {
                realDesc = android.text.Html.fromHtml(vod.des).toString().replaceAll("\\s+", " ").trim();
            }
            if (TextUtils.isEmpty(realDesc)) {
                StringBuilder extra = new StringBuilder();
                if (!TextUtils.isEmpty(vod.director)) extra.append("导演：").append(vod.director.trim());
                if (!TextUtils.isEmpty(vod.actor)) {
                    if (extra.length() > 0) extra.append("   ·   ");
                    extra.append("主演：").append(vod.actor.trim());
                }
                realDesc = extra.toString();
            }
            if (!TextUtils.isEmpty(realDesc)) {
                tvHeroDesc.setText(realDesc);
                tvHeroDesc.setVisibility(View.VISIBLE);
            } else {
                tvHeroDesc.setText("");
                tvHeroDesc.setVisibility(View.GONE);
            }
        }
        if (btnHeroPlay != null) {
            btnHeroPlay.setText(isContinue ? "▶ 继续观看" : "▶ 立即播放");
        }

        if (ivHeroPoster != null) {
            int w = AutoSizeUtils.mm2px(getContext(), 920);
            int h = AutoSizeUtils.mm2px(getContext(), 540);
            String pic = vod.pic == null ? "" : vod.pic.trim();
            if (TextUtils.isEmpty(pic)) {
                ivHeroPoster.setImageDrawable(null);
            } else {
                ImgUtil.load(pic, ivHeroPoster, 0, w, h, vod.name);
            }
        }
        updateFeaturedIndex(currentIndexOfVod(vod));
        AmbientBackdropHelper.loadBackdropAndAura(getContext(), vod.pic, null, heroPosterAura);
    }

    private int currentIndexOfVod(Movie.Video vod) {
        if (homeHotVodAdapter == null || vod == null) return 0;
        List<Movie.Video> data = homeHotVodAdapter.getData();
        for (int i = 0; i < data.size(); i++) {
            Movie.Video item = data.get(i);
            if (item == vod || (!TextUtils.isEmpty(vod.name) && vod.name.equals(item.name))) {
                return i;
            }
        }
        return 0;
    }

    private void updateFeaturedIndex(int pos) {
        if (tvFeaturedIndex == null || homeHotVodAdapter == null) return;
        int total = homeHotVodAdapter.getData().size();
        if (total <= 0) {
            tvFeaturedIndex.setVisibility(View.GONE);
            return;
        }
        int clamped = Math.max(0, Math.min(total - 1, pos));
        tvFeaturedIndex.setText(String.format(java.util.Locale.US, "%02d / %02d", clamped + 1, total));
        tvFeaturedIndex.setVisibility(View.VISIBLE);
    }

    private void jumpSearch(Movie.Video vod) {
        Intent newIntent;
        if (Hawk.get(HawkConfig.FAST_SEARCH_MODE, true)) {
            newIntent = new Intent(mContext, FastSearchActivity.class);
        } else {
            newIntent = new Intent(mContext, SearchActivity.class);
        }
        newIntent.putExtra("title", vod.name);
        newIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        mActivity.startActivity(newIntent);
    }

    private void initHomeHotVod(HomeHotVodAdapter adapter) {
        if (Hawk.get(HawkConfig.HOME_REC, HawkConfig.DEFAULT_HOME_REC) == 1 && homeSourceRec != null) {
            adapter.setNewData(homeSourceRec);
            if (!homeSourceRec.isEmpty()) {
                bindHeroImmediate(homeSourceRec.get(0), false);
            }
            return;
        }
        setDouBanData(adapter);
    }

    private void setDouBanData(HomeHotVodAdapter adapter) {
        try {
            Calendar cal = Calendar.getInstance();
            int year = cal.get(Calendar.YEAR);
            int month = cal.get(Calendar.MONTH) + 1;
            int day = cal.get(Calendar.DATE);
            String today = String.format("%d%d%d", year, month, day);
            String requestDay = Hawk.get("home_hot_day", "");
            if (requestDay.equals(today)) {
                String json = Hawk.get("home_hot", "");
                if (!json.isEmpty()) {
                    ArrayList<Movie.Video> hotMovies = loadHots(json);
                    if (hotMovies != null && !hotMovies.isEmpty()) {
                        adapter.setNewData(hotMovies);
                        if (currentHeroVod == null) {
                            bindHeroImmediate(hotMovies.get(0), false);
                        }
                        return;
                    }
                }
            }
            String doubanUrl = "https://movie.douban.com/j/new_search_subjects?sort=U&range=0,10&tags=&playable=1&start=0&year_range=" + year + "," + year;
            OkGo.<String>get(doubanUrl)
                    .tag("douban_rec")
                    .headers("User-Agent", UA.randomOne())
                    .execute(new AbsCallback<String>() {
                        @Override
                        public void onSuccess(Response<String> response) {
                            String netJson = response.body();
                            Hawk.put("home_hot_day", today);
                            Hawk.put("home_hot", netJson);
                            ArrayList<Movie.Video> hotMovies = loadHots(netJson);
                            if (mActivity == null) return;
                            mActivity.runOnUiThread(() -> {
                                if (!isAdded()) return;
                                adapter.setNewData(hotMovies);
                                if (currentHeroVod == null && !hotMovies.isEmpty()) {
                                    bindHeroImmediate(hotMovies.get(0), false);
                                }
                            });
                        }

                        @Override
                        public String convertResponse(okhttp3.Response response) throws Throwable {
                            return response.body() != null ? response.body().string() : "";
                        }
                    });
        } catch (Throwable th) {
            th.printStackTrace();
        }
    }

    private ArrayList<Movie.Video> loadHots(String json) {
        ArrayList<Movie.Video> result = new ArrayList<>();
        try {
            JsonObject infoJson = new Gson().fromJson(json, JsonObject.class);
            JsonArray array = infoJson.getAsJsonArray("data");
            int limit = Math.min(array.size(), 25);
            for (int i = 0; i < limit; i++) {
                JsonElement ele = array.get(i);
                JsonObject obj = ele.getAsJsonObject();
                Movie.Video vod = new Movie.Video();
                vod.name = obj.get("title").getAsString();
                vod.note = obj.get("rate").getAsString();
                if (!vod.note.isEmpty()) vod.note += " 分";
                StringBuilder castLine = new StringBuilder();
                if (obj.has("directors") && obj.get("directors").isJsonArray()) {
                    JsonArray dirs = obj.getAsJsonArray("directors");
                    if (dirs.size() > 0 && !dirs.get(0).isJsonNull()) {
                        castLine.append("导演：").append(dirs.get(0).getAsString());
                    }
                }
                if (obj.has("casts") && obj.get("casts").isJsonArray()) {
                    JsonArray casts = obj.getAsJsonArray("casts");
                    int maxCast = Math.min(casts.size(), 3);
                    if (maxCast > 0) {
                        if (castLine.length() > 0) castLine.append("  ·  ");
                        castLine.append("主演：");
                        for (int c = 0; c < maxCast; c++) {
                            if (c > 0) castLine.append(" / ");
                            if (!casts.get(c).isJsonNull()) castLine.append(casts.get(c).getAsString());
                        }
                    }
                }
                vod.type = castLine.toString();
                vod.pic = obj.get("cover").getAsString()
                        + "@User-Agent=" + UA.randomOne()
                        + "@Referer=https://www.douban.com/";
                result.add(vod);
            }
        } catch (Throwable ignored) {
        }
        return result;
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void server(ServerEvent event) {
    }

    @Override
    public void onDestroy() {
        HawkConfig.hotVodDelete = false;
        heroHandler.removeCallbacksAndMessages(null);
        OkGo.getInstance().cancelTag("douban_rec");
        historyExecutor.shutdownNow();
        super.onDestroy();
        if (EventBus.getDefault().isRegistered(this)) {
            EventBus.getDefault().unregister(this);
        }
        if (tvHotList != null) {
            tvHotList.setAdapter(null);
            tvHotList = null;
        }
        if (rvContinueList != null) {
            rvContinueList.setAdapter(null);
            rvContinueList = null;
        }
        homeHotVodAdapter = null;
        continueAdapter = null;
    }
}
