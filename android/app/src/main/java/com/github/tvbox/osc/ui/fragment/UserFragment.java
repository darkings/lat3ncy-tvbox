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
    private TvRecyclerView tvHotList;
    private HomeHotVodAdapter homeHotVodAdapter;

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
        if (hotList != null && hotList.getLayoutManager() == null) {
            hotList.setLayoutManager(new V7LinearLayoutManager(mContext, V7LinearLayoutManager.HORIZONTAL, false));
        }
        TvRecyclerView contList = view.findViewById(R.id.rvContinueList);
        if (contList != null && contList.getLayoutManager() == null) {
            contList.setLayoutManager(new V7LinearLayoutManager(mContext, V7LinearLayoutManager.HORIZONTAL, false));
        }
    }

    @Override
    protected void onFragmentResume() {
        super.onFragmentResume();
        boolean recStyle = Hawk.get(HawkConfig.HOME_REC_STYLE, false);
        if (lastRecStyle == null || lastRecStyle != recStyle) {
            lastRecStyle = recStyle;
            if (tvHotList != null) {
                tvHotList.setVisibility(View.VISIBLE);
                if (recStyle) {
                    tvHotList.setHasFixedSize(true);
                    tvHotList.setLayoutManager(new V7GridLayoutManager(this.mContext, 6));
                } else {
                    tvHotList.setHasFixedSize(false);
                    tvHotList.setLayoutManager(new V7LinearLayoutManager(this.mContext, V7LinearLayoutManager.HORIZONTAL, false));
                }
            }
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
                    vod.tag = "48";
                    contList.add(vod);
                }
            }
            if (mActivity == null) return;
            mActivity.runOnUiThread(() -> {
                if (!isAdded() || continueAdapter == null || continueSection == null) return;
                continueAdapter.setNewData(contList);
                boolean hasHistory = !contList.isEmpty();
                continueSection.setVisibility(hasHistory ? View.VISIBLE : View.GONE);
                if (btnHeroPlay != null) {
                    btnHeroPlay.setNextFocusDownId(hasHistory ? R.id.rvContinueList : R.id.tvHotList);
                }
                if (btnHeroDetail != null) {
                    btnHeroDetail.setNextFocusDownId(hasHistory ? R.id.rvContinueList : R.id.tvHotList);
                }
                if (currentHeroVod == null) {
                    if (hasHistory) {
                        bindHeroImmediate(contList.get(0), true);
                    } else if (homeHotVodAdapter != null && !homeHotVodAdapter.getData().isEmpty()) {
                        bindHeroImmediate(homeHotVodAdapter.getData().get(0), false);
                    }
                }
            });
        });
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
        tvHotList = findViewById(R.id.tvHotList);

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
            tvHotList.setOnItemListener(new TvRecyclerView.OnItemListener() {
                @Override
                public void onItemPreSelected(TvRecyclerView parent, View itemView, int position) {
                    MotionHelper.applyFocusScale(itemView, false);
                }

                @Override
                public void onItemSelected(TvRecyclerView parent, View itemView, int position) {
                    MotionHelper.applyFocusScale(itemView, true);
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
            tvHeroEyebrow.setText(isContinue ? "继续观看" : "今日精选");
        }
        if (tvHeroTitle != null) {
            tvHeroTitle.setText(TextUtils.isEmpty(vod.name) ? "Ponyo TV" : vod.name);
        }
        if (tvHeroMeta != null) {
            String note = vod.note == null ? "" : vod.note.trim();
            if (!TextUtils.isEmpty(note)) {
                String positive = com.github.tvbox.osc.util.PosterTextUtil.positiveScore(note);
                if (!TextUtils.isEmpty(positive)) {
                    tvHeroMeta.setText("★ " + positive + "  ·  豆瓣热播");
                } else if (note.matches("^[0-9]+(\\.[0-9]+)?(\\s*分)?$")) {
                    tvHeroMeta.setText("豆瓣热播");
                } else {
                    tvHeroMeta.setText(note);
                }
            } else {
                tvHeroMeta.setText(isContinue ? "上次观看" : "高清精选");
            }
        }
        if (tvHeroDesc != null) {
            tvHeroDesc.setText(isContinue
                    ? "点击「继续观看」快速回到上次播放进度，或在下方探索更多精选内容。"
                    : "轻按确定键进入影片详情或全源极速检索，享受无干扰影院级大屏体验。");
        }
        if (btnHeroPlay != null) {
            btnHeroPlay.setText(isContinue ? "▶ 继续观看" : "▶ 立即播放");
        }

        if (ivHeroPoster != null) {
            int w = AutoSizeUtils.mm2px(getContext(), 198);
            int h = AutoSizeUtils.mm2px(getContext(), 297);
            int r = AutoSizeUtils.dp2px(getContext(), 16);
            String pic = vod.pic == null ? "" : vod.pic.trim();
            if (TextUtils.isEmpty(pic)) {
                ivHeroPoster.setImageDrawable(ImgUtil.createImagePlaceholderDrawable(w, h, r));
            } else {
                ImgUtil.load(pic, ivHeroPoster, r, w, h, vod.name);
            }
        }
        AmbientBackdropHelper.loadBackdropAndAura(getContext(), vod.pic, ivHomeBackdrop, heroPosterAura);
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
                            return response.body().string();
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
        historyExecutor.shutdownNow();
        super.onDestroy();
        EventBus.getDefault().unregister(this);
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
