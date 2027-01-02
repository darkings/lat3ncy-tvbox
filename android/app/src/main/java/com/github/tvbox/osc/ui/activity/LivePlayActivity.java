package com.github.tvbox.osc.ui.activity;

import static com.github.tvbox.osc.util.RegexUtils.getPattern;
import static xyz.doikki.videoplayer.util.PlayerUtils.safeTimeMs;

import android.Manifest;
import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.IntEvaluator;
import android.animation.ObjectAnimator;
import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.CountDownTimer;
import android.os.Handler;
import android.text.TextUtils;
import android.util.Base64;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.widget.ProgressBar;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.RelativeLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.core.view.animation.PathInterpolatorCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.chad.library.adapter.base.BaseQuickAdapter;
import com.github.catvod.crawler.Spider;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.base.App;
import com.github.tvbox.osc.base.BaseActivity;
import com.github.tvbox.osc.bean.Epginfo;
import com.github.tvbox.osc.bean.LiveChannelGroup;
import com.github.tvbox.osc.bean.LiveChannelItem;
import com.github.tvbox.osc.bean.LiveDayListGroup;
import com.github.tvbox.osc.bean.LiveEpgDate;
import com.github.tvbox.osc.bean.LivePlayerManager;
import com.github.tvbox.osc.bean.LiveSettingGroup;
import com.github.tvbox.osc.bean.LiveSettingItem;
import com.github.tvbox.osc.callback.ErrorCallback;
import com.github.tvbox.osc.callback.LoadingCallback;
import com.github.tvbox.osc.player.controller.LiveController;
import com.github.tvbox.osc.ui.adapter.LiveChannelGroupAdapter;
import com.github.tvbox.osc.ui.adapter.LiveChannelItemAdapter;
import com.github.tvbox.osc.ui.adapter.LiveEpgAdapter;
import com.github.tvbox.osc.ui.adapter.LiveEpgDateAdapter;
import com.github.tvbox.osc.ui.adapter.LiveSettingGroupAdapter;
import com.github.tvbox.osc.ui.adapter.LiveSettingItemAdapter;
import com.github.tvbox.osc.ui.adapter.MyEpgAdapter;
import com.github.tvbox.osc.ui.dialog.LivePasswordDialog;
import com.github.tvbox.osc.ui.tv.widget.ViewObj;
import com.github.tvbox.osc.util.DefaultConfig;
import com.github.tvbox.osc.util.EpgUtil;
import com.github.tvbox.osc.util.FastClickCheckUtil;
import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.util.LoadingIndicator;
import com.github.tvbox.osc.util.LOG;
import com.github.tvbox.osc.util.OkGoHelper;
import com.github.tvbox.osc.util.PlayerHelper;
import com.github.tvbox.osc.util.HistoryHelper;
import com.github.tvbox.osc.util.live.TxtSubscribe;
import com.google.gson.JsonArray;
import org.apache.commons.lang3.StringUtils;

import com.google.gson.JsonObject;
import com.lzy.okgo.OkGo;
import com.lzy.okgo.callback.AbsCallback;
import com.lzy.okgo.model.Response;
import com.orhanobut.hawk.Hawk;
import com.owen.tvrecyclerview.widget.TvRecyclerView;
import com.owen.tvrecyclerview.widget.V7LinearLayoutManager;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import java.io.IOException;
import java.io.StringReader;
import java.net.URLEncoder;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.Hashtable;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TimeZone;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

import xyz.doikki.videoplayer.exo.ExoMediaSourceHelper;
import xyz.doikki.videoplayer.player.VideoView;
import com.github.tvbox.osc.util.ToastUtil;

/**
 * @author pj567
 * @date :2021/1/12
 * @description:
 */
public class LivePlayActivity extends BaseActivity {
    private VideoView<xyz.doikki.videoplayer.player.AbstractPlayer> mVideoView;
    private View switchChannelSnapshotOverlay;
    private ImageView switchChannelSnapshotImage;
    private TextView tvChannelInfo;
    private TextView tvTime;
    private TextView tvNetSpeed;
    private TextView tvResolution;
    private TextView tvLiveChannelCount;
    private TextView tvLiveIslandSourceBadge;
    private TextView tvLiveBannerSource;
    private LinearLayout tvLeftChannelListLayout;
    private TvRecyclerView mChannelGroupView;
    private TvRecyclerView mLiveChannelView;
    private LiveChannelGroupAdapter liveChannelGroupAdapter;
    private LiveChannelItemAdapter liveChannelItemAdapter;

    private LinearLayout tvRightSettingLayout;
    private TvRecyclerView mSettingGroupView;
    private TvRecyclerView mSettingItemView;
    private LiveSettingGroupAdapter liveSettingGroupAdapter;
    private LiveSettingItemAdapter liveSettingItemAdapter;
    private List<LiveSettingGroup> liveSettingGroupList = new ArrayList<>();

    public static  int currentChannelGroupIndex = 0;
    private Handler mHandler = new Handler();
    private int resolutionInfoRetryCount = 0;
    private boolean resolutionInfoPending = false;
    private boolean exitingLivePlay = false;
    private boolean mUserPaused = false;
    private int mSnapshotGeneration = 0;
    private static final long EPG_LOAD_DELAY = 1200L;
    private static final int RESOLUTION_INFO_MAX_RETRY = 10;
    private static final long RESOLUTION_INFO_RETRY_DELAY = 300L;
    private static final long RESOLUTION_INFO_HIDE_DELAY = 3000L;
    public static final String DEFAULT_EPG_ADDRESS = "https://api.ponyo.fun/epg?ch={name}&date={date}";
    private final Runnable mLoadEpgRun = new Runnable() {
        @Override
        public void run() {
            if (channel_Name != null && liveEpgDateAdapter != null && liveEpgDateAdapter.getSelectedIndex() >= 0) {
                getEpg(new Date());
            }
        }
    };
    private boolean firstLiveEpgLoad = true;

    private List<LiveChannelGroup> liveChannelGroupList = new ArrayList<>();
    private int currentLiveChannelIndex = -1;
    private int currentLiveLookBackIndex = -1;
    private int currentLiveChangeSourceTimes = 0;
    private int liveAutoSwitchChannelCount = 0;
    private boolean allowLiveSwitchPlayer = true;
    // 当前频道是否已经成功出过画；出画后再报错只重开当前播放器，禁止切回 IJK
    private boolean liveHasStarted = false;
    private int liveSamePlayerReplayCount = 0;
    // L04/L05: 首帧超时、缓冲超时、滚动卡顿窗口
    private long mLastPlayingStartTime = 0;
    private int mRecentStallCount = 0;
    private long mStallWindowStart = 0;
    private static final long FIRST_FRAME_TIMEOUT_MS = 15000L;
    private static final long BUFFERING_TIMEOUT_MS = 14000L;
    private static final long STALL_WINDOW_MS = 60000L;
    private static final int STALL_WINDOW_MAX = 3;
    private LiveChannelItem currentLiveChannelItem = null;
    private String pendingLiveRefreshChannelName = null;
    private int pendingLiveRefreshSourceIndex = -1;
    private boolean refreshingLiveChannelList = false;
    private LivePlayerManager livePlayerManager = new LivePlayerManager();
    private final com.github.tvbox.osc.util.LiveRouteCooldown liveRouteCooldown = new com.github.tvbox.osc.util.LiveRouteCooldown();
    // 直播源自动降级标记：防止空源之间循环切换，成功出频道后由 initLiveState 重置
    private final java.util.Set<Integer> mAttemptedFallbackLiveSourceIndices = new java.util.HashSet<>();
    private ArrayList<Integer> channelGroupPasswordConfirmed = new ArrayList<>();

//EPG   by 龍
    private LiveChannelItem channel_Name = null;
    private static final int MAX_EPG_CACHE_ENTRIES = 80;
    private static final java.util.Map<String, ArrayList<Epginfo>> hsEpg = java.util.Collections.synchronizedMap(
            new java.util.LinkedHashMap<String, ArrayList<Epginfo>>(MAX_EPG_CACHE_ENTRIES, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, ArrayList<Epginfo>> eldest) {
                    return size() > MAX_EPG_CACHE_ENTRIES;
                }
            }
    );
    private CountDownTimer countDownTimer;
//    private CountDownTimer countDownTimerRightTop;
    private View ll_right_top_loading;
    /** 换台徽标缓冲调度：300ms 延迟显示，快速换台不闪图标 */
    private LoadingIndicator mChannelSwitchIndicator;
    /** 换台快照层缓冲调度 */
    private LoadingIndicator mSnapshotLoadingIndicator;
    private View ll_right_top_huikan;
    private View ll_right_top_status;
    private View divLoadEpg;
    private TextView tv_arrow;
    private LinearLayout divEpg;
    RelativeLayout ll_epg;
    TextView tv_channelnum;
    TextView tip_chname;
    TextView tip_epg1;
    TextView  tip_epg2;
    TextView tv_srcinfo;
    TextView tv_curepg_left;
    TextView tv_nextepg_left;
    private MyEpgAdapter myAdapter;
    private TextView tv_right_top_tipnetspeed;
    private TextView tv_right_top_channel_name;
    private TextView tv_right_top_epg_name;
    private TextView tv_right_top_type;
    private View iv_circle_bg;
    private TextView tv_shownum ;
    private TextView txtNoEpg ;
    private ImageView iv_back_bg;

    public String epgStringAddress ="";

    private TvRecyclerView mEpgDateGridView;
    private TvRecyclerView mRightEpgList;
    private LiveEpgDateAdapter liveEpgDateAdapter;
    private LiveEpgAdapter epgListAdapter;

    private List<LiveDayListGroup> liveDayList = new ArrayList<>();


    //laodao 7day replay
    public static SimpleDateFormat formatDate = new SimpleDateFormat("yyyy-MM-dd");
    public static SimpleDateFormat formatDate1 = new SimpleDateFormat("MM-dd");
    public static String day = formatDate.format(new Date());
    public static Date nowday = new Date();

    private boolean isSHIYI = false;
    private boolean isBack = false;
    private static String shiyi_time;//时移时间
    private static int shiyi_time_c;//时移时间差值
    public static String playUrl;
    //kenson
    private View liveLogoBadgeContainer;
    private View vLiveProgDivider;
    private TextView tvBannerCurrentProgram;
    private View tvEpgDotSep;
    private ImageView imgLiveIcon;
    private FrameLayout liveIconNullBg;
    private TextView liveIconNullText;
    private String lastLoadedLogoChannel = "";
    private boolean hasLoadedChannelLogo = false;
    private com.bumptech.glide.request.target.Target<android.graphics.drawable.Drawable> activeLogoTarget;
    SimpleDateFormat timeFormat = new SimpleDateFormat("yyyy-MM-dd");
    private View backcontroller;
    private CountDownTimer countDownTimer3;
    private int getPlayButtonSizePx() {
        int h = (mVideoView != null && mVideoView.getHeight() > 0)
                ? mVideoView.getHeight()
                : getResources().getDisplayMetrics().heightPixels;
        return Math.max(48, h / 7);
    }
    private TextView tv_currentpos;
    private TextView tv_duration;
    private SeekBar sBar;
    private View iv_playpause;
    private View iv_play;
    private  boolean show = false;
    private static final int postTimeout = 6000;

    // 遥控器数字键输入的要切换的频道号码
    private int selectedChannelNumber = 0;
    private TextView tvSelectedChannel;


    @Override
    protected int getLayoutResID() {
        return R.layout.activity_live_play;
    }

    @Override
    protected void init() {
        epgStringAddress = getConfiguredEpgAddress();

        setLoadSir(findViewById(R.id.live_root));
        LoadingCallback.bindRetry(this, new Runnable() {
            @Override
            public void run() {
                retryLiveConfigLoad();
            }
        });
        mVideoView = findViewById(R.id.mVideoView);
        if (mVideoView != null) {
            mVideoView.setEnableAudioFocus(false);
        }
        switchChannelSnapshotOverlay = findViewById(R.id.switchChannelSnapshotOverlay);
        switchChannelSnapshotImage = findViewById(R.id.switchChannelSnapshotImage);
        // 换台快照层缓冲：300ms 延迟 + reduced-motion 自动静态降级
        ProgressBar snapshotLoading = findViewById(R.id.switchChannelLoading);
        mSnapshotLoadingIndicator = new LoadingIndicator(snapshotLoading, null);

        tvLeftChannelListLayout = findViewById(R.id.tvLeftChannnelListLayout);
        mChannelGroupView = findViewById(R.id.mGroupGridView);
        mLiveChannelView = findViewById(R.id.mChannelGridView);
        tvRightSettingLayout = findViewById(R.id.tvRightSettingLayout);
        mSettingGroupView = findViewById(R.id.mSettingGroupView);
        mSettingItemView = findViewById(R.id.mSettingItemView);
        tvChannelInfo = findViewById(R.id.tvChannel);
        tvTime = findViewById(R.id.tvTime);
        tvNetSpeed = findViewById(R.id.tvNetSpeed);
        tvResolution = findViewById(R.id.tvResolution);
        tvLiveChannelCount = findViewById(R.id.tvLiveChannelCount);
        tvLiveIslandSourceBadge = findViewById(R.id.tvLiveIslandSourceBadge);
        tvLiveBannerSource = findViewById(R.id.tv_live_banner_source);

        //EPG  findViewById  by 龍
        tip_chname = (TextView)  findViewById(R.id.tv_channel_bar_name);//底部名称
        tv_channelnum = (TextView) findViewById(R.id.tv_channel_bottom_number); //底部数字
        tip_epg1 = (TextView) findViewById(R.id.tv_current_program_time);//底部EPG当前节目信息
        tip_epg2 = (TextView) findViewById(R.id.tv_next_program_time);//底部EPG当下个节目信息
        tv_srcinfo = (TextView) findViewById(R.id.tv_source);//线路状态
        tv_curepg_left = (TextView) findViewById(R.id.tv_current_program);//当前节目
        tv_nextepg_left= (TextView) findViewById(R.id.tv_next_program);//下一节目
        ll_epg = (RelativeLayout) findViewById(R.id.ll_epg);
//        tv_right_top_tipnetspeed = (TextView)findViewById(R.id.tv_right_top_tipnetspeed);
        tv_right_top_channel_name = (TextView)findViewById(R.id.tv_right_top_channel_name);
        if (tv_right_top_channel_name != null) tv_right_top_channel_name.setVisibility(View.GONE);
        tv_right_top_epg_name = (TextView)findViewById(R.id.tv_right_top_epg_name);
//        tv_right_top_type = (TextView)findViewById(R.id.tv_right_top_type);
        iv_circle_bg = findViewById(R.id.iv_circle_bg);
        iv_back_bg = (ImageView) findViewById(R.id.iv_back_bg);
        tv_shownum = (TextView) findViewById(R.id.tv_shownum);
        txtNoEpg = (TextView) findViewById(R.id.txtNoEpg);
        ll_right_top_loading = findViewById(R.id.ll_right_top_loading);
        ll_right_top_huikan = findViewById(R.id.ll_right_top_huikan);
        ll_right_top_status = findViewById(R.id.ll_right_top_status);
        divLoadEpg = (View) findViewById(R.id.divLoadEpg);
        tv_arrow = (TextView) findViewById(R.id.tv_arrow);
        divEpg = (LinearLayout) findViewById(R.id.divEPG);
        // EPG 把手合并为单个可聚焦按钮：触摸/鼠标走 onClick，遥控器选中后按 OK/中心键
        divLoadEpg.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleEpgPanel();
            }
        });
        divLoadEpg.setOnKeyListener(new View.OnKeyListener() {
            @Override
            public boolean onKey(View v, int keyCode, KeyEvent event) {
                if (event.getAction() == KeyEvent.ACTION_DOWN
                        && (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)) {
                    toggleEpgPanel();
                    return true;
                }
                return false;
            }
        });
        refreshEpgHandle();
        // 右上角换台徽标：减弱动效时退回静态涟漪（呼吸圆角块·涟漪变体的降级版）
        if (iv_circle_bg != null) {
            iv_circle_bg.setVisibility(View.GONE);
        }
        // 右上角只保留频道名，加载动画统一走画面中心，避免双转圈
        mChannelSwitchIndicator = new LoadingIndicator((ProgressBar) iv_circle_bg, null);

        //laodao 7day replay
        mEpgDateGridView = findViewById(R.id.mEpgDateGridView);
        Hawk.put(HawkConfig.NOW_DATE, formatDate.format(new Date()));
        day=formatDate.format(new Date());
        nowday=new Date();

        mRightEpgList = (TvRecyclerView) findViewById(R.id.lv_epg);
        //EPG频道名称
        liveLogoBadgeContainer = findViewById(R.id.live_logo_badge_container);
        vLiveProgDivider = findViewById(R.id.v_live_prog_divider);
        tvBannerCurrentProgram = findViewById(R.id.tv_banner_current_program);
        tvEpgDotSep = findViewById(R.id.tv_epg_dot_sep);
        pbEpgProgress = findViewById(R.id.pb_epg_progress);
        imgLiveIcon = findViewById(R.id.img_live_icon);
        liveIconNullBg = findViewById(R.id.live_icon_null_bg);
        liveIconNullText = findViewById(R.id.live_icon_null_text);

        sBar = (SeekBar) findViewById(R.id.pb_progressbar);
        tv_currentpos = (TextView) findViewById(R.id.tv_currentpos);
        backcontroller = (View) findViewById(R.id.backcontroller);
        tv_duration = (TextView) findViewById(R.id.tv_duration);
        iv_playpause = findViewById(R.id.iv_playpause);
        iv_play = findViewById(R.id.iv_play);

        tvSelectedChannel = findViewById(R.id.tv_selected_channel);

        if(show){
            backcontroller.setVisibility(View.VISIBLE);
            ll_epg.setVisibility(View.GONE);
            syncTopRightLogoVisibility();
        }else{
            backcontroller.setVisibility(View.GONE);
            ll_epg.setVisibility(View.VISIBLE);
            syncTopRightLogoVisibility();
        }


        iv_play.setOnClickListener(new View.OnClickListener() {

            @Override
            public void onClick(View arg0) {
                mUserPaused = false;
                if (mVideoView != null) mVideoView.start();
                iv_play.setVisibility(View.INVISIBLE);
                if (countDownTimer != null) countDownTimer.start();
                if (countDownTimer3 != null) { countDownTimer3.cancel(); countDownTimer3.start(); }
                iv_playpause.setBackground(ContextCompat.getDrawable(LivePlayActivity.this, R.drawable.icon_pause));
            }
        });

        iv_playpause.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View arg0) {
                if (mVideoView != null && mVideoView.isPlaying()) {
                    mUserPaused = true;
                    mVideoView.pause();
                    if (countDownTimer != null) countDownTimer.cancel();
                    iv_play.setVisibility(View.VISIBLE);
                    iv_playpause.setBackground(ContextCompat.getDrawable(LivePlayActivity.this, R.drawable.icon_play));
                } else {
                    mUserPaused = false;
                    if (mVideoView != null) mVideoView.start();
                    iv_play.setVisibility(View.INVISIBLE);
                    if (countDownTimer != null) countDownTimer.start();
                    if (countDownTimer3 != null) { countDownTimer3.cancel(); countDownTimer3.start(); }
                    iv_playpause.setBackground(ContextCompat.getDrawable(LivePlayActivity.this, R.drawable.icon_pause));
                }
            }
        });
        sBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {


            @Override
            public void onStopTrackingTouch(SeekBar arg0) {

            }

            @Override
            public void onStartTrackingTouch(SeekBar arg0) {

            }

            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromuser) {
                if (!fromuser) {
                    return;
                }
                if (mVideoView != null) {
                    mVideoView.seekTo(progress);
                }
                if (countDownTimer3 != null) {
                    countDownTimer3.cancel();
                    countDownTimer3.start();
                } else if (countDownTimer != null) {
                    countDownTimer.cancel();
                    countDownTimer.start();
                }
            }


        });
        sBar.setOnKeyListener(new View.OnKeyListener() {
            @Override
            public boolean onKey(View arg0, int keycode, KeyEvent event) {
                if(event.getAction()==KeyEvent.ACTION_DOWN){
                    if(keycode==KeyEvent.KEYCODE_DPAD_CENTER||keycode==KeyEvent.KEYCODE_ENTER){
                        if (mVideoView != null && mVideoView.isPlaying()) {
                            mUserPaused = true;
                            mVideoView.pause();
                            if (countDownTimer != null) countDownTimer.cancel();
                            iv_play.setVisibility(View.VISIBLE);
                            iv_playpause.setBackground(ContextCompat.getDrawable(LivePlayActivity.this, R.drawable.icon_play));
                        } else {
                            mUserPaused = false;
                            if (mVideoView != null) mVideoView.start();
                            iv_play.setVisibility(View.INVISIBLE);
                            if (countDownTimer != null) countDownTimer.start();
                            if (countDownTimer3 != null) { countDownTimer3.cancel(); countDownTimer3.start(); }
                            iv_playpause.setBackground(ContextCompat.getDrawable(LivePlayActivity.this, R.drawable.icon_pause));
                        }
                    }
                }
                return false;
            }
        });
        // 必须先于 initLiveChannelList()/playChannel()，否则 IJK 会按点播参数起播
        Hawk.put(HawkConfig.PLAYER_IS_LIVE, true);
        initEpgDateView();
        initEpgListView();
        initDayList();
        initVideoView();
        initChannelGroupView();
        initLiveChannelView();
        initSettingGroupView();
        initSettingItemView();
        initLiveChannelList();
        initLiveSettingGroupList();
    }
    //获取EPG并存储 // 百川epg  DIYP epg   51zmt epg ------- 自建EPG格式输出格式请参考 51zmt
    private List<Epginfo> epgdata = new ArrayList<>();

    private void showEpg(Date date, ArrayList<Epginfo> arrayList) {
        boolean hasEpg = arrayList != null && arrayList.size() > 0;
        updateEpgPanelState(hasEpg);
        if (hasEpg) {
            epgdata = arrayList;
            epgListAdapter.CanBack(currentLiveChannelItem.getinclude_back());
            epgListAdapter.setNewData(epgdata);
            updateCurrentEpgSelectedIndex();
        }
    }

    private int findCurrentEpgIndex(List<Epginfo> epgList) {
        if (epgList == null || epgList.isEmpty()) return -1;
        Date now = new Date();
        for (int i = epgList.size() - 1; i >= 0; i--) {
            Epginfo epgInfo = epgList.get(i);
            if (epgInfo == null || epgInfo.startdateTime == null || epgInfo.enddateTime == null) {
                continue;
            }
            Date endDateTime = epgInfo.enddateTime;
            if (!endDateTime.after(epgInfo.startdateTime)) {
                Calendar calendar = Calendar.getInstance();
                calendar.setTime(endDateTime);
                calendar.add(Calendar.DAY_OF_MONTH, 1);
                endDateTime = calendar.getTime();
            }
            if (!now.before(epgInfo.startdateTime) && now.before(endDateTime)) {
                return i;
            }
        }
        return -1;
    }

    private int getCurrentEpgIndexOrSelected() {
        int epgIndex = findCurrentEpgIndex(epgListAdapter.getData());
        if (epgIndex >= 0) return epgIndex;
        epgIndex = epgListAdapter.getSelectedIndex();
        if (epgIndex >= 0 && epgIndex < epgListAdapter.getData().size()) return epgIndex;
        return 0;
    }

    private void updateCurrentEpgSelectedIndex() {
        if (epgListAdapter == null || epgListAdapter.getData() == null || epgListAdapter.getData().isEmpty()) return;
        int epgIndex = findCurrentEpgIndex(epgListAdapter.getData());
        if (epgIndex >= 0) {
            epgListAdapter.setSelectedEpgIndex(epgIndex);
        }
    }

    private void syncCurrentEpgSelection(boolean focus) {
        if (mRightEpgList == null || epgListAdapter == null || epgListAdapter.getData() == null || epgListAdapter.getData().isEmpty()) return;
        int epgIndex = getCurrentEpgIndexOrSelected();
        mRightEpgList.setSelectedPosition(epgIndex);
        mRightEpgList.setSelection(epgIndex);
        epgListAdapter.setSelectedEpgIndex(epgIndex);
        if (focus) {
            epgListAdapter.setFocusedEpgIndex(epgIndex);
            focusEpgPosition(epgIndex);
        } else {
            mRightEpgList.post(new Runnable() {
                @Override
                public void run() {
                    mRightEpgList.smoothScrollToPosition(epgIndex);
                }
            });
        }
    }

    private void updateEpgPanelState(boolean hasEpg) {
        if (hasEpg) {
            txtNoEpg.setVisibility(View.GONE);
            mRightEpgList.setVisibility(View.VISIBLE);
            if (divEpg.getVisibility() != View.VISIBLE) {
                divLoadEpg.setVisibility(View.VISIBLE);
            }
        } else {
            epgdata = new ArrayList<>();
            epgListAdapter.setNewData(epgdata);
            txtNoEpg.setVisibility(View.VISIBLE);
            txtNoEpg.setText("暂无节目信息");
            mRightEpgList.setVisibility(View.GONE);
            divEpg.setVisibility(View.GONE);
            divLoadEpg.setVisibility(View.GONE);
            mChannelGroupView.setVisibility(View.VISIBLE);
        }
    }

    private String getFirstPartBeforeSpace(String str) {
        if (str == null || str.isEmpty()) {
            return str;
        }
        int spaceIndex = str.indexOf(' ');
        if (spaceIndex == -1) {
            return str;
        } else {
            return str.substring(0, spaceIndex);
        }
    }

    public void getEpg(Date date) {
        String channelName = channel_Name.getChannelName();
        String channelNameReal = normalizeEpgChannelName(getFirstPartBeforeSpace(channelName));
        @SuppressLint("SimpleDateFormat") SimpleDateFormat timeFormat = new SimpleDateFormat("yyyy-MM-dd");
        timeFormat.setTimeZone(TimeZone.getTimeZone("GMT+8:00"));
        String epgTagName = channelNameReal;
        if (!TextUtils.isEmpty(channel_Name.getChannelLogo())) {
            String[] epgInfo = EpgUtil.getEpgInfo(channelNameReal);
            if (epgInfo != null && !epgInfo[1].isEmpty()) {
                epgTagName = epgInfo[1];
            }
        } else if (logoUrl==null || logoUrl.isEmpty()){
            String[] epgInfo = EpgUtil.getEpgInfo(channelNameReal);
            if (epgInfo != null && !epgInfo[1].isEmpty()) {
                epgTagName = epgInfo[1];
            }
            updateChannelIcon(channelName, epgInfo == null ? null : epgInfo[0]);
        }else if(logoUrl.equals("false")){
            updateChannelIcon(channelName, "false");
        }else {
            String logo= logoUrl.replace("{name}",epgTagName);
            updateChannelIcon(channelName, logo);
        }
        final String finalEpgTagName = epgTagName;
        epgListAdapter.CanBack(currentLiveChannelItem.getinclude_back());
        if (!hasEpgAddress()) {
            updateEpgPanelState(false);
            return;
        }
        ArrayList<String> epgQueryNames = buildEpgQueryNames(channelName, channelNameReal, finalEpgTagName);
        String url;
        url = buildEpgUrl(epgStringAddress, epgQueryNames.get(0), date, timeFormat);

        String savedEpgKey = channelName + "_" + Objects.requireNonNull(liveEpgDateAdapter.getItem(liveEpgDateAdapter.getSelectedIndex())).getDatePresented();
        if (hsEpg.containsKey(savedEpgKey)){
            showEpg(date, hsEpg.get(savedEpgKey));
            showBottomEpg();
            return;
        }
        updateEpgPanelState(false);
        requestEpg(url, date, channelNameReal, finalEpgTagName, savedEpgKey, epgQueryNames, timeFormat, 0);
    }

    private String buildEpgUrl(String address, String epgTagName, Date date, SimpleDateFormat timeFormat) {
        if (address.contains("{name}") || address.contains("{date}")) {
            return address.replace("{name}", encodeEpgParam(epgTagName)).replace("{date}", timeFormat.format(date));
        } else if(isXmlEpgAddress(address)){
            return address;
        }else {
            return address + (address.contains("?") ? "&" : "?") + "ch=" + encodeEpgParam(epgTagName) + "&date=" + timeFormat.format(date);
        }
    }

    private String encodeEpgParam(String value) {
        try {
            return URLEncoder.encode(value == null ? "" : value, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            return value == null ? "" : value;
        }
    }

    private ArrayList<String> buildEpgQueryNames(String channelName, String channelNameReal, String epgTagName) {
        ArrayList<String> queryNames = new ArrayList<>();
        addEpgQueryName(queryNames, epgTagName);
        addEpgQueryName(queryNames, channelNameReal);
        addEpgQueryName(queryNames, normalizeEpgChannelName(getFirstPartBeforeSpace(channelName)));
        addEpgQueryName(queryNames, getFirstPartBeforeSpace(channelName));
        addEpgQueryName(queryNames, channelName);
        if (queryNames.isEmpty()) {
            queryNames.add("");
        }
        return queryNames;
    }

    private void addEpgQueryName(ArrayList<String> queryNames, String name) {
        if (name == null) return;
        String trimName = name.trim();
        if (trimName.isEmpty() || queryNames.contains(trimName)) return;
        queryNames.add(trimName);
    }

    private String getConfiguredEpgAddress() {
        String userEpgAddress = Hawk.get(HawkConfig.EPG_URL, "");
        if (userEpgAddress != null && userEpgAddress.trim().length() >= 5) {
            return userEpgAddress.trim();
        }
        return DEFAULT_EPG_ADDRESS;
    }

    private boolean hasEpgAddress() {
        return epgStringAddress != null && !epgStringAddress.trim().isEmpty();
    }

    private volatile okhttp3.Call activeEpgCall = null;
    private boolean progressBarListenersBound = false;

    private void requestEpg(String url, Date date, String channelNameReal, String finalEpgTagName, String savedEpgKey,
                            ArrayList<String> epgQueryNames, SimpleDateFormat timeFormat, int queryIndex) {
        okhttp3.OkHttpClient client = OkGoHelper.getDefaultClient();
        if (client == null) client = com.github.catvod.net.OkHttp.client();
        okhttp3.Call prev = activeEpgCall;
        if (prev != null) prev.cancel();
        okhttp3.Call call = client.newCall(new okhttp3.Request.Builder().url(url).build());
        activeEpgCall = call;
        call.enqueue(new okhttp3.Callback() {
            @Override
            public void onFailure(okhttp3.Call call, IOException e) {
                if (call.isCanceled() || isFinishing() || isDestroyed()) return;
                mHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        onEpgRequestFailure(date, channelNameReal, finalEpgTagName, savedEpgKey, epgQueryNames, timeFormat, queryIndex);
                    }
                });
            }

            @Override
            public void onResponse(okhttp3.Call call, okhttp3.Response response) throws IOException {
                if (call.isCanceled() || isFinishing() || isDestroyed()) {
                    response.close();
                    return;
                }
                if (response.code() != 200) {
                    response.close();
                    mHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (isFinishing() || isDestroyed()) return;
                            onEpgRequestFailure(date, channelNameReal, finalEpgTagName, savedEpgKey, epgQueryNames, timeFormat, queryIndex);
                        }
                    });
                    return;
                }
                final String body;
                try {
                    body = response.body() != null ? response.body().string() : "";
                } finally {
                    response.close();
                }
                if (call.isCanceled() || isFinishing() || isDestroyed()) return;
                // 在 OkHttp 后台线程预解析 XML/JSON EPG，避免阻塞 TV 主线程
                final ArrayList<Epginfo> preParsed = parseEpgBodySafely(body, finalEpgTagName, date);
                mHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        onEpgRequestResponse(body, preParsed, date, channelNameReal, finalEpgTagName, savedEpgKey, epgQueryNames, timeFormat, queryIndex);
                    }
                });
            }
        });
    }

    private void onEpgRequestFailure(Date date, String channelNameReal, String finalEpgTagName, String savedEpgKey,
                                     ArrayList<String> epgQueryNames, SimpleDateFormat timeFormat, int queryIndex) {
        if (!isCurrentEpgRequest(savedEpgKey)) return;
        if (requestNextEpgQueryName(date, channelNameReal, finalEpgTagName, savedEpgKey, epgQueryNames, timeFormat, queryIndex)) {
            return;
        }
        if (requestDefaultEpgOnFailure(date, channelNameReal, finalEpgTagName, savedEpgKey, epgQueryNames, timeFormat, queryIndex)) {
            return;
        }
        updateEpgPanelState(false);
        if (tip_epg1 != null) {
            tip_epg1.setText("暂无节目单");
        }
        if (tvEpgDotSep != null) {
            tvEpgDotSep.setVisibility(View.GONE);
        }
        if (pbEpgProgress != null) {
            pbEpgProgress.setVisibility(View.GONE);
        }
//        showEpg(date, new ArrayList<>());
//        showBottomEpg();
    }

    private ArrayList<Epginfo> parseEpgBodySafely(String paramString, String finalEpgTagName, Date date) {
        ArrayList<Epginfo> list = new ArrayList<>();
        if (paramString == null || paramString.trim().isEmpty()) {
            return list;
        }
        try {
            if (isXmlEpgResponse(paramString)) {
                list = parseXmlEpg(paramString, finalEpgTagName, date);
            } else if (paramString.contains("epg_data") || paramString.trim().startsWith("{")) {
                list = parseJsonEpg(paramString, date);
            }
        } catch (Throwable ignored) {
        }
        return list;
    }

    private void onEpgRequestResponse(String paramString, ArrayList<Epginfo> preParsed, Date date, String channelNameReal, String finalEpgTagName,
                                      String savedEpgKey, ArrayList<String> epgQueryNames, SimpleDateFormat timeFormat, int queryIndex) {
        if (!isCurrentEpgRequest(savedEpgKey)) return;
        if (paramString == null || paramString.trim().isEmpty()) {
            updateEpgPanelState(false);
            if (tip_epg1 != null) {
                tip_epg1.setText("暂无节目单");
            }
            if (tvEpgDotSep != null) {
                tvEpgDotSep.setVisibility(View.GONE);
            }
            if (pbEpgProgress != null) {
                pbEpgProgress.setVisibility(View.GONE);
            }
            return;
        }
        LOG.i("echo-epgTagName:" + channelNameReal);
        ArrayList<Epginfo> arrayList = preParsed != null ? preParsed : parseEpgBodySafely(paramString, finalEpgTagName, date);
        if (arrayList.isEmpty()) {
            if (requestNextEpgQueryName(date, channelNameReal, finalEpgTagName, savedEpgKey, epgQueryNames, timeFormat, queryIndex)) {
                return;
            }
            if (requestDefaultEpgOnFailure(date, channelNameReal, finalEpgTagName, savedEpgKey, epgQueryNames, timeFormat, queryIndex)) {
                return;
            }
        }
        hsEpg.put(savedEpgKey, arrayList);
        if (!isCurrentEpgRequest(savedEpgKey)) return;
        showEpg(date, arrayList);
        showBottomEpg();
    }

    private boolean requestDefaultEpgOnFailure(Date date, String channelNameReal, String finalEpgTagName, String savedEpgKey,
                                               ArrayList<String> epgQueryNames, SimpleDateFormat timeFormat, int queryIndex) {
        if (DEFAULT_EPG_ADDRESS.equals(epgStringAddress) || epgQueryNames == null || queryIndex >= epgQueryNames.size()) {
            return false;
        }
        String fallbackUrl = buildEpgUrl(DEFAULT_EPG_ADDRESS, epgQueryNames.get(0), date, timeFormat);
        LOG.i("echo-epg fallback default address");
        requestEpg(fallbackUrl, date, channelNameReal, finalEpgTagName, savedEpgKey, epgQueryNames, timeFormat, epgQueryNames.size());
        return true;
    }

    private boolean requestNextEpgQueryName(Date date, String channelNameReal, String finalEpgTagName, String savedEpgKey,
                                            ArrayList<String> epgQueryNames, SimpleDateFormat timeFormat, int queryIndex) {
        if (!supportsPerChannelEpgQuery(epgStringAddress) || epgQueryNames == null || queryIndex + 1 >= epgQueryNames.size()) {
            return false;
        }
        int nextIndex = queryIndex + 1;
        String nextUrl = buildEpgUrl(epgStringAddress, epgQueryNames.get(nextIndex), date, timeFormat);
        LOG.i("echo-epg retry query name:" + epgQueryNames.get(nextIndex));
        requestEpg(nextUrl, date, channelNameReal, finalEpgTagName, savedEpgKey, epgQueryNames, timeFormat, nextIndex);
        return true;
    }

    public static boolean supportsPerChannelEpgQuery(String address) {
        if (address == null || address.trim().isEmpty()) {
            return false;
        }
        String lowerAddress = address.trim().toLowerCase(Locale.ROOT);
        int queryIndex = lowerAddress.indexOf("?");
        if (queryIndex >= 0) {
            lowerAddress = lowerAddress.substring(0, queryIndex);
        }
        return !lowerAddress.endsWith(".xml");
    }

    private boolean isTemplateEpgAddress(String address) {
        return address != null && (address.contains("{name}") || address.contains("{date}"));
    }

    private boolean isCurrentEpgRequest(String savedEpgKey) {
        if (channel_Name == null || liveEpgDateAdapter == null || liveEpgDateAdapter.getSelectedIndex() < 0) return false;
        String currentEpgKey = channel_Name.getChannelName() + "_" + Objects.requireNonNull(liveEpgDateAdapter.getItem(liveEpgDateAdapter.getSelectedIndex())).getDatePresented();
        return savedEpgKey.equals(currentEpgKey);
    }

    //显示底部EPG
    private boolean isXmlEpgAddress(String address) {
        if (address == null) {
            return false;
        }
        String lowerAddress = address.toLowerCase(Locale.ROOT);
        int queryIndex = lowerAddress.indexOf("?");
        if (queryIndex >= 0) {
            lowerAddress = lowerAddress.substring(0, queryIndex);
        }
        return lowerAddress.endsWith(".xml");
    }

    private boolean isXmlEpgResponse(String response) {
        if (response == null) {
            return false;
        }
        String trimResponse = response.trim();
        return trimResponse.startsWith("<?xml") || trimResponse.startsWith("<tv") || trimResponse.contains("<programme");
    }

    private ArrayList<Epginfo> parseJsonEpg(String response, Date date) throws JSONException {
        ArrayList<Epginfo> epgList = new ArrayList<>();
        JSONObject jsonObject = new JSONObject(response);
        String channelName = jsonObject.optString("channel_name", jsonObject.optString("channel", ""));
        if (isUnavailableEpgText(channelName)) {
            return epgList;
        }
        JSONArray epgArray = findJsonEpgArray(jsonObject);
        if (epgArray == null) {
            return epgList;
        }
        for (int i = 0; i < epgArray.length(); i++) {
            JSONObject item = epgArray.optJSONObject(i);
            if (item == null) {
                continue;
            }
            String title = cleanEpgTitle(item.optString("title", item.optString("name", "")));
            if (TextUtils.isEmpty(title) || isUnavailableEpgText(title)) {
                continue;
            }
            String startText = item.optString("start", item.optString("start_time", item.optString("starttime", "")));
            String endText = item.optString("end", item.optString("end_time", item.optString("endtime", "")));
            Date startDate = parseJsonEpgDate(date, startText);
            Date endDate = parseJsonEpgDate(date, endText);
            if (startDate == null || endDate == null) {
                continue;
            }
            if (!endDate.after(startDate)) {
                endDate = new Date(endDate.getTime() + TimeUnit.DAYS.toMillis(1));
            }
            epgList.add(createXmlEpgInfo(date, title, startDate, endDate, epgList.size()));
        }
        return epgList;
    }

    private JSONArray findJsonEpgArray(JSONObject jsonObject) {
        JSONArray epgArray = jsonObject.optJSONArray("epg_data");
        if (epgArray != null) return epgArray;
        epgArray = jsonObject.optJSONArray("data");
        if (epgArray != null) return epgArray;
        epgArray = jsonObject.optJSONArray("list");
        if (epgArray != null) return epgArray;
        JSONObject dataObject = jsonObject.optJSONObject("data");
        if (dataObject != null) {
            epgArray = dataObject.optJSONArray("epg_data");
            if (epgArray != null) return epgArray;
            epgArray = dataObject.optJSONArray("list");
        }
        return epgArray;
    }

    private Date parseJsonEpgDate(Date date, String timeText) {
        if (timeText == null || timeText.trim().isEmpty()) {
            return null;
        }
        String trimText = timeText.trim();
        String[] fullPatterns = new String[]{"yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd HH:mm"};
        for (String pattern : fullPatterns) {
            try {
                SimpleDateFormat dateFormat = new SimpleDateFormat(pattern, Locale.getDefault());
                dateFormat.setTimeZone(TimeZone.getTimeZone("GMT+8:00"));
                return dateFormat.parse(trimText);
            } catch (ParseException ignored) {
            }
        }
        SimpleDateFormat dayFormat = new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault());
        dayFormat.setTimeZone(TimeZone.getTimeZone("GMT+8:00"));
        String dayText = dayFormat.format(date);
        String[] timePatterns = new String[]{"HH:mm:ss", "HH:mm"};
        for (String pattern : timePatterns) {
            try {
                SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd " + pattern, Locale.getDefault());
                dateFormat.setTimeZone(TimeZone.getTimeZone("GMT+8:00"));
                return dateFormat.parse(dayText + " " + trimText);
            } catch (ParseException ignored) {
            }
        }
        return null;
    }

    private String cleanEpgTitle(String title) {
        if (title == null) {
            return "";
        }
        return decodeHtmlEntities(title)
                .replace(" --免费使用", "")
                .replace("--免费使用", "")
                .trim();
    }

    /** 解码 HTML 实体，如 &amp;ensp; -> 空格，&amp;amp; -> &amp; 等 */
    private static String decodeHtmlEntities(String text) {
        if (text == null || text.isEmpty()) return text;
        return text.replace("&ensp;", " ")
                .replace("&emsp;", " ")
                .replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&apos;", "'");
    }

    private boolean isUnavailableEpgText(String text) {
        return text != null && (text.contains("未提供") || text.contains("暂无"));
    }

    private String normalizeEpgChannelName(String channelName) {
        if (channelName == null) {
            return "";
        }
        String trimName = channelName.trim();
        String compactName = trimName.replace("-", "").replace(" ", "");
        Matcher cctvMatcher = Pattern.compile("(?i)^(CCTV\\d+(?:\\+|K)?)(?:[\\u4e00-\\u9fa5].*|$)").matcher(compactName);
        if (cctvMatcher.matches()) {
            return cctvMatcher.group(1).toUpperCase(Locale.ROOT);
        }
        if (compactName.toUpperCase(Locale.ROOT).startsWith("CCTV")) {
            return compactName.toUpperCase(Locale.ROOT);
        }
        return trimName;
    }

    private ArrayList<Epginfo> parseXmlEpg(String xml, String channelName, Date date) {
        ArrayList<Epginfo> epgList = new ArrayList<>();
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setIgnoringComments(true);
            factory.setCoalescing(true);
            try {
                factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
                factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
                factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            } catch (Exception ignored) {
            }
            DocumentBuilder builder = factory.newDocumentBuilder();
            builder.setEntityResolver((publicId, systemId) -> new InputSource(new StringReader("")));
            Document document = builder.parse(new InputSource(new StringReader(xml)));
            document.getDocumentElement().normalize();

            String targetName = normalizeEpgChannelName(channelName);
            ArrayList<String> channelIds = new ArrayList<>();
            NodeList channelNodes = document.getElementsByTagName("channel");
            for (int i = 0; i < channelNodes.getLength(); i++) {
                Node channelNode = channelNodes.item(i);
                if (channelNode.getNodeType() != Node.ELEMENT_NODE) {
                    continue;
                }
                Element channelElement = (Element) channelNode;
                String channelId = channelElement.getAttribute("id");
                if (targetName.equals(normalizeEpgChannelName(channelId))) {
                    channelIds.add(channelId);
                    continue;
                }
                NodeList displayNameNodes = channelElement.getElementsByTagName("display-name");
                for (int j = 0; j < displayNameNodes.getLength(); j++) {
                    String displayName = displayNameNodes.item(j).getTextContent();
                    if (targetName.equals(normalizeEpgChannelName(displayName))) {
                        channelIds.add(channelId);
                        break;
                    }
                }
            }

            Date dayStart = getDayStart(date);
            Date dayEnd = new Date(dayStart.getTime() + TimeUnit.DAYS.toMillis(1));
            NodeList programmeNodes = document.getElementsByTagName("programme");
            for (int i = 0; i < programmeNodes.getLength(); i++) {
                Node programmeNode = programmeNodes.item(i);
                if (programmeNode.getNodeType() != Node.ELEMENT_NODE) {
                    continue;
                }
                Element programmeElement = (Element) programmeNode;
                String programmeChannel = programmeElement.getAttribute("channel");
                if (!channelIds.contains(programmeChannel) && !targetName.equals(normalizeEpgChannelName(programmeChannel))) {
                    continue;
                }

                Date startDate = parseXmlTvDate(programmeElement.getAttribute("start"));
                Date endDate = parseXmlTvDate(programmeElement.getAttribute("stop"));
                if (startDate == null || endDate == null || !endDate.after(startDate)) {
                    continue;
                }
                if (!startDate.before(dayEnd) || !endDate.after(dayStart)) {
                    continue;
                }

                String title = "";
                NodeList titleNodes = programmeElement.getElementsByTagName("title");
                if (titleNodes.getLength() > 0) {
                    title = cleanEpgTitle(titleNodes.item(0).getTextContent());
                }
                epgList.add(createXmlEpgInfo(date, title, startDate, endDate, epgList.size()));
            }
        } catch (Exception exception) {
            exception.printStackTrace();
        }
        return epgList;
    }

    private Date getDayStart(Date date) throws ParseException {
        SimpleDateFormat dayFormat = new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault());
        dayFormat.setTimeZone(TimeZone.getTimeZone("GMT+8:00"));
        return dayFormat.parse(dayFormat.format(date));
    }

    private Date parseXmlTvDate(String dateText) {
        if (dateText == null || dateText.trim().isEmpty()) {
            return null;
        }
        String trimDate = dateText.trim();
        try {
            return new SimpleDateFormat("yyyyMMddHHmmss Z", Locale.getDefault()).parse(trimDate);
        } catch (ParseException ignored) {
        }
        try {
            SimpleDateFormat dateFormat = new SimpleDateFormat("yyyyMMddHHmmss", Locale.getDefault());
            dateFormat.setTimeZone(TimeZone.getTimeZone("GMT+8:00"));
            return dateFormat.parse(trimDate);
        } catch (ParseException ignored) {
        }
        return null;
    }

    private Epginfo createXmlEpgInfo(Date epgDate, String title, Date startDate, Date endDate, int index) {
        SimpleDateFormat timeFormat = new SimpleDateFormat("HH:mm", Locale.getDefault());
        Epginfo epgInfo = new Epginfo(epgDate, title, epgDate, timeFormat.format(startDate), timeFormat.format(endDate), index);
        epgInfo.startdateTime = startDate;
        epgInfo.enddateTime = endDate;
        epgInfo.start = timeFormat.format(startDate);
        epgInfo.end = timeFormat.format(endDate);
        epgInfo.originStart = epgInfo.start;
        epgInfo.originEnd = epgInfo.end;
        epgInfo.datestart = Integer.parseInt(epgInfo.start.replace(":", ""));
        epgInfo.dateend = Integer.parseInt(epgInfo.end.replace(":", ""));
        return epgInfo;
    }

    public static int computeEpgProgressPercent(long startMs, long endMs, long nowMs) {
        if (startMs <= 0L || endMs <= startMs || nowMs < startMs) {
            return -1;
        }
        long pct = Math.round(((nowMs - startMs) * 100.0) / (endMs - startMs));
        if (pct < 1L) return 1;
        if (pct > 100L) return 100;
        return (int) pct;
    }

    private ProgressBar pbEpgProgress;

    public static String extractBannerProgramTitle(String rawTitle) {
        if (rawTitle == null) return "";
        String clean = rawTitle.replace("--免费使用", "").trim();
        if (clean.isEmpty()) return "";
        if ("正在获取节目单...".equals(clean)
                || "精彩节目-暂无节目预告信息".equals(clean)
                || "暂无信息".equals(clean)
                || "暂无节目".equals(clean)) {
            return "";
        }
        return clean;
    }

    private void syncTopRightLogoVisibility() {
        if (liveLogoBadgeContainer == null) return;
        boolean bannerShowing = ll_epg != null && ll_epg.getVisibility() == View.VISIBLE;
        liveLogoBadgeContainer.setVisibility((bannerShowing && hasLoadedChannelLogo) ? View.VISIBLE : View.GONE);
    }

    @SuppressLint("SetTextI18n")
    private void showBottomEpg() {
        if (isSHIYI){
            return;
        }
        if (channel_Name.getChannelName() != null) {
            tip_chname.setText(channel_Name.getChannelName());
            tv_channelnum.setText("" + channel_Name.getChannelNum());
            TextView tv_current_program_name = findViewById(R.id.tv_current_program_name);
            TextView tv_next_program_name = findViewById(R.id.tv_next_program_name);
            tip_epg1.setText("正在获取节目单...");
            tv_current_program_name.setText("");
            tv_current_program_name.setVisibility(View.GONE);
            tip_epg2.setText("");
            tv_next_program_name.setText("");
            if (vLiveProgDivider != null) vLiveProgDivider.setVisibility(View.GONE);
            if (tvBannerCurrentProgram != null) {
                tvBannerCurrentProgram.setText("");
                tvBannerCurrentProgram.setVisibility(View.GONE);
            }
            if (tvEpgDotSep != null) tvEpgDotSep.setVisibility(View.GONE);
            if (pbEpgProgress != null) pbEpgProgress.setVisibility(View.GONE);
            String savedEpgKey = channel_Name.getChannelName() + "_" + Objects.requireNonNull(liveEpgDateAdapter.getItem(liveEpgDateAdapter.getSelectedIndex())).getDatePresented();

            if (hsEpg.containsKey(savedEpgKey)) {
                ArrayList<Epginfo> arrayList = hsEpg.get(savedEpgKey);
                if (arrayList != null && arrayList.size() > 0) {
                    Date date = new Date();
                    int size = arrayList.size() - 1;
                    boolean hasInfo = false;
                    while (size >= 0) {
                        Epginfo curItem = arrayList.get(size);
                        if (curItem != null && curItem.startdateTime != null && curItem.enddateTime != null
                                && date.after(curItem.startdateTime) && date.before(curItem.enddateTime)) {
                            tip_epg1.setText((arrayList.get(size)).start + "-" + (arrayList.get(size)).end);
                            String rawCurrent = (arrayList.get(size)).title;
                            String heroProg = extractBannerProgramTitle(rawCurrent);
                            if (!heroProg.isEmpty() && tvBannerCurrentProgram != null && vLiveProgDivider != null) {
                                tvBannerCurrentProgram.setText(heroProg);
                                tvBannerCurrentProgram.setVisibility(View.VISIBLE);
                                vLiveProgDivider.setVisibility(View.VISIBLE);
                                tv_current_program_name.setText("");
                                tv_current_program_name.setVisibility(View.GONE);
                            } else {
                                tv_current_program_name.setText(rawCurrent == null ? "" : rawCurrent);
                                tv_current_program_name.setVisibility(TextUtils.isEmpty(rawCurrent) ? View.GONE : View.VISIBLE);
                            }
                            if (size != arrayList.size() - 1) {
                                tip_epg2.setText((arrayList.get(size + 1)).start + "-" + (arrayList.get(size + 1)).end);
                                String nextClean = extractBannerProgramTitle((arrayList.get(size + 1)).title);
                                tv_next_program_name.setText(nextClean.isEmpty() ? (arrayList.get(size + 1)).title : nextClean);
                            } else {
                                tip_epg2.setText((arrayList.get(size)).end + "-23:59");
                                tv_next_program_name.setText("精彩节目-暂无节目预告信息");
                            }
                            hasInfo=true;
                            if (pbEpgProgress != null && (arrayList.get(size)).startdateTime != null && (arrayList.get(size)).enddateTime != null) {
                                int pct = computeEpgProgressPercent(
                                        (arrayList.get(size)).startdateTime.getTime(),
                                        (arrayList.get(size)).enddateTime.getTime(),
                                        date.getTime());
                                if (pct >= 0) {
                                    pbEpgProgress.setProgress(pct);
                                    pbEpgProgress.setVisibility(View.VISIBLE);
                                }
                            }
                            break;
                        } else {
                            size--;
                        }
                    }
                    if(!hasInfo){
                        tip_epg1.setText("00:00-"+(arrayList.get(0)).start);
                        tv_current_program_name.setText("精彩节目-暂无节目预告信息");
                        tv_current_program_name.setVisibility(View.VISIBLE);
                        tip_epg2.setText((arrayList.get(0)).start + "-" + (arrayList.get(0)).end);
                        String firstNextClean = extractBannerProgramTitle((arrayList.get(0)).title);
                        tv_next_program_name.setText(firstNextClean.isEmpty() ? (arrayList.get(0)).title : firstNextClean);
                    }
                    if (tvEpgDotSep != null) {
                        boolean hasNext = !TextUtils.isEmpty(tip_epg2.getText()) || !TextUtils.isEmpty(tv_next_program_name.getText());
                        tvEpgDotSep.setVisibility(hasNext ? View.VISIBLE : View.GONE);
                    }
                } else {
                    if (tip_epg1 != null) {
                        tip_epg1.setText("暂无节目单");
                    }
                    if (tvEpgDotSep != null) {
                        tvEpgDotSep.setVisibility(View.GONE);
                    }
                }
                epgListAdapter.CanBack(currentLiveChannelItem.getinclude_back());
                epgListAdapter.setNewData(arrayList);
                updateEpgPanelState(arrayList != null && arrayList.size() > 0);
            } else {
                updateEpgPanelState(false);
            }

            if (countDownTimer != null) {
                countDownTimer.cancel();
            }
            if (tvRightSettingLayout == null || tvRightSettingLayout.getVisibility() != View.VISIBLE) {
                ll_right_top_loading.setVisibility(View.VISIBLE);
            }
            if (mChannelSwitchIndicator != null) mChannelSwitchIndicator.hide();
            if (iv_circle_bg != null) iv_circle_bg.setVisibility(View.GONE);
            // 换台 0ms 立即展示底栏与右上台标（如已加载），不等待异步 EPG 返回
            ll_epg.setVisibility(View.VISIBLE);
            syncTopRightLogoVisibility();
            countDownTimer = new CountDownTimer(postTimeout, 1000) {//底部epg隐藏时间设定
                public void onTick(long j) {
                }
                public void onFinish() {
                    mChannelSwitchIndicator.hide();
                    ll_right_top_loading.setVisibility(View.GONE);
                    ll_right_top_huikan.setVisibility(View.GONE);
                    ll_epg.setVisibility(View.GONE);
                    syncTopRightLogoVisibility();
                }
            };
            countDownTimer.start();
            if (channel_Name == null || channel_Name.getSourceNum() <= 0) {
                ((TextView) findViewById(R.id.tv_source)).setText("1/1");
            } else {
                ((TextView) findViewById(R.id.tv_source)).setText("[线路" + (channel_Name.getSourceIndex() + 1) + "/" + channel_Name.getSourceNum() + "]");
            }
            if (tv_right_top_channel_name != null) {
            tv_right_top_channel_name.setVisibility(View.GONE);
        }
            tv_right_top_epg_name.setText(channel_Name.getChannelName());
        }
    }

    public static String resolveCanonicalLogoKey(String channelName) {
        if (channelName == null) return "";
        String clean = channelName.trim();
        if (clean.isEmpty()) return "";
        int sp = clean.indexOf(' ');
        if (sp > 0) clean = clean.substring(0, sp).trim();
        String upper = clean.toUpperCase(Locale.US);
        if ("CCTV5P".equals(upper) || "CCTV5+".equals(upper) || "CCTV-5+".equals(upper)) {
            return "CCTV5+";
        }
        if ("CCTV4K".equals(upper) || "CCTV-4K".equals(upper)) {
            return "CCTV4K";
        }
        if (upper.startsWith("CCTV-")) {
            clean = "CCTV" + upper.substring(5);
            upper = clean;
        } else if (upper.startsWith("CCTV")) {
            clean = upper;
        }
        clean = clean.replaceAll("(?i)(高清|超清|HD|FHD)$", "").trim();
        return clean;
    }

    private static String encodeLogoSegment(String value) {
        try {
            return URLEncoder.encode(value == null ? "" : value, "UTF-8").replace("+", "%20");
        } catch (Throwable ignored) {
            return value == null ? "" : value;
        }
    }

    public static String resolvePrimaryLogoUrl(String channelName, String rawLogoUrl) {
        if (rawLogoUrl != null && !rawLogoUrl.trim().isEmpty()) {
            String trimmed = rawLogoUrl.trim();
            if ("false".equalsIgnoreCase(trimmed)) {
                return null;
            }
            if (!trimmed.contains("logo.wyfc.qzz.io")) {
                return trimmed;
            }
        }
        String key = resolveCanonicalLogoKey(channelName);
        if (key.isEmpty()) return null;
        return "https://api.ponyo.fun/assets/tv-logos/" + encodeLogoSegment(key) + ".png";
    }

    public static String resolveFallbackLogoUrl(String channelName, String primaryUrl) {
        String key = resolveCanonicalLogoKey(channelName);
        if (key.isEmpty()) return null;
        String jsdelivrUrl = "https://gcore.jsdelivr.net/gh/fanmingming/live@main/tv/" + encodeLogoSegment(key) + ".png";
        if (!jsdelivrUrl.equals(primaryUrl)) {
            return jsdelivrUrl;
        }
        String epgUrl = "https://epg.112114.xyz/logo/" + encodeLogoSegment(key) + ".png";
        return epgUrl.equals(primaryUrl) ? null : epgUrl;
    }

    private void updateCurrentChannelIcon() {
        if (channel_Name == null || channel_Name.getChannelName() == null) {
            return;
        }
        String channelName = channel_Name.getChannelName();
        String channelNameReal = normalizeEpgChannelName(getFirstPartBeforeSpace(channelName));
        String epgTagName = channelNameReal;
        String iconUrl = null;
        if (!channel_Name.getChannelLogo().isEmpty()) {
            iconUrl = channel_Name.getChannelLogo();
        } else if (logoUrl == null || logoUrl.isEmpty()) {
            String[] epgInfo = EpgUtil.getEpgInfo(channelNameReal);
            if (epgInfo != null) {
                iconUrl = epgInfo[0];
                if (!epgInfo[1].isEmpty()) {
                    epgTagName = epgInfo[1];
                }
            }
        } else if (!logoUrl.equals("false")) {
            iconUrl = logoUrl.replace("{name}", epgTagName);
        }
        updateChannelIcon(channelName, resolvePrimaryLogoUrl(channelName, iconUrl));
    }

    public static String formatChannelBadgeLabel(String channelName) {
        if (channelName == null) return "TV";
        String clean = channelName.trim();
        if (clean.isEmpty()) return "TV";
        int sp = clean.indexOf(' ');
        if (sp > 0) clean = clean.substring(0, sp);
        if (clean.length() <= 6 && clean.toUpperCase(Locale.US).startsWith("CCTV")) {
            return clean.toUpperCase(Locale.US);
        }
        return clean.length() > 4 ? clean.substring(0, 4) : clean;
    }

    private void prefetchAdjacentChannelLogos() {
        try {
            ArrayList<LiveChannelItem> group = getLiveChannels(currentChannelGroupIndex);
            if (group == null || group.isEmpty()) return;
            int[] offsets = {-1, 1, 2};
            for (int off : offsets) {
                int idx = currentLiveChannelIndex + off;
                if (idx < 0 || idx >= group.size()) continue;
                LiveChannelItem item = group.get(idx);
                if (item == null || TextUtils.isEmpty(item.getChannelName())) continue;
                String url = item.getChannelLogo();
                if (TextUtils.isEmpty(url)) {
                    String real = normalizeEpgChannelName(getFirstPartBeforeSpace(item.getChannelName()));
                    String[] info = EpgUtil.getEpgInfo(real);
                    if (info != null && !TextUtils.isEmpty(info[0])) {
                        url = info[0];
                    }
                }
                String resolved = resolvePrimaryLogoUrl(item.getChannelName(), url);
                if (!TextUtils.isEmpty(resolved) && !isFinishing()) {
                    com.bumptech.glide.Glide.with(getApplicationContext())
                            .load(resolved)
                            .diskCacheStrategy(com.bumptech.glide.load.engine.DiskCacheStrategy.ALL)
                            .preload();
                }
            }
        } catch (Throwable ignored) {
        }
    }

    @SuppressLint("SetTextI18n")
    private void updateChannelIcon(String channelName, String logoUrl) {
        if (channel_Name == null || channel_Name.getChannelName() == null || !channel_Name.getChannelName().equals(channelName)) {
            return;
        }
        if (imgLiveIcon == null) {
            return;
        }
        // Scheme L1: NEVER render duplicate channel text fallback next to channel title.
        if (liveIconNullBg != null) liveIconNullBg.setVisibility(View.GONE);
        if (liveIconNullText != null) liveIconNullText.setVisibility(View.GONE);

        final String targetName = channelName;
        final String primaryUrl = "false".equalsIgnoreCase(logoUrl) ? null : resolvePrimaryLogoUrl(channelName, logoUrl);
        final String fallbackUrl = "false".equalsIgnoreCase(logoUrl) ? null : resolveFallbackLogoUrl(channelName, primaryUrl);

        if (activeLogoTarget != null) {
            try {
                com.bumptech.glide.Glide.with(this).clear(activeLogoTarget);
            } catch (Throwable ignored) {
            }
            activeLogoTarget = null;
        }

        if (TextUtils.isEmpty(primaryUrl) || isFinishing() || isDestroyed()) {
            try {
                com.bumptech.glide.Glide.with(this).clear(imgLiveIcon);
            } catch (Throwable ignored) {
            }
            hasLoadedChannelLogo = false;
            imgLiveIcon.setImageDrawable(null);
            imgLiveIcon.setVisibility(View.GONE);
            syncTopRightLogoVisibility();
            lastLoadedLogoChannel = "";
            return;
        }

        if (!targetName.equals(lastLoadedLogoChannel)) {
            hasLoadedChannelLogo = false;
            imgLiveIcon.setImageDrawable(null);
            imgLiveIcon.setVisibility(View.GONE);
            syncTopRightLogoVisibility();
        }

        // Use CustomTarget with explicit dimensions so Glide loads even when liveLogoBadgeContainer is View.GONE
        // (ViewTarget waits forever for layout() when a GONE ImageView uses match_parent).
        final int logoW = Math.max(1, me.jessyan.autosize.utils.AutoSizeUtils.mm2px(this, 140f));
        final int logoH = Math.max(1, me.jessyan.autosize.utils.AutoSizeUtils.mm2px(this, 44f));
        com.bumptech.glide.request.target.CustomTarget<android.graphics.drawable.Drawable> target =
                new com.bumptech.glide.request.target.CustomTarget<android.graphics.drawable.Drawable>(logoW, logoH) {
                    @Override
                    public void onResourceReady(@androidx.annotation.NonNull android.graphics.drawable.Drawable resource,
                                                @androidx.annotation.Nullable com.bumptech.glide.request.transition.Transition<? super android.graphics.drawable.Drawable> transition) {
                        if (activeLogoTarget != this || channel_Name == null || !targetName.equals(channel_Name.getChannelName())) {
                            return;
                        }
                        hasLoadedChannelLogo = true;
                        imgLiveIcon.setImageDrawable(resource);
                        imgLiveIcon.setVisibility(View.VISIBLE);
                        syncTopRightLogoVisibility();
                        lastLoadedLogoChannel = targetName;
                        LOG.i("echo-live-logo-ok:" + targetName);
                    }

                    @Override
                    public void onLoadFailed(@androidx.annotation.Nullable android.graphics.drawable.Drawable errorDrawable) {
                        if (activeLogoTarget != this || channel_Name == null || !targetName.equals(channel_Name.getChannelName())) {
                            return;
                        }
                        hasLoadedChannelLogo = false;
                        imgLiveIcon.setImageDrawable(null);
                        imgLiveIcon.setVisibility(View.GONE);
                        syncTopRightLogoVisibility();
                        lastLoadedLogoChannel = "";
                        LOG.i("echo-live-logo-fail:" + targetName + " url=" + primaryUrl);
                    }

                    @Override
                    public void onLoadCleared(@androidx.annotation.Nullable android.graphics.drawable.Drawable placeholder) {
                        if (activeLogoTarget == this) {
                            imgLiveIcon.setImageDrawable(null);
                        }
                    }
                };
        activeLogoTarget = target;

        com.bumptech.glide.RequestBuilder<android.graphics.drawable.Drawable> req =
                com.bumptech.glide.Glide.with(this)
                        .load(primaryUrl)
                        .diskCacheStrategy(com.bumptech.glide.load.engine.DiskCacheStrategy.ALL)
                        .dontAnimate();
        if (!TextUtils.isEmpty(fallbackUrl)) {
            req = req.error(
                    com.bumptech.glide.Glide.with(this)
                            .load(fallbackUrl)
                            .diskCacheStrategy(com.bumptech.glide.load.engine.DiskCacheStrategy.ALL)
                            .dontAnimate()
            );
        }
        req.into(target);
    }


    /** EPG 面板是否展开（把手合并为单个切换按钮后用它判断收起/展开）。 */
    private boolean isEpgPanelExpanded() {
        return divEpg != null && divEpg.getVisibility() == View.VISIBLE;
    }

    /** 展开 EPG 面板（原 divLoadEpgRight 的逻辑，把手保持可见以便再次点击收起）。 */
    private void expandEpgPanel() {
        if (epgListAdapter.getData() == null || epgListAdapter.getData().isEmpty()) {
            updateEpgPanelState(false);
            return;
        }
        mHandler.removeCallbacks(mHideChannelListRun);
        mHandler.postDelayed(mHideChannelListRun, postTimeout);
        mChannelGroupView.setVisibility(View.GONE);
        divEpg.setVisibility(View.VISIBLE);
        mRightEpgList.setVisibility(View.VISIBLE);
        liveChannelItemAdapter.setFocusedChannelIndex(-1);
        epgListAdapter.notifyDataSetChanged();
        refreshEpgHandle();
        mRightEpgList.post(new Runnable() {
            @Override
            public void run() {
                focusCurrentEpgInMenu();
            }
        });
    }

    /** 收起 EPG 面板，回到频道列表（原 divLoadEpgLeft 的逻辑）。 */
    private void collapseEpgPanel() {
        mHandler.removeCallbacks(mHideChannelListRun);
        mHandler.postDelayed(mHideChannelListRun, postTimeout);
        mChannelGroupView.setVisibility(View.VISIBLE);
        divEpg.setVisibility(View.GONE);
        refreshEpgHandle();
        focusCurrentChannelInMenu();
    }

    /** 按 EPG 展开状态刷新把手文字与无障碍描述。 */
    private void refreshEpgHandle() {
        if (tv_arrow == null) return;
        boolean expanded = isEpgPanelExpanded();
        tv_arrow.setText(expanded ? R.string._epg_collapse_ : R.string._epg_label_);
        divLoadEpg.setContentDescription(getString(expanded ? R.string.cd_collapse_epg : R.string.cd_expand_epg));
    }

    /** 单个把手点击：按当前状态展开或收起 EPG。 */
    private void toggleEpgPanel() {
        if (isEpgPanelExpanded()) {
            collapseEpgPanel();
        } else {
            expandEpgPanel();
        }
    }


    @Override
    public void onBackPressed() {
        if (tvLeftChannelListLayout.getVisibility() == View.VISIBLE) {
            mHandler.removeCallbacks(mHideChannelListRun);
            mHandler.post(mHideChannelListRun);
        } else if (tvRightSettingLayout.getVisibility() == View.VISIBLE) {
            mHandler.removeCallbacks(mHideSettingLayoutRun);
            mHandler.post(mHideSettingLayoutRun);
        } else if( backcontroller.getVisibility() == View.VISIBLE){ //
            backcontroller.setVisibility(View.GONE);
        }else if(isBack){
            isBack = false;
            isSHIYI = false;
            if (currentLiveChannelItem != null && mVideoView != null) {
                mVideoView.release();
                mVideoView.setUrl(wrapLivePlayUrl(currentLiveChannelItem.getUrl()), liveChannelHeader());
                mVideoView.start();
                showProgressBars(false);
            } else {
                playChannel(currentChannelGroupIndex, currentLiveChannelIndex, false);
            }
        }else {
            mHandler.removeCallbacks(mConnectTimeoutChangeSourceRun);
            mHandler.removeCallbacks(mUpdateNetSpeedRun);
            exitingLivePlay = true;
            super.onBackPressed();
        }
    }

    private final Runnable mPlaySelectedChannel = new Runnable() {
        @Override
        public void run() {
            int currentTotal = 0;
            int groupIndex = 0;
            int channelIndex = -1;
            for (LiveChannelGroup group : liveChannelGroupList) {
                int groupChannelCount = group.getLiveChannels().size();
                if (currentTotal + groupChannelCount >= selectedChannelNumber) {
                    channelIndex = selectedChannelNumber - currentTotal - 1; // 转换为0-based索引
                    break;
                }
                currentTotal += groupChannelCount;
                groupIndex++;
            }
            tvSelectedChannel.setVisibility(View.INVISIBLE);
            tvSelectedChannel.setText("");
            if(channelIndex>=0){
                loadChannelGroupDataAndPlay(groupIndex,channelIndex);
            }else {
                playChannel(currentChannelGroupIndex, currentLiveChannelIndex, false);
            }
            selectedChannelNumber = 0;
        }
    };

    /**
     * L08: 无歧义时立即提交，有歧义时保留 2500ms 等待。
     * 规则：当前输入的号码乘以 10 后超出总频道数，则无歧义。
     */
    private void scheduleNumericCommit() {
        mHandler.removeCallbacks(mPlaySelectedChannel);
        int totalChannels = 0;
        for (LiveChannelGroup group : liveChannelGroupList) {
            totalChannels += group.getLiveChannels().size();
        }
        if (totalChannels == 0 || selectedChannelNumber * 10 > totalChannels) {
            // 无歧义：再按一位也超出范围，立即提交
            mHandler.post(mPlaySelectedChannel);
        } else {
            // 有歧义：等待下一位数字
            mHandler.postDelayed(mPlaySelectedChannel, 2500);
        }
    }

    private String findChannelNameByNumber(int channelNumber) {
        if (channelNumber <= 0 || liveChannelGroupList == null) return "";
        int offset = 0;
        for (LiveChannelGroup group : liveChannelGroupList) {
            if (group == null || group.getLiveChannels() == null) continue;
            for (LiveChannelItem item : group.getLiveChannels()) {
                offset++;
                if (offset == channelNumber) {
                    return item == null || item.getChannelName() == null ? "" : item.getChannelName();
                }
            }
        }
        return "";
    }

    @SuppressLint("SetTextI18n")
    private void numericKeyDown(int digit) {
        selectedChannelNumber = selectedChannelNumber * 10 + digit;
        String previewName = findChannelNameByNumber(selectedChannelNumber);
        tvSelectedChannel.setText(com.github.tvbox.osc.player.LiveChannelNavigator.formatNumericPreview(selectedChannelNumber, previewName));
        ll_right_top_loading.setVisibility(View.GONE);
        ll_right_top_huikan.setVisibility(View.GONE);
        tvSelectedChannel.setVisibility(View.VISIBLE);

        // L08: 无歧义立即提交，有歧义保留 2500ms 等待
        scheduleNumericCommit();
    }

    private final Handler mmHandler = new Handler();
    private long lastDpadSwitchAt = 0L;
    private boolean numericChannelSubmitted = false;
    private boolean longPressTriggered = false;
    private Runnable mLongPressRunnable;
    private static final long LONG_PRESS_DELAY = 800;

    private void cancelOkLongPress() {
        if (mLongPressRunnable != null) {
            mmHandler.removeCallbacks(mLongPressRunnable);
            mLongPressRunnable = null;
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int keyCode = event.getKeyCode();
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            if (keyCode == KeyEvent.KEYCODE_BACK) {
                cancelOkLongPress();
                longPressTriggered = false;
            }
            if (tvLeftChannelListLayout.getVisibility() == View.VISIBLE) {
                if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && isFocusInView(mChannelGroupView)) {
                    focusChannelFromSelectedGroup();
                    return true;
                }
                if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && isFocusInView(mLiveChannelView)) {
                    expandEpgPanel();
                    return true;
                }
                if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT && isFocusInView(mRightEpgList)) {
                    collapseEpgPanel();
                    return true;
                }
                if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && !isFocusInView(mLiveChannelView) && !isFocusInView(mRightEpgList)) {
                    focusCurrentGroupInMenu();
                    return true;
                }
            }
            if (tvRightSettingLayout.getVisibility() == View.VISIBLE) {
                if (isFocusInView(mSettingGroupView)) {
                    if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                        focusSettingItemList();
                        return true;
                    }
                    if (keyCode == KeyEvent.KEYCODE_DPAD_UP && mSettingGroupView.getSelectedPosition() <= 0) {
                        focusSettingItemList();
                        return true;
                    }
                } else if (isFocusInView(mSettingItemView)) {
                    if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                        focusCurrentSettingGroupItem();
                        return true;
                    }
                    int itemCount = liveSettingItemAdapter == null ? 0 : liveSettingItemAdapter.getData().size();
                    if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN && (itemCount == 0 || mSettingItemView.getSelectedPosition() >= itemCount - 1)) {
                        focusCurrentSettingGroupItem();
                        return true;
                    }
                }
            }
            if (keyCode == KeyEvent.KEYCODE_MENU || keyCode == KeyEvent.KEYCODE_INFO || keyCode == KeyEvent.KEYCODE_HELP) {
                showSettingGroup();
                return true;
            } else if (!isListOrSettingLayoutVisible()) {
                long nowMs = System.currentTimeMillis();
                switch (keyCode) {
                    case KeyEvent.KEYCODE_DPAD_UP:
                    case KeyEvent.KEYCODE_CHANNEL_UP:
                    case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
                        if (event.getRepeatCount() > 0 && nowMs - lastDpadSwitchAt < 250L) return true;
                        lastDpadSwitchAt = nowMs;
                        if (Hawk.get(HawkConfig.LIVE_CHANNEL_REVERSE, false))
                            playNext();
                        else
                            playPrevious();
                        return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN:
                    case KeyEvent.KEYCODE_CHANNEL_DOWN:
                    case KeyEvent.KEYCODE_MEDIA_NEXT:
                        if (event.getRepeatCount() > 0 && nowMs - lastDpadSwitchAt < 250L) return true;
                        lastDpadSwitchAt = nowMs;
                        if (Hawk.get(HawkConfig.LIVE_CHANNEL_REVERSE, false))
                            playPrevious();
                        else
                            playNext();
                        return true;
                    case KeyEvent.KEYCODE_DPAD_LEFT:
                        if(isBack){
                            showProgressBars(true);
                        }else{
                            if (event.getRepeatCount() > 0 && nowMs - lastDpadSwitchAt < 250L) return true;
                            lastDpadSwitchAt = nowMs;
                            playPreSource();
                        }
                        return true;
                    case KeyEvent.KEYCODE_DPAD_RIGHT:
                        if(isBack){
                            showProgressBars(true);
                        }else{
                            if (event.getRepeatCount() > 0 && nowMs - lastDpadSwitchAt < 250L) return true;
                            lastDpadSwitchAt = nowMs;
                            playNextSource();
                        }
                        return true;
                    case KeyEvent.KEYCODE_DPAD_CENTER:
                    case KeyEvent.KEYCODE_ENTER:
                    case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                        // L08: 数字输入中按确认键立即提交，不再等 2500ms；抑制紧随的 ACTION_UP 打开列表
                        if (selectedChannelNumber > 0) {
                            numericChannelSubmitted = true;
                            mHandler.removeCallbacks(mPlaySelectedChannel);
                            mHandler.post(mPlaySelectedChannel);
                            return true;
                        }
                        break;
                    default:
                        if (keyCode >= KeyEvent.KEYCODE_0 && keyCode <= KeyEvent.KEYCODE_9) {
                            keyCode -= KeyEvent.KEYCODE_0;
                        } else if ( keyCode >= KeyEvent.KEYCODE_NUMPAD_0 && keyCode <= KeyEvent.KEYCODE_NUMPAD_9) {
                            keyCode -= KeyEvent.KEYCODE_NUMPAD_0;
                        } else {
                            break;
                        }
                        numericKeyDown(keyCode);
                        return true;
                }
            }
        } else if (event.getAction() == KeyEvent.ACTION_UP) {
            if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
                // dispatchKeyEvent 会拦截 ACTION_UP 而不走 onKeyUp，必须在此取消长按定时，防止松手后误弹右侧设置菜单
                cancelOkLongPress();
                if (longPressTriggered) {
                    longPressTriggered = false;
                    return true;
                }
                if (!isListOrSettingLayoutVisible() && event.getRepeatCount() == 0) {
                    if (numericChannelSubmitted) {
                        numericChannelSubmitted = false;
                        return true;
                    }
                    showChannelList();
                    return true;
                }
            }
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if ((keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) && event.getRepeatCount() == 0) {
            cancelOkLongPress();
            longPressTriggered = false;
            mLongPressRunnable = new Runnable() {
                @Override
                public void run() {
                    longPressTriggered = true;
                    mLongPressRunnable = null;
                    showSettingGroup(); //实现长按调出菜单
                }
            };
            mmHandler.postDelayed(mLongPressRunnable, LONG_PRESS_DELAY);
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
            cancelOkLongPress();
            longPressTriggered = false;
        }
        return super.onKeyUp(keyCode, event);
    }

    private com.github.tvbox.osc.player.TvAudioFocusHelper audioFocusHelper;

    private com.github.tvbox.osc.player.TvAudioFocusHelper ensureAudioFocusHelper() {
        if (audioFocusHelper == null) {
            audioFocusHelper = new com.github.tvbox.osc.player.TvAudioFocusHelper(
                    this,
                    new com.github.tvbox.osc.player.TvAudioFocusHelper.Listener() {
                        @Override
                        public void onPauseForAudioFocus() {
                            if (mVideoView != null && mVideoView.isPlaying()) {
                                mVideoView.pause();
                            }
                        }

                        @Override
                        public void onResumeForAudioFocus() {
                            if (mVideoView != null && !mUserPaused) {
                                mVideoView.resume();
                            }
                        }

                        @Override
                        public void onDuckVolume(boolean duck) {
                            if (mVideoView != null) {
                                float vol = duck ? 0.2f : 1.0f;
                                mVideoView.setVolume(vol, vol);
                            }
                        }
                    });
        }
        return audioFocusHelper;
    }

    @Override
    protected void onResume() {
        super.onResume();
        Hawk.put(HawkConfig.PLAYER_IS_LIVE, true);
        exitingLivePlay = false;
        ensureAudioFocusHelper().requestFocus();
        if (mVideoView != null && !mUserPaused) {
            mVideoView.setMute(false);
            mVideoView.resume();
        }
    }


    @Override
    protected void onPause() {
        super.onPause();
        cancelOkLongPress();
        longPressTriggered = false;
        mHandler.removeCallbacks(mConnectTimeoutChangeSourceRun);
        mHandler.removeCallbacks(mFirstFrameTimeoutRun);
        mHandler.removeCallbacks(mBufferingTimeoutRun);
        if (audioFocusHelper != null) audioFocusHelper.abandonFocus();
        if (mVideoView != null) {
            if (exitingLivePlay) {
                mVideoView.setMute(true);
            }
            mVideoView.pause();
        }
    }

    @Override
    protected void onDestroy() {
        if (audioFocusHelper != null) audioFocusHelper.abandonFocus();
        super.onDestroy();
        OkGo.getInstance().cancelTag("live_list");
        if (activeEpgCall != null) {
            activeEpgCall.cancel();
            activeEpgCall = null;
        }
        Hawk.put(HawkConfig.PLAYER_IS_LIVE, false);
        com.github.tvbox.osc.util.HlsCacheProxy.clear();
        hideSwitchChannelSnapshot();
        // 清空换台徽标/快照层缓冲调度的 Handler 队列
        if (mChannelSwitchIndicator != null) mChannelSwitchIndicator.release();
        if (mSnapshotLoadingIndicator != null) mSnapshotLoadingIndicator.release();
        if (mVideoView != null) {
            mVideoView.release();
            mVideoView = null;
        }
        mHandler.removeCallbacksAndMessages(null);
        mmHandler.removeCallbacksAndMessages(null);
        snapshotExecutor.shutdownNow();
        liveScriptExecutor.shutdownNow();
        if (countDownTimer != null) {
            countDownTimer.cancel();
            countDownTimer = null;
        }
        if (countDownTimer3 != null) {
            countDownTimer3.cancel();
            countDownTimer3 = null;
        }
        channel_Name = null;
        LoadingCallback.unbindRetry(this);
    }

    private void showChannelList() {
        if (tvRightSettingLayout.getVisibility() == View.VISIBLE) {
            mHandler.removeCallbacks(mHideSettingLayoutRun);
            mHandler.post(mHideSettingLayoutRun);
            return;
        }
        if(liveChannelGroupList.isEmpty()) return;
        if (tvLeftChannelListLayout.getVisibility() == View.INVISIBLE) {
            if(currentLiveLookBackIndex>-1){
                mRightEpgList.setSelectedPosition(currentLiveLookBackIndex);
                mRightEpgList.post(new Runnable() {
                    @Override
                    public void run() {
                        mRightEpgList.smoothScrollToPosition(currentLiveLookBackIndex);
                    }
                });
            }
            refreshChannelList(currentChannelGroupIndex);

            mHandler.postDelayed(mFocusCurrentChannelAndShowChannelList, 50);
        }
        else {
            mHandler.removeCallbacks(mHideChannelListRun);
            mHandler.post(mHideChannelListRun);
        }
    }

    private int mLastChannelGroupIndex = -1;
    private List<LiveChannelItem> mLastChannelList = new ArrayList<>();

    private void refreshChannelList(int currentChannelGroupIndex) {
        List<LiveChannelItem> newChannels = getLiveChannels(currentChannelGroupIndex);
        // 2. 判断数据是否变化
        if (currentChannelGroupIndex == mLastChannelGroupIndex
                && isSameData(newChannels, mLastChannelList)) {
            return; // 数据未变化，跳过刷新 解决部分直播频道过多时卡顿
        }
        if (currentLiveChannelIndex > -1){
            mLiveChannelView.scrollToPosition(currentLiveChannelIndex);
            mLiveChannelView.setSelection(currentLiveChannelIndex);
        }
        mChannelGroupView.scrollToPosition(currentChannelGroupIndex);
        mChannelGroupView.setSelection(currentChannelGroupIndex);
        mLastChannelGroupIndex = currentChannelGroupIndex;
        mLastChannelList = new ArrayList<>(newChannels);
        liveChannelItemAdapter.setNewData(newChannels);
    }

    // 对比两个列表内容是否相同
    private boolean isSameData(List<LiveChannelItem> list1, List<LiveChannelItem> list2) {
//        return list1.size() == list2.size();
        if (list1 == list2) return true;
        if (list1 == null || list2 == null || list1.size() != list2.size()) return false;
        for (int i = 0; i < list1.size(); i++) {
            if (!list1.get(i).equals(list2.get(i))) {
                return false;
            }
        }
        return true;
    }

    private Runnable mFocusCurrentChannelAndShowChannelList = new Runnable() {
        @Override
        public void run() {
            if (mChannelGroupView.isScrolling() || mLiveChannelView.isScrolling() || mChannelGroupView.isComputingLayout() || mLiveChannelView.isComputingLayout()) {
                mHandler.postDelayed(this, 100);
            } else {
                tvLeftChannelListLayout.animate().cancel();
                ViewGroup.MarginLayoutParams params = (ViewGroup.MarginLayoutParams) tvLeftChannelListLayout.getLayoutParams();
                if (params.leftMargin != 0) {
                    params.leftMargin = 0;
                    tvLeftChannelListLayout.setLayoutParams(params);
                }
                int panelWidth = livePanelSlideWidth(tvLeftChannelListLayout, params);
                hideCenterLoadingOverlays();
                if (ll_epg != null) ll_epg.setVisibility(View.GONE);
        syncTopRightLogoVisibility();
                tvLeftChannelListLayout.setVisibility(View.VISIBLE);
                focusCurrentGroupInMenu();
                long duration = livePanelAnimationDuration();
                Runnable finishAction = new Runnable() {
                    @Override
                    public void run() {
                        focusCurrentGroupInMenu();
                        mHandler.removeCallbacks(mHideChannelListRun);
                        mHandler.postDelayed(mHideChannelListRun, postTimeout);
                    }
                };
                if (duration == 0L) {
                    tvLeftChannelListLayout.setTranslationX(0f);
                    finishAction.run();
                } else {
                    tvLeftChannelListLayout.setTranslationX(-panelWidth);
                    tvLeftChannelListLayout.animate()
                            .translationX(0f)
                            .setDuration(duration)
                            .setInterpolator(PathInterpolatorCompat.create(0.2f, 0f, 0f, 1f))
                            .withEndAction(finishAction)
                            .start();
                }
            }
        }
    };

    private boolean isFocusInView(View view) {
        View focused = getCurrentFocus();
        return focused != null && view != null && (focused == view || isChildOf(view, focused));
    }

    private boolean isChildOf(View parent, View child) {
        View current = child;
        while (current != null) {
            if (current == parent) return true;
            if (!(current.getParent() instanceof View)) return false;
            current = (View) current.getParent();
        }
        return false;
    }

    private void focusRecyclerPosition(TvRecyclerView recyclerView, int position) {
        if (recyclerView == null || position < 0) return;
        recyclerView.scrollToPosition(position);
        recyclerView.setSelection(position);
        requestRecyclerItemFocus(recyclerView, position, 0);
    }

    private void focusCurrentGroupInMenu() {
        if (currentChannelGroupIndex < 0) return;
        mChannelGroupView.setVisibility(View.VISIBLE);
        divEpg.setVisibility(View.GONE);
        divLoadEpg.setVisibility(View.GONE);
        liveChannelGroupAdapter.setSelectedGroupIndex(currentChannelGroupIndex);
        liveChannelItemAdapter.setSelectedChannelIndex(currentLiveChannelIndex);
        liveChannelGroupAdapter.setFocusedGroupIndex(currentChannelGroupIndex);
        liveChannelItemAdapter.setFocusedChannelIndex(-1);
        epgListAdapter.setFocusedEpgIndex(-1);
        mLiveChannelView.clearFocus();
        mRightEpgList.clearFocus();
        focusRecyclerPosition(mChannelGroupView, currentChannelGroupIndex);
    }

    private void focusEpgPosition(int position) {
        if (mRightEpgList == null || position < 0) return;
        RecyclerView.LayoutManager layoutManager = mRightEpgList.getLayoutManager();
        if (layoutManager instanceof LinearLayoutManager) {
            int offset = Math.max(0, (mRightEpgList.getHeight() - getResources().getDimensionPixelSize(R.dimen.ts_100)) / 2);
            ((LinearLayoutManager) layoutManager).scrollToPositionWithOffset(position, offset);
        } else {
            mRightEpgList.scrollToPosition(position);
        }
        mRightEpgList.setSelection(position);
        requestRecyclerItemFocus(mRightEpgList, position, 0);
    }

    private void requestRecyclerItemFocus(TvRecyclerView recyclerView, int position, int retryCount) {
        recyclerView.post(new Runnable() {
            @Override
            public void run() {
                RecyclerView.ViewHolder holder = recyclerView.findViewHolderForAdapterPosition(position);
                if (holder != null) {
                    holder.itemView.requestFocus();
                } else if (retryCount < 3) {
                    requestRecyclerItemFocus(recyclerView, position, retryCount + 1);
                }
            }
        });
    }

    private void focusCurrentChannelInMenu() {
        if (currentChannelGroupIndex < 0 || currentLiveChannelIndex < 0) return;
        if (liveChannelGroupAdapter.getSelectedGroupIndex() != currentChannelGroupIndex) {
            liveChannelGroupAdapter.setSelectedGroupIndex(currentChannelGroupIndex);
            liveChannelItemAdapter.setNewData(getLiveChannels(currentChannelGroupIndex));
            mLastChannelGroupIndex = currentChannelGroupIndex;
            mLastChannelList = new ArrayList<>(getLiveChannels(currentChannelGroupIndex));
        }
        liveChannelGroupAdapter.setFocusedGroupIndex(-1);
        liveChannelItemAdapter.setSelectedChannelIndex(currentLiveChannelIndex);
        liveChannelItemAdapter.setFocusedChannelIndex(currentLiveChannelIndex);
        focusRecyclerPosition(mLiveChannelView, currentLiveChannelIndex);
    }

    private void focusChannelFromSelectedGroup() {
        int groupIndex = liveChannelGroupAdapter.getSelectedGroupIndex();
        if (groupIndex < 0) groupIndex = currentChannelGroupIndex;
        if (groupIndex < 0 || groupIndex >= liveChannelGroupList.size()) return;
        if (isNeedInputPassword(groupIndex)) {
            showPasswordDialog(groupIndex, -1);
            return;
        }
        if (mChannelGroupView.getVisibility() != View.VISIBLE) return;
        int channelIndex = groupIndex == currentChannelGroupIndex && currentLiveChannelIndex >= 0 ? currentLiveChannelIndex : 0;
        liveChannelItemAdapter.setNewData(getLiveChannels(groupIndex));
        liveChannelGroupAdapter.setSelectedGroupIndex(groupIndex);
        liveChannelGroupAdapter.setFocusedGroupIndex(-1);
        liveChannelItemAdapter.setSelectedChannelIndex(groupIndex == currentChannelGroupIndex ? currentLiveChannelIndex : -1);
        liveChannelItemAdapter.setFocusedChannelIndex(channelIndex);
        focusRecyclerPosition(mLiveChannelView, channelIndex);
    }

    private void focusCurrentEpgInMenu() {
        if (mRightEpgList == null || epgListAdapter == null || epgListAdapter.getData() == null || epgListAdapter.getData().isEmpty()) return;
        syncCurrentEpgSelection(true);
    }

    private Runnable mHideChannelListRun = new Runnable() {
        @Override
        public void run() {
            if (tvLeftChannelListLayout.getVisibility() == View.VISIBLE) {
                tvLeftChannelListLayout.animate().cancel();
                ViewGroup.MarginLayoutParams params = (ViewGroup.MarginLayoutParams) tvLeftChannelListLayout.getLayoutParams();
                int panelWidth = livePanelSlideWidth(tvLeftChannelListLayout, params);
                long duration = livePanelAnimationDuration();
                Runnable finishAction = new Runnable() {
                    @Override
                    public void run() {
                        tvLeftChannelListLayout.setVisibility(View.INVISIBLE);
                    }
                };
                if (duration == 0L) {
                    tvLeftChannelListLayout.setTranslationX(-panelWidth);
                    finishAction.run();
                } else {
                    tvLeftChannelListLayout.animate()
                            .translationX(-panelWidth)
                            .setDuration(duration)
                            .setInterpolator(PathInterpolatorCompat.create(0.2f, 0f, 0f, 1f))
                            .withEndAction(finishAction)
                            .start();
                }
            }
        }
    };

    private void showChannelInfo() {
        String infoText = String.format(Locale.getDefault(), "%d %s %s(%d/%d)", currentLiveChannelItem.getChannelNum(),
                currentLiveChannelItem.getChannelName(), currentLiveChannelItem.getSourceName(),
                currentLiveChannelItem.getSourceIndex() + 1, currentLiveChannelItem.getSourceNum());
        if (mVideoView != null) {
            int[] sz = mVideoView.getVideoSize();
            if (sz != null && sz.length >= 2 && sz[0] > 0 && sz[1] > 0) {
                infoText += "  " + com.github.tvbox.osc.player.controller.VodController.formatQualityBadge(sz[0], sz[1]);
            }
        }
        tvChannelInfo.setText(infoText);

        FrameLayout.LayoutParams lParams = new FrameLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        if (tvRightSettingLayout.getVisibility() == View.VISIBLE) {
            lParams.gravity = Gravity.LEFT;
            lParams.leftMargin = 60;
            lParams.topMargin = 30;
        } else {
            lParams.gravity = Gravity.RIGHT;
            lParams.rightMargin = 60;
            lParams.topMargin = 30;
        }
        tvChannelInfo.setLayoutParams(lParams);

        tvChannelInfo.setVisibility(View.VISIBLE);
        mHandler.removeCallbacks(mHideChannelInfoRun);
        mHandler.postDelayed(mHideChannelInfoRun, 3000);
    }

    private Runnable mHideChannelInfoRun = new Runnable() {
        @Override
        public void run() {
            tvChannelInfo.setVisibility(View.INVISIBLE);
        }
    };

    private JsonObject catchup=null;
    private Boolean hasCatchup=false;
    private String logoUrl=null;
    private void initLiveObj(){
        catchup = null;
        hasCatchup = false;
        logoUrl = null;
        int position=ApiConfig.getLiveGroupIndex();
        JsonArray live_groups=Hawk.get(HawkConfig.LIVE_GROUP_LIST,new JsonArray());
        if (live_groups == null || live_groups.size() == 0 || position < 0 || position >= live_groups.size()) {
            return;
        }
        JsonObject livesOBJ = live_groups.get(position).getAsJsonObject();
        String type = livesOBJ.has("type")?livesOBJ.get("type").getAsString():"0";

        if(livesOBJ.has("catchup")){
            catchup = livesOBJ.getAsJsonObject("catchup");
            LOG.i("echo-catchup :"+ catchup.toString());
            hasCatchup=true;
        }
        if(livesOBJ.has("logo")){
            logoUrl = livesOBJ.get("logo").getAsString();
        }
        if(type.equals("3")){
            String py_jar="";
            if(livesOBJ.has("jar")){
                py_jar=livesOBJ.has("jar")?livesOBJ.get("jar").getAsString():"";

            }else if(livesOBJ.has("api")){
                py_jar=livesOBJ.has("api")?livesOBJ.get("api").getAsString():"";
//                String ext = livesOBJ.has("ext")?livesOBJ.get("ext").getAsJsonObject().toString():"";
                String ext="";
                if(livesOBJ.has("ext") && (livesOBJ.get("ext").isJsonObject() || livesOBJ.get("ext").isJsonArray())){
                    ext=livesOBJ.get("ext").toString();
                }else {
                    ext= DefaultConfig.safeJsonString(livesOBJ, "ext", "");
                }
                LOG.i("echo-ext:"+ext);
                if(!ext.isEmpty())py_jar=py_jar+"?extend="+ext;
            }
            ApiConfig.get().setLiveJar(py_jar);
        }
    }

    private HashMap<String,String> liveWebHeader()
    {
        return Hawk.get(HawkConfig.LIVE_WEB_HEADER);
    }

    private String wrapLivePlayUrl(String url) {
        if (TextUtils.isEmpty(url)) return url;
        String lower = url.toLowerCase();
        if (!lower.contains(".m3u8")) return url;
        if (url.contains("/hls?url=")) return url;
        // Exo/系统播放器自带 HLS 边下边播。整片代理会把 11MB 攒完再给，必然一卡一开。
        if (livePlayerManager == null || !livePlayerManager.isIjkPlayer()) {
            LOG.i("echo-live-hls-skip-wrap pl=" + (livePlayerManager == null ? -1 : livePlayerManager.getLivePlayerType()) + " url:" + url);
            return url;
        }
        // 修复卡碟: 直播HLS整片代理默认关闭。仅当用户在设置中手动开启(LIVE_HLS_PROXY=true)才走代理。
        // 该代理会攒满整个分片(实测5.3MB/片)再喂给IJK, 大分片源会画面卡碟+声音断续。
        if (!Hawk.get(HawkConfig.LIVE_HLS_PROXY, false)) {
            LOG.i("echo-live-hls-proxy-off url:" + url);
            return url;
        }
        String wrapped = com.github.tvbox.osc.util.HlsCacheProxy.wrap(url, liveChannelHeader());
        LOG.i("echo-live-hls-wrap:" + wrapped);
        return wrapped == null ? url : wrapped;
    }

    private HashMap<String, String> liveChannelHeader() {
        if (currentLiveChannelItem == null) return liveWebHeader();
        HashMap<String, String> header = new HashMap<>();
        HashMap<String, String> liveHeader = liveWebHeader();
        if (liveHeader != null) header.putAll(liveHeader);
        if (currentLiveChannelItem.getHeaders() != null) {
            header.putAll(currentLiveChannelItem.getHeaders());
        }
        if (!currentLiveChannelItem.getChannelFormat().isEmpty()) {
            header.put(ExoMediaSourceHelper.HEADER_FORMAT, currentLiveChannelItem.getChannelFormat());
        }
        if (header.isEmpty()) return null;
        return header;
    }

    private boolean currentChannelHasCatchup() {
        return currentLiveChannelItem != null && currentLiveChannelItem.hasCatchup();
    }

    private JsonObject currentCatchup() {
        if (currentChannelHasCatchup()) return currentLiveChannelItem.getChannelCatchup();
        return catchup;
    }

    private boolean hasCurrentCatchupTemplate() {
        JsonObject obj = currentCatchup();
        return obj != null && obj.has("source") && obj.has("replace")
                && !obj.get("source").getAsString().isEmpty()
                && !obj.get("replace").getAsString().isEmpty();
    }

    private final java.util.concurrent.ExecutorService snapshotExecutor = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ponyo-live-snapshot");
        t.setDaemon(true);
        return t;
    });
    private final java.util.concurrent.ExecutorService liveScriptExecutor = java.util.concurrent.Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "ponyo-live-script");
        t.setDaemon(true);
        return t;
    });

    private void showSwitchChannelSnapshot() {
        if (switchChannelSnapshotImage != null && mVideoView != null) {
            final int gen = ++mSnapshotGeneration;
            final android.view.View renderView = mVideoView.getRenderView() != null ? mVideoView.getRenderView().getView() : null;
            if (renderView instanceof android.view.TextureView) {
                final android.view.TextureView tv = (android.view.TextureView) renderView;
                final int maxWidth = 480;
                final int maxHeight = 270;
                // 在主线程抓帧（TextureView.getBitmap 在释放期间从子线程调用存在竞态）
                Bitmap bitmap = null;
                try {
                    bitmap = tv.isAvailable() ? tv.getBitmap(maxWidth, maxHeight) : null;
                } catch (Throwable th) {
                    bitmap = null;
                }
                if (bitmap != null && gen == mSnapshotGeneration && !isFinishing() && !isDestroyed()) {
                    switchChannelSnapshotImage.setImageBitmap(bitmap);
                    switchChannelSnapshotImage.setVisibility(View.VISIBLE);
                }
            } else {
                // SurfaceView 等其他路径直接隐藏快照
                switchChannelSnapshotImage.setImageBitmap(null);
                switchChannelSnapshotImage.setVisibility(View.GONE);
            }
        }
        if (switchChannelSnapshotOverlay != null) {
            switchChannelSnapshotOverlay.setVisibility(View.VISIBLE);
        }
        // 快照层内的 48mm 涟漪走 300ms 延迟：快速换台不闪 spinner
        if (mSnapshotLoadingIndicator != null) mSnapshotLoadingIndicator.show();
    }

    private void hideSwitchChannelSnapshot() {
        mSnapshotGeneration++;
        if (switchChannelSnapshotOverlay != null) {
            switchChannelSnapshotOverlay.setVisibility(View.GONE);
        }
        if (mSnapshotLoadingIndicator != null) mSnapshotLoadingIndicator.hide();
        if (switchChannelSnapshotImage != null) {
            switchChannelSnapshotImage.setImageBitmap(null);
            switchChannelSnapshotImage.setVisibility(View.GONE);
        }
    }

    private boolean playChannel(int channelGroupIndex, int liveChannelIndex, boolean changeSource) {
        if ((channelGroupIndex == currentChannelGroupIndex && liveChannelIndex == currentLiveChannelIndex && !changeSource)
                || (changeSource && currentLiveChannelItem.getSourceNum() == 1)) {
           // showChannelInfo();
            return true;
        }
        ArrayList<LiveChannelItem> groupChannels = getLiveChannels(channelGroupIndex);
        if (groupChannels == null || groupChannels.isEmpty() || liveChannelIndex < 0 || liveChannelIndex >= groupChannels.size()) {
            return false;
        }
        boolean showPreviousFrame = currentLiveChannelItem != null && mVideoView != null && mVideoView.isPlaying();
        allowLiveSwitchPlayer = true;
        liveHasStarted = false;
        liveSamePlayerReplayCount = 0;
        mRecentStallCount = 0;
        mStallWindowStart = 0L;
        mUserPaused = false;
        if (!changeSource) {
            currentChannelGroupIndex = channelGroupIndex;
            currentLiveChannelIndex = liveChannelIndex;
            currentLiveChannelItem = getLiveChannels(currentChannelGroupIndex).get(currentLiveChannelIndex);
            if (currentLiveChannelItem.getSourceNum() > 1 && currentLiveChannelItem.getChannelUrls() != null) {
                int bestIdx = liveRouteCooldown.pickInitialBestIndex(
                        currentLiveChannelItem.getChannelUrls(),
                        currentLiveChannelItem.getSourceIndex()
                );
                if (bestIdx != currentLiveChannelItem.getSourceIndex()) {
                    currentLiveChannelItem.setSourceIndex(bestIdx);
                }
            }
            Hawk.put(HawkConfig.LIVE_CHANNEL, currentLiveChannelItem.getChannelName());
            livePlayerManager.getLiveChannelPlayer(mVideoView, currentLiveChannelItem.getChannelName());
        }

        channel_Name = currentLiveChannelItem;
        currentLiveLookBackIndex=-1;
        epgListAdapter.setSelectedEpgIndex(-1);
        isSHIYI=false;
        isBack = false;
        if(hasCatchup || currentChannelHasCatchup() || currentLiveChannelItem.getUrl().contains("PLTV/") || currentLiveChannelItem.getUrl().contains("TVOD/")){
            currentLiveChannelItem.setinclude_back(true);
        }else {
            currentLiveChannelItem.setinclude_back(false);
        }
        updateCurrentChannelIcon();
        showBottomEpg();
        backcontroller.setVisibility(View.GONE);
        ll_right_top_huikan.setVisibility(View.GONE);
        if(mVideoView!=null){
            if(liveChannelHeader()!=null)LOG.i("echo-"+liveChannelHeader().toString());
            if (showPreviousFrame) {
                showSwitchChannelSnapshot();
            } else {
                hideSwitchChannelSnapshot();
            }
            mVideoView.release();
            // 关键诊断日志：记录实际交给播放器的直播流地址，定位黑屏/无信号环节
            LOG.i("echo-live-url:" + currentLiveChannelItem.getUrl());
            mVideoView.setUrl(wrapLivePlayUrl(currentLiveChannelItem.getUrl()),liveChannelHeader());
            mVideoView.start();
            showResolutionAfterChannelSwitch();
        }
        loadEpgAfterChannelStarted();
        prefetchAdjacentChannelLogos();
        return true;
    }

    private void loadEpgAfterChannelStarted() {
        mHandler.removeCallbacks(mLoadEpgRun);
        if (!hasEpgAddress()) {
            updateEpgPanelState(false);
            return;
        }
        if (hasCurrentEpgCache()) {
            firstLiveEpgLoad = false;
            return;
        }
        if (firstLiveEpgLoad) {
            firstLiveEpgLoad = false;
            mHandler.postDelayed(mLoadEpgRun, EPG_LOAD_DELAY);
        } else {
            getEpg(new Date());
        }
    }

    private boolean hasCurrentEpgCache() {
        if (channel_Name == null || liveEpgDateAdapter == null || liveEpgDateAdapter.getSelectedIndex() < 0) return false;
        String currentEpgKey = channel_Name.getChannelName() + "_" + Objects.requireNonNull(liveEpgDateAdapter.getItem(liveEpgDateAdapter.getSelectedIndex())).getDatePresented();
        return hsEpg.containsKey(currentEpgKey);
    }

    private void playNext() {
        if (!isCurrentLiveChannelValid()) return;
        Integer[] groupChannelIndex = getNextChannel(1);
        playChannel(groupChannelIndex[0], groupChannelIndex[1], false);
    }

    private void playPrevious() {
        if (!isCurrentLiveChannelValid()) return;
        Integer[] groupChannelIndex = getNextChannel(-1);
        playChannel(groupChannelIndex[0], groupChannelIndex[1], false);
    }

    public void playPreSource() {
        if (!isCurrentLiveChannelValid()) return;
        if (currentLiveChannelItem.getSourceNum() > 1 && currentLiveChannelItem.getChannelUrls() != null) {
            int prevIdx = liveRouteCooldown.pickPrevBestIndex(
                    currentLiveChannelItem.getChannelUrls(),
                    currentLiveChannelItem.getSourceIndex()
            );
            currentLiveChannelItem.setSourceIndex(prevIdx);
        } else {
            currentLiveChannelItem.preSource();
        }
        playChannel(currentChannelGroupIndex, currentLiveChannelIndex, true);
    }

    public void playNextSource() {
        if (!isCurrentLiveChannelValid()) return;
        if (currentLiveChannelItem.getSourceNum() > 1 && currentLiveChannelItem.getChannelUrls() != null) {
            int nextIdx = liveRouteCooldown.pickNextBestIndex(
                    currentLiveChannelItem.getChannelUrls(),
                    currentLiveChannelItem.getSourceIndex()
            );
            currentLiveChannelItem.setSourceIndex(nextIdx);
        } else {
            currentLiveChannelItem.nextSource();
        }
        playChannel(currentChannelGroupIndex, currentLiveChannelIndex, true);
    }

    private void showLivePlaybackError() {
        ErrorCallback.bind(this,
                "当前频道无法播放",
                "已尝试可用线路和频道，仍未成功播放。",
                "重试当前频道",
                "选择频道",
                "已自动尝试多个线路与频道。",
                new ErrorCallback.ErrorActionListener() {
                    @Override
                    public void onPrimary() {
                        liveAutoSwitchChannelCount = 0;
                        if (currentLiveChannelItem != null) {
                            showSuccess();
                            restartCurrentLiveChannel();
                        } else {
                            retryLiveConfigLoad();
                        }
                    }

                    @Override
                    public void onSecondary() {
                        showSuccess();
                        showChannelList();
                    }
                });
        showError();
    }

    private void restartCurrentLiveChannel() {
        if (currentLiveChannelItem == null || mVideoView == null) {
            retryLiveConfigLoad();
            return;
        }
        currentLiveChangeSourceTimes = 0;
        mHandler.removeCallbacks(mConnectTimeoutChangeSourceRun);
        hideSwitchChannelSnapshot();
        mVideoView.release();
        mVideoView.setUrl(wrapLivePlayUrl(currentLiveChannelItem.getUrl()), liveChannelHeader());
        mVideoView.start();
        showResolutionAfterChannelSwitch();
    }

    //显示设置列表
    private void showSettingGroup() {
        if (tvLeftChannelListLayout.getVisibility() == View.VISIBLE) {
            mHandler.removeCallbacks(mHideChannelListRun);
            mHandler.post(mHideChannelListRun);
        }
        if (tvRightSettingLayout.getVisibility() == View.INVISIBLE) {
            //重新载入默认状态
            ApiConfig.get().refreshLiveApiHistoryItems();
            loadCurrentSourceList();
            liveSettingGroupAdapter.setNewData(getVisibleLiveSettingGroupList());
            liveSettingGroupAdapter.setSelectedGroupIndex(-1);
            int settingGroupIndex = getDefaultSettingGroupIndex();
            selectSettingGroup(settingGroupIndex, false);
            int settingGroupPosition = liveSettingGroupAdapter.findPositionByGroupIndex(settingGroupIndex);
            mSettingGroupView.scrollToPosition(settingGroupPosition < 0 ? 0 : settingGroupPosition);
            int settingItemIndex = currentLiveChannelItem == null ? 0 : currentLiveChannelItem.getSourceIndex();
            if (liveSettingItemAdapter.getData().isEmpty() || settingItemIndex < 0 || settingItemIndex >= liveSettingItemAdapter.getData().size()) {
                settingItemIndex = 0;
            }
            mSettingItemView.scrollToPosition(settingItemIndex);
            mHandler.postDelayed(mFocusAndShowSettingGroup, 50);
        } else {
            mHandler.removeCallbacks(mHideSettingLayoutRun);
            mHandler.post(mHideSettingLayoutRun);
        }
    }

    private void hideCenterLoadingOverlays() {
        if (mSnapshotLoadingIndicator != null) mSnapshotLoadingIndicator.hide();
        if (mVideoView != null) {
            View loadingBar = mVideoView.findViewWithTag("vod_control_loading");
            if (loadingBar != null) loadingBar.setVisibility(View.GONE);
            View loadingHint = mVideoView.findViewWithTag("vod_control_loading_hint");
            if (loadingHint != null) loadingHint.setVisibility(View.GONE);
        }
    }

    private void setRightTopOverlaysSuppressed(boolean suppressed) {
        if (suppressed) {
            hideCenterLoadingOverlays();
            if (ll_right_top_loading != null) ll_right_top_loading.setVisibility(View.GONE);
            if (ll_right_top_huikan != null) ll_right_top_huikan.setVisibility(View.GONE);
            if (ll_right_top_status != null) ll_right_top_status.setVisibility(View.GONE);
            if (ll_epg != null) ll_epg.setVisibility(View.GONE);
        syncTopRightLogoVisibility();
            if (tvChannelInfo != null) tvChannelInfo.setVisibility(View.GONE);
            if (mVideoView != null) {
                View pauseOverlay = mVideoView.findViewById(R.id.tv_pause_container);
                if (pauseOverlay != null) pauseOverlay.setVisibility(View.GONE);
            }
            if (tvRightSettingLayout != null) tvRightSettingLayout.bringToFront();
        } else {
            if (ll_right_top_status != null) ll_right_top_status.setVisibility(View.VISIBLE);
        }
    }

    private Runnable mFocusAndShowSettingGroup = new Runnable() {
        @Override
        public void run() {
            if (mSettingGroupView.isScrolling() || mSettingItemView.isScrolling() || mSettingGroupView.isComputingLayout() || mSettingItemView.isComputingLayout()) {
                mHandler.postDelayed(this, 100);
            } else {
                int settingGroupIndex = getDefaultSettingGroupIndex();
                int settingGroupPosition = liveSettingGroupAdapter.findPositionByGroupIndex(settingGroupIndex);
                RecyclerView.ViewHolder holder = mSettingGroupView.findViewHolderForAdapterPosition(settingGroupPosition < 0 ? 0 : settingGroupPosition);
                if (holder != null)
                    holder.itemView.requestFocus();
                tvRightSettingLayout.animate().cancel();
                ViewGroup.MarginLayoutParams params = (ViewGroup.MarginLayoutParams) tvRightSettingLayout.getLayoutParams();
                int edgeMargin = livePanelEdgeMargin();
                if (params.rightMargin != edgeMargin) {
                    params.rightMargin = edgeMargin;
                    tvRightSettingLayout.setLayoutParams(params);
                }
                int panelWidth = livePanelSlideWidth(tvRightSettingLayout, params) + edgeMargin;
                setRightTopOverlaysSuppressed(true);
                tvRightSettingLayout.setVisibility(View.VISIBLE);
                long duration = livePanelAnimationDuration();
                Runnable finishAction = new Runnable() {
                    @Override
                    public void run() {
                        mHandler.removeCallbacks(mHideSettingLayoutRun);
                        mHandler.postDelayed(mHideSettingLayoutRun, postTimeout);
                    }
                };
                if (duration == 0L) {
                    tvRightSettingLayout.setTranslationX(0f);
                    finishAction.run();
                } else {
                    tvRightSettingLayout.setTranslationX(panelWidth);
                    tvRightSettingLayout.animate()
                            .translationX(0f)
                            .setDuration(duration)
                            .setInterpolator(PathInterpolatorCompat.create(0.2f, 0f, 0f, 1f))
                            .withEndAction(finishAction)
                            .start();
                }
            }
        }
    };

    private Runnable mHideSettingLayoutRun = new Runnable() {
        @Override
        public void run() {
            if (tvRightSettingLayout.getVisibility() == View.VISIBLE) {
                tvRightSettingLayout.animate().cancel();
                ViewGroup.MarginLayoutParams params = (ViewGroup.MarginLayoutParams) tvRightSettingLayout.getLayoutParams();
                int panelWidth = livePanelSlideWidth(tvRightSettingLayout, params) + livePanelEdgeMargin();
                long duration = livePanelAnimationDuration();
                Runnable finishAction = new Runnable() {
                    @Override
                    public void run() {
                        tvRightSettingLayout.setVisibility(View.INVISIBLE);
                        liveSettingGroupAdapter.setSelectedGroupIndex(-1);
                        setRightTopOverlaysSuppressed(false);
                    }
                };
                if (duration == 0L) {
                    tvRightSettingLayout.setTranslationX(panelWidth);
                    finishAction.run();
                } else {
                    tvRightSettingLayout.animate()
                            .translationX(panelWidth)
                            .setDuration(duration)
                            .setInterpolator(PathInterpolatorCompat.create(0.2f, 0f, 0f, 1f))
                            .withEndAction(finishAction)
                            .start();
                }
            }
        }
    };

    private int livePanelSlideWidth(View panel, ViewGroup.MarginLayoutParams params) {
        if (panel != null && panel.getWidth() > 0) {
            return panel.getWidth();
        }
        if (params != null && params.width > 0) {
            return params.width;
        }
        return me.jessyan.autosize.utils.AutoSizeUtils.mm2px(this, 420);
    }

    private int livePanelEdgeMargin() {
        return (int) (20 * getResources().getDisplayMetrics().density + 0.5f);
    }

    private long livePanelAnimationDuration() {
        return com.github.tvbox.osc.util.MotionHelper.isReduceMotion() ? 0L : 200L;
    }

    //laodao 7天Epg数据绑定和展示
    private void initEpgListView() {
        mRightEpgList.setHasFixedSize(true);
        mRightEpgList.setLayoutManager(new com.github.tvbox.osc.ui.tv.widget.SafeLinearLayoutManager(this.mContext, 1, false));
        epgListAdapter = new LiveEpgAdapter();
        mRightEpgList.setAdapter(epgListAdapter);

        mRightEpgList.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(@NonNull RecyclerView recyclerView, int newState) {
                super.onScrollStateChanged(recyclerView, newState);
                mHandler.removeCallbacks(mHideChannelListRun);
                mHandler.postDelayed(mHideChannelListRun, postTimeout);
            }
        });
        //电视
        mRightEpgList.setOnItemListener(new TvRecyclerView.OnItemListener() {
            @Override
            public void onItemPreSelected(TvRecyclerView parent, View itemView, int position) {
                epgListAdapter.setFocusedEpgIndex(-1);
            }

            @Override
            public void onItemSelected(TvRecyclerView parent, View itemView, int position) {
                mHandler.removeCallbacks(mHideChannelListRun);
                mHandler.postDelayed(mHideChannelListRun, postTimeout);
                epgListAdapter.setFocusedEpgIndex(position);
            }

            @SuppressLint("NotifyDataSetChanged")
            @Override
            public void onItemClick(TvRecyclerView parent, View itemView, int position) {
                if(position==currentLiveLookBackIndex)return;
                currentLiveLookBackIndex=position;
                Date date = liveEpgDateAdapter.getSelectedIndex() < 0 ? new Date() :
                        liveEpgDateAdapter.getData().get(liveEpgDateAdapter.getSelectedIndex()).getDateParamVal();
                SimpleDateFormat dateFormat = new SimpleDateFormat("yyyyMMdd");
                dateFormat.setTimeZone(TimeZone.getTimeZone("GMT+8:00"));
                Epginfo selectedData = epgListAdapter.getItem(position);
                String targetDate = dateFormat.format(date);
                assert selectedData != null;
                String shiyiStartdate = targetDate + selectedData.originStart.replace(":", "") + "30";
                String shiyiEnddate = targetDate + selectedData.originEnd.replace(":", "") + "30";
                Date now = new Date();
                if(new Date().compareTo(selectedData.startdateTime) < 0){
                    return;
                }
                epgListAdapter.setSelectedEpgIndex(position);
                if (now.compareTo(selectedData.startdateTime) >= 0 && now.compareTo(selectedData.enddateTime) <= 0) {
                    mVideoView.release();
                    isSHIYI = false;
                    mVideoView.setUrl(wrapLivePlayUrl(currentLiveChannelItem.getUrl()),liveChannelHeader());
                    mVideoView.start();
                    epgListAdapter.setShiyiSelection(-1, false,timeFormat.format(date));
                    epgListAdapter.notifyDataSetChanged();
                    showProgressBars(false);
                    
                    // 选择当前节目后关闭 EPG 节目单
                    mHandler.removeCallbacks(mHideChannelListRun);
                    mHandler.postDelayed(mHideChannelListRun, 100);
                    return;
                }
                String shiyiUrl = currentLiveChannelItem.getUrl();
                if (now.compareTo(selectedData.startdateTime) < 0) {

                } else if(hasCatchup || currentChannelHasCatchup() || shiyiUrl.contains("PLTV/") || shiyiUrl.contains("TVOD/")){
                    shiyiUrl=shiyiUrl.replaceAll("/PLTV/", "/TVOD/");
                    mHandler.removeCallbacks(mHideChannelListRun);
                    mHandler.postDelayed(mHideChannelListRun, 100);
                    mVideoView.release();
                    shiyi_time = shiyiStartdate + "-" + shiyiEnddate;
                    isSHIYI = true;
                    //mCanSeek=true;
                    if(hasCurrentCatchupTemplate()){
                        JsonObject catchupObj = currentCatchup();
                        String replace=catchupObj.get("replace").getAsString();
                        String source=catchupObj.get("source").getAsString();
                        String[] parts = replace.split(",");
                        String left = parts.length > 0 ? parts[0].trim() : "";
                        String right = parts.length > 1 ? parts[1].trim() : "";
                        shiyiUrl = shiyiUrl.replaceAll(left, right);
                        // 已知参数
                        String startHHmm = selectedData.originStart.replace(":", "");
                        String endHHmm = selectedData.originEnd.replace(":", "");
                        // 正则表达式：匹配 ${(b)...} 或 ${(e)...}
                        Pattern pattern = getPattern("\\$\\{\\((b|e)\\)(.*?)\\}");
                        Matcher matcher = pattern.matcher(source);
                        Map<String, String> valueMap = new HashMap<>();
                        valueMap.put("b", targetDate + "T" + startHHmm);
                        valueMap.put("e", targetDate + "T" + endHHmm);
                        StringBuffer result = new StringBuffer();
                        while (matcher.find()) {
                            String type = matcher.group(1); // 捕获 b 或 e
                            String patternPart = matcher.group(2);
                            // 生成替换值（如 "20231023T1500"）
                            String replacement = valueMap.get(type);
                            // 将 ${(b)yyyyMMdd'T'HHmm} 替换为 "20231023T1500"
                            assert replacement != null;
                            matcher.appendReplacement(result, replacement);
                        }
                        matcher.appendTail(result);
                        LOG.i("echo-shiyiurl:"+shiyiUrl);
                        if(shiyiUrl.endsWith("&"))shiyiUrl=shiyiUrl.substring(0, shiyiUrl.length() - 1);
                        shiyiUrl += result.toString();
                    }else {
                        if (shiyiUrl.indexOf("?") <= 0) {
                            shiyiUrl += "?playseek=" + shiyi_time;
                        } else if (shiyiUrl.indexOf("playseek") > 0) {
                            shiyiUrl = shiyiUrl.replaceAll("playseek=(.*)", "playseek=" + shiyi_time);
                        } else {
                            shiyiUrl += "&playseek=" + shiyi_time;
                        }
                    }
                    LOG.i("echo-回看地址playUrl :"+ shiyiUrl);
                    playUrl = shiyiUrl;

                    mVideoView.setUrl(wrapLivePlayUrl(playUrl),liveChannelHeader());
                    mVideoView.start();
                    epgListAdapter.setShiyiSelection(position, true, timeFormat.format(date));
                    epgListAdapter.notifyDataSetChanged();
                    mRightEpgList.setSelectedPosition(position);
                    mRightEpgList.post(new Runnable() {
                        @Override
                        public void run() {
                            mRightEpgList.smoothScrollToPosition(position);
                        }
                    });
                    shiyi_time_c = (int) computeCatchupDurationSec(getTime(formatDate.format(nowday) +" " + selectedData.start + ":" +"30", formatDate.format(nowday) +" " + selectedData.end + ":" +"30"));
                    ViewGroup.LayoutParams lp =  iv_play.getLayoutParams();
                    int btnSize = getPlayButtonSizePx();
                    lp.width = btnSize;
                    lp.height = btnSize;
                    sBar = (SeekBar) findViewById(R.id.pb_progressbar);
                    sBar.setMax(safeTimeMs((long) shiyi_time_c * 1000));
                    sBar.setProgress(safeTimeMs(mVideoView.getCurrentPosition()));
                    tv_currentpos.setText(durationToString(safeTimeMs(mVideoView.getCurrentPosition())));
                    tv_duration.setText(durationToString(safeTimeMs((long) shiyi_time_c * 1000)));
                    showProgressBars(true);
                    isBack = true;
                }
            }
        });

        //手机/模拟器
        epgListAdapter.setOnItemClickListener(new BaseQuickAdapter.OnItemClickListener() {
            @SuppressLint("NotifyDataSetChanged")
            @Override
            public void onItemClick(BaseQuickAdapter adapter, View view, int position) {
                if(position==currentLiveLookBackIndex)return;
                currentLiveLookBackIndex=position;
                Date date = liveEpgDateAdapter.getSelectedIndex() < 0 ? new Date() :
                        liveEpgDateAdapter.getData().get(liveEpgDateAdapter.getSelectedIndex()).getDateParamVal();
                @SuppressLint("SimpleDateFormat") SimpleDateFormat dateFormat = new SimpleDateFormat("yyyyMMdd");
                dateFormat.setTimeZone(TimeZone.getTimeZone("GMT+8:00"));
                Epginfo selectedData = epgListAdapter.getItem(position);
                String targetDate = dateFormat.format(date);
                assert selectedData != null;
                LOG.i("echo-targetDate"+targetDate);
                LOG.i("echo-targethm"+selectedData.originStart.replace(":", ""));
                String shiyiStartdate = targetDate + selectedData.originStart.replace(":", "") + "00";
                String shiyiEnddate = targetDate + selectedData.originEnd.replace(":", "") + "00";
                Date now = new Date();
                if(new Date().compareTo(selectedData.startdateTime) < 0){
                    return;
                }
                epgListAdapter.setSelectedEpgIndex(position);
                if (now.compareTo(selectedData.startdateTime) >= 0 && now.compareTo(selectedData.enddateTime) <= 0) {
                    mVideoView.release();
                    isSHIYI = false;
                    mVideoView.setUrl(wrapLivePlayUrl(currentLiveChannelItem.getUrl()),liveChannelHeader());
                    mVideoView.start();
                    epgListAdapter.setShiyiSelection(-1, false,timeFormat.format(date));
                    epgListAdapter.notifyDataSetChanged();
                    showProgressBars(false);
                    
                    // 选择当前节目后关闭 EPG 节目单
                    mHandler.removeCallbacks(mHideChannelListRun);
                    mHandler.postDelayed(mHideChannelListRun, 100);
                    return;
                }
                String shiyiUrl = currentLiveChannelItem.getUrl();
                if (now.compareTo(selectedData.startdateTime) < 0) {

                } else if(hasCatchup || currentChannelHasCatchup() || shiyiUrl.contains("PLTV/") || shiyiUrl.contains("TVOD/")){
                    shiyiUrl = shiyiUrl.replaceAll("/PLTV/", "/TVOD/");
                    mHandler.removeCallbacks(mHideChannelListRun);
                    mHandler.postDelayed(mHideChannelListRun, 100);
                    mVideoView.release();
                    shiyi_time = shiyiStartdate + "-" + shiyiEnddate;
                    isSHIYI = true;
                    //mCanSeek=true;
                    if(hasCurrentCatchupTemplate()){
                       JsonObject catchupObj = currentCatchup();
                       String replace=catchupObj.get("replace").getAsString();
                       String source=catchupObj.get("source").getAsString();
                       String[] parts = replace.split(",");
                       String left = parts.length > 0 ? parts[0].trim() : "";
                       String right = parts.length > 1 ? parts[1].trim() : "";
                       shiyiUrl = shiyiUrl.replaceAll(left, right);
                        String startHHmm = selectedData.originStart.replace(":", "");
                        String endHHmm = selectedData.originEnd.replace(":", "");
                        // 正则表达式：匹配 ${(b)...} 或 ${(e)...}
                        Pattern pattern = getPattern("\\$\\{\\((b|e)\\)(.*?)\\}");
                        Matcher matcher = pattern.matcher(source);
                        Map<String, String> valueMap = new HashMap<>();
                        valueMap.put("b", targetDate + "T" + startHHmm);
                        valueMap.put("e", targetDate + "T" + endHHmm);
                        StringBuffer result = new StringBuffer();
                        while (matcher.find()) {
                            String type = matcher.group(1); // 捕获 b 或 e
                            String patternPart = matcher.group(2);
                            // 生成替换值（如 "20231023T1500"）
                            String replacement = valueMap.get(type);
                            // 将 ${(b)yyyyMMdd'T'HHmm} 替换为 "20231023T1500"
                            assert replacement != null;
                            matcher.appendReplacement(result, replacement);
                        }
                        matcher.appendTail(result);
                        LOG.i("echo-shiyiurl:"+shiyiUrl);
                        if(shiyiUrl.endsWith("&"))shiyiUrl=shiyiUrl.substring(0, shiyiUrl.length() - 1);
                        shiyiUrl += result.toString();
                    }else {
                        if (shiyiUrl.indexOf("?") <= 0) {
                            shiyiUrl += "?playseek=" + shiyi_time;
                        } else if (shiyiUrl.indexOf("playseek") > 0) {
                            shiyiUrl = shiyiUrl.replaceAll("playseek=(.*)", "playseek=" + shiyi_time);
                        } else {
                            shiyiUrl += "&playseek=" + shiyi_time;
                        }
                    }

                    LOG.i("echo-回看地址playUrl :"+ shiyiUrl);
                    playUrl = shiyiUrl;
                    if(liveChannelHeader()!=null)LOG.i("echo-liveWebHeader :"+ liveChannelHeader().toString());
                    mVideoView.setUrl(wrapLivePlayUrl(playUrl),liveChannelHeader());
                    mVideoView.start();
                    epgListAdapter.setShiyiSelection(position, true,timeFormat.format(date));
                    epgListAdapter.notifyDataSetChanged();
                    mRightEpgList.setSelectedPosition(position);
                    mRightEpgList.post(new Runnable() {
                        @Override
                        public void run() {
                            mRightEpgList.smoothScrollToPosition(position);
                        }
                    });
                    shiyi_time_c = (int) computeCatchupDurationSec(getTime(formatDate.format(nowday) +" " + selectedData.start + ":" +"00", formatDate.format(nowday) +" " + selectedData.end + ":" +"00"));
                    ViewGroup.LayoutParams lp =  iv_play.getLayoutParams();
                    int btnSize = getPlayButtonSizePx();
                    lp.width = btnSize;
                    lp.height = btnSize;
                    sBar = (SeekBar) findViewById(R.id.pb_progressbar);
                    sBar.setMax(safeTimeMs((long) shiyi_time_c * 1000));
                    sBar.setProgress(safeTimeMs(mVideoView.getCurrentPosition()));
                   // long dd = mVideoView.getDuration();
                    tv_currentpos.setText(durationToString(safeTimeMs(mVideoView.getCurrentPosition())));
                    tv_duration.setText(durationToString(safeTimeMs((long) shiyi_time_c * 1000)));
                    showProgressBars(true);
                    isBack = true;
                }
            }
        });
    }
    //laoda 生成7天回放日期列表数据
    private void initDayList() {
        liveDayList.clear();
//        Date firstday = new Date(nowday.getTime() - 2 * 24 * 60 * 60 * 1000);
//        for (int i = 0; i < 1; i++) {
//            LiveDayListGroup daylist = new LiveDayListGroup();
//            Date newday= new Date(firstday.getTime() + i * 24 * 60 * 60 * 1000);
//            String day = formatDate1.format(newday);
//            LOG.i("echo-date"+day);
//            daylist.setGroupIndex(i);
//            daylist.setGroupName(day);
//            liveDayList.add(daylist);
//        }

        LiveDayListGroup daylist = new LiveDayListGroup();
        Date newday= new Date((nowday.getTime()));
        String day = formatDate1.format(newday);
        LOG.i("echo-date"+day);
        daylist.setGroupIndex(0);
        daylist.setGroupName(day);
        liveDayList.add(daylist);
    }
    //kens 7天回放数据绑定和展示
    private void initEpgDateView() {
//        return;
        mEpgDateGridView.setHasFixedSize(true);
        mEpgDateGridView.setLayoutManager(new com.github.tvbox.osc.ui.tv.widget.SafeLinearLayoutManager(this.mContext, 1, false));
        liveEpgDateAdapter = new LiveEpgDateAdapter();
        Calendar calendar = Calendar.getInstance();
        calendar.setTime(new Date());
        @SuppressLint("SimpleDateFormat") SimpleDateFormat datePresentFormat = new SimpleDateFormat("MM-dd");
        calendar.add(Calendar.DAY_OF_MONTH, 0);
        for (int i = 0; i < 1; i++) {
            Date dateIns = calendar.getTime();
            LiveEpgDate epgDate = new LiveEpgDate();
            epgDate.setIndex(i);
            epgDate.setDatePresented(datePresentFormat.format(dateIns));
            epgDate.setDateParamVal(dateIns);
            liveEpgDateAdapter.addData(epgDate);
//            calendar.add(Calendar.DAY_OF_MONTH, -1);
        }
        mEpgDateGridView.setAdapter(liveEpgDateAdapter);
        mEpgDateGridView.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(@NonNull RecyclerView recyclerView, int newState) {
                super.onScrollStateChanged(recyclerView, newState);
                mHandler.removeCallbacks(mHideChannelListRun);
                mHandler.postDelayed(mHideChannelListRun, postTimeout);
            }
        });

//        //电视
//        mEpgDateGridView.setOnItemListener(new TvRecyclerView.OnItemListener() {
//            @Override
//            public void onItemPreSelected(TvRecyclerView parent, View itemView, int position) {
//                liveEpgDateAdapter.setFocusedIndex(-1);
//            }
//
//            @Override
//            public void onItemSelected(TvRecyclerView parent, View itemView, int position) {
//                mHandler.removeCallbacks(mHideChannelListRun);
//                mHandler.postDelayed(mHideChannelListRun, postTimeout);
//                liveEpgDateAdapter.setFocusedIndex(position);
//            }
//
//            @Override
//            public void onItemClick(TvRecyclerView parent, View itemView, int position) {
//                mHandler.removeCallbacks(mHideChannelListRun);
//                mHandler.postDelayed(mHideChannelListRun, postTimeout);
//                liveEpgDateAdapter.setSelectedIndex(position);
//                getEpg(liveEpgDateAdapter.getData().get(position).getDateParamVal());
//            }
//        });
//
//        //手机/模拟器
//        liveEpgDateAdapter.setOnItemClickListener(new BaseQuickAdapter.OnItemClickListener() {
//            @Override
//            public void onItemClick(BaseQuickAdapter adapter, View view, int position) {
//                FastClickCheckUtil.check(view);
//                mHandler.removeCallbacks(mHideChannelListRun);
//                mHandler.postDelayed(mHideChannelListRun, postTimeout);
//                liveEpgDateAdapter.setSelectedIndex(position);
//                getEpg(liveEpgDateAdapter.getData().get(position).getDateParamVal());
//            }
//        });
        liveEpgDateAdapter.setSelectedIndex(0);
        mEpgDateGridView.setVisibility(View.GONE);
    }



    private void initVideoView() {
        LiveController controller = new LiveController(this);
        controller.setListener(new LiveController.LiveControlListener() {
            @Override
            public boolean singleTap() {
                showChannelList();
                return true;
            }

            @Override
            public void longPress() {
                if(isBack){  //手机换源和显示时移控制栏
                    showProgressBars(true);
                }else{
                    showSettingGroup();
                }
            }

            @Override
            public void playStateChanged(int playState) {
                mHandler.removeCallbacks(mConnectTimeoutChangeSourceRun);
                mHandler.removeCallbacks(mFirstFrameTimeoutRun);
                mHandler.removeCallbacks(mBufferingTimeoutRun);
                switch (playState) {
                    case VideoView.STATE_IDLE:
                        // 空闲状态：播放器处于空闲，尚未开始播放。一般不需要自动换源。
                    case VideoView.STATE_PAUSED:
                        // 暂停状态：播放被暂停，通常是用户操作，不触发自动换源
                        break;
                    case VideoView.STATE_PREPARED:
                        // 仅准备好不算真正出画。死源也会 PREPARED，随后马上 COMPLETED/ERROR
                        if (resolutionInfoPending) {
                            resolutionInfoRetryCount = 0;
                            mHandler.removeCallbacks(mUpdateResolutionInfoRun);
                            mHandler.post(mUpdateResolutionInfoRun);
                        }
                        // L04: PREPARED 后给 10s 首帧超时，防止一直等待
                        mHandler.postDelayed(mFirstFrameTimeoutRun, FIRST_FRAME_TIMEOUT_MS);
                        break;
                    case VideoView.STATE_BUFFERED:
                        hideSwitchChannelSnapshot();
                        if (resolutionInfoPending) {
                            resolutionInfoRetryCount = 0;
                            mHandler.removeCallbacks(mUpdateResolutionInfoRun);
                            mHandler.post(mUpdateResolutionInfoRun);
                        }
                        mHandler.removeCallbacks(mFirstFrameTimeoutRun);
                        if (liveHasStarted) {
                            currentLiveChangeSourceTimes = 0;
                            liveAutoSwitchChannelCount = 0;
                            // L05: 稳定播放 30s 后才恢复重试额度，防止短暂成功即清零
                            if (mLastPlayingStartTime > 0
                                    && android.os.SystemClock.elapsedRealtime() - mLastPlayingStartTime > 30_000) {
                                liveSamePlayerReplayCount = 0;
                            }
                        }
                        break;
                    case VideoView.STATE_PLAYING:
                        // 第一帧真正渲染后，才禁止再切回 IJK
                        hideSwitchChannelSnapshot();
                        if (resolutionInfoPending) {
                            resolutionInfoRetryCount = 0;
                            mHandler.removeCallbacks(mUpdateResolutionInfoRun);
                            mHandler.post(mUpdateResolutionInfoRun);
                        }
                        currentLiveChangeSourceTimes = 0;
                        liveAutoSwitchChannelCount = 0;
                        allowLiveSwitchPlayer = true;
                        mHandler.removeCallbacks(mFirstFrameTimeoutRun);
                        if (!liveHasStarted) {
                            LOG.i("echo-live-started url:" + (currentLiveChannelItem != null ? currentLiveChannelItem.getUrl() : "null"));
                        }
                        liveHasStarted = true;
                        if (currentLiveChannelItem != null) {
                            liveRouteCooldown.markSuccess(currentLiveChannelItem.getUrl());
                        }
                        mLastPlayingStartTime = android.os.SystemClock.elapsedRealtime();
                        // liveSamePlayerReplayCount 仅在 STATE_BUFFERED 稳定播放 30s 后才清零，防止坏源无限重连死循环
                        break;
                    case VideoView.STATE_ERROR:
                    case VideoView.STATE_PLAYBACK_COMPLETED:
                        // 回看/时移结束或异常时干净退出回看，不污染直播态标志
                        if (isBack || isSHIYI) {
                            LOG.i("echo-live-catchup-end playState:" + playState);
                            isBack = false;
                            isSHIYI = false;
                            backcontroller.setVisibility(View.GONE);
                            ll_right_top_huikan.setVisibility(View.GONE);
                            hideSwitchChannelSnapshot();
                            if (currentLiveChannelItem != null && mVideoView != null) {
                                mVideoView.release();
                                mVideoView.setUrl(wrapLivePlayUrl(currentLiveChannelItem.getUrl()), liveChannelHeader());
                                mVideoView.start();
                                showProgressBars(false);
                            }
                            break;
                        }
                        // 错误或播放结束状态：播放器遇到错误或播放完毕时，
                        // 记录失败线路短期冷却并等待自动切换至备选源
                        if (currentLiveChannelItem != null && playState == VideoView.STATE_ERROR) {
                            liveRouteCooldown.markFailed(currentLiveChannelItem.getUrl());
                        }
                        LOG.i("echo-live-playState-error:" + playState + " url:" + (currentLiveChannelItem != null ? currentLiveChannelItem.getUrl() : "null"));
                        hideSwitchChannelSnapshot();
                        mHandler.postDelayed(mConnectTimeoutChangeSourceRun, 800);
                        break;
                    case VideoView.STATE_PREPARING:
                        // 尊重用户设置 5/10/15/20/25/30s，下限 6s 防止过短误杀，避免架空 5/10s 档位
                        int userTimeoutSec = (Hawk.get(HawkConfig.LIVE_CONNECT_TIMEOUT, 1) + 1) * 5;
                        long prepareTimeout = Math.max(6000L, userTimeoutSec * 1000L);
                        mHandler.postDelayed(mConnectTimeoutChangeSourceRun, prepareTimeout);
                        break;
                    case VideoView.STATE_BUFFERING:
                        // L04: 已出画后的重缓冲：给 8s 无进展超时，超时后重连同源
                        if (liveHasStarted) {
                            mHandler.postDelayed(mBufferingTimeoutRun, BUFFERING_TIMEOUT_MS);
                        }
                        // L05: 滚动时间窗统计卡顿次数，1 分钟内 >3 次则换下一线路
                        long now = android.os.SystemClock.elapsedRealtime();
                        if (now - mStallWindowStart > STALL_WINDOW_MS) {
                            mStallWindowStart = now;
                            mRecentStallCount = 0;
                        }
                        mRecentStallCount++;
                        if (mRecentStallCount > STALL_WINDOW_MAX) {
                            LOG.i("echo-live-stall-window-exceeded count:" + mRecentStallCount);
                            mRecentStallCount = 0;
                            mStallWindowStart = now;
                            mHandler.post(mConnectTimeoutChangeSourceRun);
                        }
                        break;
                    default:
                        LOG.i("echo-Unexpected live_play state: " + playState);
                        break;
                }
            }

            @Override
            public void changeSource(int direction) {
                if (direction > 0)
                    if(isBack){  //手机换源和显示时移控制栏
                        showProgressBars(true);
                    }else{
                        playNextSource();
                    }
                else
                    playPreSource();
            }
        });
        controller.setCanChangePosition(false);
        controller.setEnableInNormal(true);
        controller.setGestureEnabled(true);
        controller.setDoubleTapTogglePlayEnabled(false);
        mVideoView.setVideoController(controller);
        mVideoView.setProgressManager(null);
    }

    private boolean switchLivePlayerAndReplay() {
        if (currentLiveChannelItem == null || mVideoView == null) {
            return false;
        }
        // 已经出过画：多线路频道最多同源重连 1 次后立刻切到下一线路，单线路最多重连 2 次，避免死磕慢源/海外节点
        if (liveHasStarted) {
            int maxSameReplay = currentLiveChannelItem.getSourceNum() > 1 ? 1 : 2;
            if (liveSamePlayerReplayCount >= maxSameReplay) {
                LOG.i("echo-liveAutoRetry same-player replay exhausted (" + liveSamePlayerReplayCount + "/" + maxSameReplay + ")");
                return false;
            }
            liveSamePlayerReplayCount++;
            mHandler.removeCallbacks(mConnectTimeoutChangeSourceRun);
            mVideoView.release();
            LOG.i("echo-liveAutoRetry replay same player#" + liveSamePlayerReplayCount + " url:" + currentLiveChannelItem.getUrl());
            mVideoView.setUrl(wrapLivePlayUrl(currentLiveChannelItem.getUrl()), liveChannelHeader());
            mVideoView.start();
            return true;
        }
        if (!allowLiveSwitchPlayer) {
            return false;
        }
        mHandler.removeCallbacks(mConnectTimeoutChangeSourceRun);
        mVideoView.release();
        if (!livePlayerManager.switchLivePlayer(mVideoView, currentLiveChannelItem.getChannelName())) {
            allowLiveSwitchPlayer = false;
            return false;
        }
        LOG.i("echo-liveAutoRetry switch player and replay current url");
        allowLiveSwitchPlayer = false;
        mVideoView.setUrl(wrapLivePlayUrl(currentLiveChannelItem.getUrl()), liveChannelHeader());
        mVideoView.start();
        return true;
    }

    private Runnable mConnectTimeoutChangeSourceRun = new Runnable() {
        @Override
        public void run() {
            if (!isCurrentLiveChannelValid()) return;
            if (switchLivePlayerAndReplay()) {
                return;
            }
            currentLiveChangeSourceTimes++;
            if (currentLiveChannelItem.getSourceNum() <= currentLiveChangeSourceTimes) {
                currentLiveChangeSourceTimes = 0;
                if (++liveAutoSwitchChannelCount >= getAutoSwitchChannelLimit()) {
                    showLivePlaybackError();
                    return;
                }
                Integer[] groupChannelIndex = getNextChannel(Hawk.get(HawkConfig.LIVE_CHANNEL_REVERSE, false) ? -1 : 1);
                if (groupChannelIndex[0] == currentChannelGroupIndex && groupChannelIndex[1] == currentLiveChannelIndex) {
                    showLivePlaybackError();
                    return;
                }
                playChannel(groupChannelIndex[0], groupChannelIndex[1], false);
            } else {
                playNextSource();
            }
        }
    };

    /**
     * L04: PREPARED 后首帧超时。PREPARED 不代表出画，死源也会 PREPARED 后马上 COMPLETED/ERROR。
     * 超时后触发换源/重播。
     */
    private final Runnable mFirstFrameTimeoutRun = new Runnable() {
        @Override
        public void run() {
            if (!isCurrentLiveChannelValid() || liveHasStarted) return;
            LOG.i("echo-live-first-frame-timeout url:" + currentLiveChannelItem.getUrl());
            mHandler.post(mConnectTimeoutChangeSourceRun);
        }
    };

    /**
     * L04/L05: 已出画后的持续缓冲超时。HLS 10s 分片常见，不能当死源切走；
     * 但持续无进展需要重连同源或尝试下一线路。
     */
    private final Runnable mBufferingTimeoutRun = new Runnable() {
        @Override
        public void run() {
            if (!isCurrentLiveChannelValid()) return;
            LOG.i("echo-live-buffering-timeout url:" + currentLiveChannelItem.getUrl());
            // 多线路频道持续缓冲超时且已重连过一次时，直接切换下一线路
            if (currentLiveChannelItem.getSourceNum() > 1 && liveSamePlayerReplayCount >= 1) {
                liveSamePlayerReplayCount = 0;
                currentLiveChangeSourceTimes++;
                if (currentLiveChannelItem.getSourceNum() <= currentLiveChangeSourceTimes) {
                    currentLiveChangeSourceTimes = 0;
                    if (++liveAutoSwitchChannelCount >= getAutoSwitchChannelLimit()) {
                        showLivePlaybackError();
                        return;
                    }
                    Integer[] groupChannelIndex = getNextChannel(Hawk.get(HawkConfig.LIVE_CHANNEL_REVERSE, false) ? -1 : 1);
                    playChannel(groupChannelIndex[0], groupChannelIndex[1], false);
                } else {
                    playNextSource();
                }
                return;
            }
            mHandler.post(mConnectTimeoutChangeSourceRun);
        }
    };

    private int getAutoSwitchChannelLimit() {
        if (liveChannelGroupList == null || liveChannelGroupList.isEmpty()) return 1;
        if (!isNetworkConnected()) return 1;
        int total;
        if (!Hawk.get(HawkConfig.LIVE_CROSS_GROUP, HawkConfig.DEFAULT_LIVE_CROSS_GROUP)) {
            ArrayList<LiveChannelItem> channels = getLiveChannels(currentChannelGroupIndex);
            total = channels == null || channels.isEmpty() ? 1 : channels.size();
        } else {
            int count = 0;
            for (LiveChannelGroup group : liveChannelGroupList) {
                if (group == null || !group.getGroupPassword().isEmpty()) continue;
                ArrayList<LiveChannelItem> channels = group.getLiveChannels();
                if (channels != null) count += channels.size();
            }
            total = Math.max(1, count);
        }
        return Math.max(1, Math.min(total, 8));
    }

    private boolean isNetworkConnected() {
        try {
            android.net.ConnectivityManager cm =
                    (android.net.ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return true;
            android.net.NetworkInfo info = cm.getActiveNetworkInfo();
            return info != null && info.isConnected();
        } catch (Throwable ignored) {
            return true;
        }
    }

    private void initChannelGroupView() {
        mChannelGroupView.setHasFixedSize(true);
        mChannelGroupView.setLayoutManager(new com.github.tvbox.osc.ui.tv.widget.SafeLinearLayoutManager(this.mContext, 1, false));

        liveChannelGroupAdapter = new LiveChannelGroupAdapter();
        mChannelGroupView.setAdapter(liveChannelGroupAdapter);
        mChannelGroupView.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(@NonNull RecyclerView recyclerView, int newState) {
                super.onScrollStateChanged(recyclerView, newState);
                mHandler.removeCallbacks(mHideChannelListRun);
                mHandler.postDelayed(mHideChannelListRun, postTimeout);
            }
        });

        //电视
        mChannelGroupView.setOnItemListener(new TvRecyclerView.OnItemListener() {
            @Override
            public void onItemPreSelected(TvRecyclerView parent, View itemView, int position) {
            }

            @Override
            public void onItemSelected(TvRecyclerView parent, View itemView, int position) {
                selectChannelGroup(position, true, -1);
            }

            @Override
            public void onItemClick(TvRecyclerView parent, View itemView, int position) {
                if (isNeedInputPassword(position)) {
                    showPasswordDialog(position, -1);
                }
            }
        });

        //手机/模拟器
        liveChannelGroupAdapter.setOnItemClickListener(new BaseQuickAdapter.OnItemClickListener() {
            @Override
            public void onItemClick(BaseQuickAdapter adapter, View view, int position) {
                FastClickCheckUtil.check(view);
                selectChannelGroup(position, false, -1);
            }
        });
    }

    private void selectChannelGroup(int groupIndex, boolean focus, int liveChannelIndex) {
        mLastChannelGroupIndex=groupIndex;
        if (focus) {
            liveChannelGroupAdapter.setFocusedGroupIndex(groupIndex);
            liveChannelItemAdapter.setFocusedChannelIndex(-1);
        }
        if ((groupIndex > -1 && groupIndex != liveChannelGroupAdapter.getSelectedGroupIndex()) || isNeedInputPassword(groupIndex)) {
            liveChannelGroupAdapter.setSelectedGroupIndex(groupIndex);
            if (isNeedInputPassword(groupIndex)) {
                showPasswordDialog(groupIndex, liveChannelIndex);
                return;
            }
            if (focus && liveChannelIndex < 0) {
                loadChannelGroupData(groupIndex);
            } else {
                loadChannelGroupDataAndPlay(groupIndex, liveChannelIndex);
            }
        }
        if (tvLeftChannelListLayout.getVisibility() == View.VISIBLE) {
            mHandler.removeCallbacks(mHideChannelListRun);
            mHandler.postDelayed(mHideChannelListRun, postTimeout);
        }
    }

    private void initLiveChannelView() {
        mLiveChannelView.setHasFixedSize(true);
        mLiveChannelView.setLayoutManager(new com.github.tvbox.osc.ui.tv.widget.SafeLinearLayoutManager(this.mContext, 1, false));

        liveChannelItemAdapter = new LiveChannelItemAdapter();
        mLiveChannelView.setAdapter(liveChannelItemAdapter);
        mLiveChannelView.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(@NonNull RecyclerView recyclerView, int newState) {
                super.onScrollStateChanged(recyclerView, newState);
                mHandler.removeCallbacks(mHideChannelListRun);
                mHandler.postDelayed(mHideChannelListRun, postTimeout);
            }
        });

        //电视
        mLiveChannelView.setOnItemListener(new TvRecyclerView.OnItemListener() {
            @Override
            public void onItemPreSelected(TvRecyclerView parent, View itemView, int position) {
            }

            @Override
            public void onItemSelected(TvRecyclerView parent, View itemView, int position) {
                if (position < 0) return;
                liveChannelGroupAdapter.setFocusedGroupIndex(-1);
                liveChannelItemAdapter.setFocusedChannelIndex(position);
            }

            @Override
            public void onItemClick(TvRecyclerView parent, View itemView, int position) {
                clickLiveChannel(position);
            }
        });

        //手机/模拟器
        liveChannelItemAdapter.setOnItemClickListener(new BaseQuickAdapter.OnItemClickListener() {
            @Override
            public void onItemClick(BaseQuickAdapter adapter, View view, int position) {
                FastClickCheckUtil.check(view);
                liveChannelItemAdapter.setSelectedChannelIndex(position);
                clickLiveChannel(position);
            }
        });
    }

    private void clickLiveChannel(int position) {
        clickLiveChannel(liveChannelGroupAdapter.getSelectedGroupIndex(), position);
    }

    private void clickLiveChannel(int groupIndex, int position) {
        if (tvLeftChannelListLayout.getVisibility() == View.VISIBLE) {
            mHandler.removeCallbacks(mHideChannelListRun);
            mHandler.post(mHideChannelListRun); // 修复: 选台后立即关闭选台菜单(原为延迟6秒)
        }
        playChannel(groupIndex, position, false);
    }

    private void initSettingGroupView() {
        mSettingGroupView.setHasFixedSize(true);
        mSettingGroupView.setLayoutManager(new com.github.tvbox.osc.ui.tv.widget.SafeLinearLayoutManager(this.mContext, 1, false));

        liveSettingGroupAdapter = new LiveSettingGroupAdapter();
        mSettingGroupView.setAdapter(liveSettingGroupAdapter);
        mSettingGroupView.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(@NonNull RecyclerView recyclerView, int newState) {
                super.onScrollStateChanged(recyclerView, newState);
                mHandler.removeCallbacks(mHideSettingLayoutRun);
                mHandler.postDelayed(mHideSettingLayoutRun, postTimeout);
            }
        });

        //电视
        mSettingGroupView.setOnItemListener(new TvRecyclerView.OnItemListener() {
            @Override
            public void onItemPreSelected(TvRecyclerView parent, View itemView, int position) {
            }

            @Override
            public void onItemSelected(TvRecyclerView parent, View itemView, int position) {
                selectVisibleSettingGroup(position, true);
            }

            @Override
            public void onItemClick(TvRecyclerView parent, View itemView, int position) {
                selectVisibleSettingGroup(position, true);
                focusSettingItemList();
            }
        });

        //手机/模拟器
        liveSettingGroupAdapter.setOnItemClickListener(new BaseQuickAdapter.OnItemClickListener() {
            @Override
            public void onItemClick(BaseQuickAdapter adapter, View view, int position) {
                FastClickCheckUtil.check(view);
                selectVisibleSettingGroup(position, false);
            }
        });
    }

    private void focusSettingItemList() {
        if (mSettingItemView == null || liveSettingItemAdapter == null || liveSettingItemAdapter.getData().isEmpty()) {
            return;
        }
        int targetPos = 0;
        for (int i = 0; i < liveSettingItemAdapter.getData().size(); i++) {
            LiveSettingItem item = liveSettingItemAdapter.getData().get(i);
            if (item != null && item.isItemSelected()) {
                targetPos = i;
                break;
            }
        }
        final int pos = targetPos;
        mSettingItemView.setSelection(pos);
        mSettingItemView.post(() -> {
            if (mSettingItemView != null) {
                mSettingItemView.setSelection(pos);
                mSettingItemView.requestFocus();
            }
        });
    }

    private void focusCurrentSettingGroupItem() {
        if (mSettingGroupView == null || liveSettingGroupAdapter == null || liveSettingGroupAdapter.getData().isEmpty()) {
            return;
        }
        int selectedGroup = liveSettingGroupAdapter.getSelectedGroupIndex();
        int visiblePos = 0;
        for (int i = 0; i < liveSettingGroupAdapter.getData().size(); i++) {
            LiveSettingGroup group = liveSettingGroupAdapter.getData().get(i);
            if (group != null && group.getGroupIndex() == selectedGroup) {
                visiblePos = i;
                break;
            }
        }
        final int pos = visiblePos;
        mSettingGroupView.setSelection(pos);
        mSettingGroupView.post(() -> {
            if (mSettingGroupView != null) {
                mSettingGroupView.setSelection(pos);
                mSettingGroupView.requestFocus();
            }
        });
    }

    private void selectVisibleSettingGroup(int position, boolean focus) {
        if (position < 0 || position >= liveSettingGroupAdapter.getData().size()) return;
        selectSettingGroup(liveSettingGroupAdapter.getData().get(position).getGroupIndex(), focus);
    }

    private void selectSettingGroup(int position, boolean focus) {
        if (focus) {
            liveSettingGroupAdapter.setFocusedGroupIndex(position);
            liveSettingItemAdapter.setFocusedItemIndex(-1);
        }
        if (position == liveSettingGroupAdapter.getSelectedGroupIndex() || position < 0 || position >= liveSettingGroupList.size())
            return;

        liveSettingGroupAdapter.setSelectedGroupIndex(position);
        liveSettingItemAdapter.setNewData(liveSettingGroupList.get(position).getLiveSettingItems());

        switch (position) {
            case 0:
                if (currentLiveChannelItem != null
                        && currentLiveChannelItem.getSourceIndex() >= 0
                        && currentLiveChannelItem.getSourceIndex() < liveSettingItemAdapter.getData().size()) {
                    liveSettingItemAdapter.selectItem(currentLiveChannelItem.getSourceIndex(), true, false);
                }
                break;
            case 1:
                liveSettingItemAdapter.selectItem(livePlayerManager.getLivePlayerScale(), true, true);
                break;
            case 2:
                liveSettingItemAdapter.selectItem(livePlayerManager.getLivePlayerType(), true, true);
                break;
            case 6:
                liveSettingItemAdapter.selectItem(getCurrentLiveApiHistoryIndex(), true, true);
                break;
        }
        int scrollToPosition = liveSettingItemAdapter.getSelectedItemIndex();
        if (scrollToPosition < 0) scrollToPosition = 0;
        mSettingItemView.scrollToPosition(scrollToPosition);
        mHandler.removeCallbacks(mHideSettingLayoutRun);
        mHandler.postDelayed(mHideSettingLayoutRun, postTimeout);
    }

    private void initSettingItemView() {
        mSettingItemView.setHasFixedSize(true);
        mSettingItemView.setLayoutManager(new com.github.tvbox.osc.ui.tv.widget.SafeLinearLayoutManager(this.mContext, 1, false));

        liveSettingItemAdapter = new LiveSettingItemAdapter();
        mSettingItemView.setAdapter(liveSettingItemAdapter);
        mSettingItemView.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(@NonNull RecyclerView recyclerView, int newState) {
                super.onScrollStateChanged(recyclerView, newState);
                mHandler.removeCallbacks(mHideSettingLayoutRun);
                mHandler.postDelayed(mHideSettingLayoutRun, postTimeout);
            }
        });

        //电视
        mSettingItemView.setOnItemListener(new TvRecyclerView.OnItemListener() {
            @Override
            public void onItemPreSelected(TvRecyclerView parent, View itemView, int position) {
            }

            @Override
            public void onItemSelected(TvRecyclerView parent, View itemView, int position) {
                if (position < 0) return;
                liveSettingGroupAdapter.setFocusedGroupIndex(-1);
                liveSettingItemAdapter.setFocusedItemIndex(position);
                mHandler.removeCallbacks(mHideSettingLayoutRun);
                mHandler.postDelayed(mHideSettingLayoutRun, postTimeout);
            }

            @Override
            public void onItemClick(TvRecyclerView parent, View itemView, int position) {
                clickSettingItem(position);
            }
        });

        //手机/模拟器
        liveSettingItemAdapter.setOnItemClickListener(new BaseQuickAdapter.OnItemClickListener() {
            @Override
            public void onItemClick(BaseQuickAdapter adapter, View view, int position) {
                FastClickCheckUtil.check(view);
                clickSettingItem(position);
            }
        });
    }

    private void clickSettingItem(int position) {
        int settingGroupIndex = liveSettingGroupAdapter.getSelectedGroupIndex();
        if (settingGroupIndex >= 0 && settingGroupIndex < 3 && !isCurrentLiveChannelValid()) {
            return;
        }
        if (settingGroupIndex < 4) {
            if (position == liveSettingItemAdapter.getSelectedItemIndex())
                return;
            liveSettingItemAdapter.selectItem(position, true, true);
        }
        switch (settingGroupIndex) {
            case 0://线路切换
                if (position < 0 || position >= currentLiveChannelItem.getSourceNum()) break;
                currentLiveChannelItem.setSourceIndex(position);
                playChannel(currentChannelGroupIndex, currentLiveChannelIndex,true);
                break;
            case 1://画面比例
                livePlayerManager.changeLivePlayerScale(mVideoView, position, currentLiveChannelItem.getChannelName());
                break;
            case 2://播放解码
                mVideoView.release();
                livePlayerManager.changeLivePlayerType(mVideoView, position, currentLiveChannelItem.getChannelName());
                mVideoView.setUrl(wrapLivePlayUrl(currentLiveChannelItem.getUrl()),liveChannelHeader());
                mVideoView.start();
                break;
            case 3://超时换源
                Hawk.put(HawkConfig.LIVE_CONNECT_TIMEOUT, position);
                break;
            case 4://偏好设置
                boolean select = false;
                switch (position) {
                    case 0:
                        select = !Hawk.get(HawkConfig.LIVE_SHOW_TIME, false);
                        Hawk.put(HawkConfig.LIVE_SHOW_TIME, select);
                        showTime();
                        break;
                    case 1:
                        select = !Hawk.get(HawkConfig.LIVE_SHOW_NET_SPEED, true);
                        Hawk.put(HawkConfig.LIVE_SHOW_NET_SPEED, select);
                        showNetSpeed();
                        break;
                    case 2:
                        select = !Hawk.get(HawkConfig.LIVE_SHOW_RESOLUTION, false);
                        Hawk.put(HawkConfig.LIVE_SHOW_RESOLUTION, select);
                        showResolutionSetting();
                        break;
                    case 3:
                        select = !Hawk.get(HawkConfig.LIVE_CHANNEL_REVERSE, false);
                        Hawk.put(HawkConfig.LIVE_CHANNEL_REVERSE, select);
                        break;
                    case 4:
                        select = !Hawk.get(HawkConfig.LIVE_CROSS_GROUP, HawkConfig.DEFAULT_LIVE_CROSS_GROUP);
                        Hawk.put(HawkConfig.LIVE_CROSS_GROUP, select);
                        break;
                }
                liveSettingItemAdapter.selectItem(position, select, false);
                break;
            case 5://多源切换
                //TODO
                if(position==ApiConfig.getLiveGroupIndex())break;
                String currentChannelName = getPreferredLiveRefreshChannelName();
                int currentSourceIndex = getPreferredLiveRefreshSourceIndex();
                JsonArray live_groups=Hawk.get(HawkConfig.LIVE_GROUP_LIST,new JsonArray());
                if (live_groups == null || position >= live_groups.size()) break;
                JsonObject livesOBJ = live_groups.get(position).getAsJsonObject();
                liveSettingItemAdapter.selectItem(position, true, true);
                ApiConfig.setLiveGroupIndex(position);
                ApiConfig.get().loadLiveApi(livesOBJ);
                if (ApiConfig.get().getChannelGroupList().isEmpty()) {
                    if (mVideoView != null) mVideoView.release();
                    setEmptyLiveChannelList(false);
                    break;
                }
                refreshLiveChannelListAndPlay(currentChannelName, currentSourceIndex);
                break;
            case 6: {//配置切换
                ArrayList<String> history = Hawk.get(HawkConfig.LIVE_API_HISTORY, new ArrayList<String>());
                if (history.isEmpty() || position < 0 || position >= history.size()) break;
                String value = history.get(position);
                String oldLiveApi = Hawk.get(HawkConfig.LIVE_API_URL, "");
                String configChannelName = getPreferredLiveRefreshChannelName();
                int configSourceIndex = getPreferredLiveRefreshSourceIndex();
                liveSettingItemAdapter.selectItem(position, true, true);
                if (value.equals(oldLiveApi)) break;
                mAttemptedFallbackLiveSourceIndices.clear();
                Hawk.put(HawkConfig.LIVE_API_URL, value);
                HistoryHelper.setLiveApiHistory(value);
                ApiConfig.get().refreshLiveApiHistoryItems();
                ApiConfig.get().loadLiveConfig(false, new ApiConfig.LoadConfigCallback() {
                    @Override
                    public void success() {
                        mHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (isFinishing() || isDestroyed()) return;
                                refreshLiveChannelListAndPlay(configChannelName, configSourceIndex);
                            }
                        });
                    }

                    @Override
                    public void error(String msg) {
                        mHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (isFinishing() || isDestroyed()) return;
                                if (mVideoView != null) mVideoView.release();
                                ApiConfig.get().refreshLiveApiHistoryItems();
                                setEmptyLiveChannelList(false);
                                ToastUtil.info(LivePlayActivity.this, msg);
                            }
                        });
                    }

                    @Override
                    public void notice(String msg) {
                        mHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (isFinishing() || isDestroyed()) return;
                                ToastUtil.info(LivePlayActivity.this, msg);
                            }
                        });
                    }
                });
                break;
            }
        }
        mHandler.removeCallbacks(mHideSettingLayoutRun);
        mHandler.postDelayed(mHideSettingLayoutRun, postTimeout);
    }

    private String getPreferredLiveRefreshChannelName() {
        if (currentLiveChannelItem != null) return currentLiveChannelItem.getChannelName();
        return Hawk.get(HawkConfig.LIVE_CHANNEL, "");
    }

    private int getPreferredLiveRefreshSourceIndex() {
        if (currentLiveChannelItem != null) return currentLiveChannelItem.getSourceIndex();
        return -1;
    }

    private void refreshLiveChannelListAndPlay(String channelName, int sourceIndex) {
        refreshingLiveChannelList = true;
        pendingLiveRefreshChannelName = channelName;
        pendingLiveRefreshSourceIndex = sourceIndex;
        currentLiveLookBackIndex = -1;
        currentLiveChangeSourceTimes = 0;
        allowLiveSwitchPlayer = true;
        liveHasStarted = false;
        liveSamePlayerReplayCount = 0;
        mRecentStallCount = 0;
        mStallWindowStart = 0L;
        mUserPaused = false;
        channelGroupPasswordConfirmed.clear();
        mHandler.removeCallbacks(mConnectTimeoutChangeSourceRun);
        mHandler.removeCallbacks(mLoadEpgRun);
        hideSwitchChannelSnapshot();
        if (tvLeftChannelListLayout != null) tvLeftChannelListLayout.setVisibility(View.INVISIBLE);
        if (tvRightSettingLayout != null) tvRightSettingLayout.setVisibility(View.INVISIBLE);
        if (liveChannelGroupAdapter != null) {
            liveChannelGroupAdapter.setFocusedGroupIndex(-1);
            liveChannelGroupAdapter.setSelectedGroupIndex(-1);
        }
        if (liveChannelItemAdapter != null) {
            liveChannelItemAdapter.setFocusedChannelIndex(-1);
            liveChannelItemAdapter.setSelectedChannelIndex(-1);
            liveChannelItemAdapter.setNewData(new ArrayList<LiveChannelItem>());
        }
        initLiveChannelList();
        initLiveSettingGroupList();
    }

    private int getCurrentLiveApiHistoryIndex() {
        ArrayList<String> history = Hawk.get(HawkConfig.LIVE_API_HISTORY, new ArrayList<String>());
        if (history.isEmpty()) return -1;
        String current = Hawk.get(HawkConfig.LIVE_API_URL, "");
        int idx = history.indexOf(current);
        return idx >= 0 ? idx : -1;
    }

    private void initLiveChannelList() {
        initLiveChannelList(false);
    }

    private void initLiveChannelList(boolean fromReload) {
        if (!fromReload && ApiConfig.get().shouldReloadLiveConfig()) {
            loadLiveConfigOnEnter();
            return;
        }
        List<LiveChannelGroup> list = ApiConfig.get().getChannelGroupList();
        if (list.isEmpty()) {
            if (fromReload) {
                clearLiveChannelList(true);
                showLiveConfigError("直播源列表为空");
            } else {
                loadLiveConfigOnEnter();
            }
            return;
        }
        initLiveObj();
        if (list.size() == 1 && list.get(0).getGroupName().startsWith("http://127.0.0.1")) {
            loadProxyLives(list.get(0).getGroupName());
        } else {
            liveChannelGroupList.clear();
            liveChannelGroupList.addAll(list);
            showSuccess();
            initLiveState();
        }
    }

    private boolean loadingLiveConfigOnEnter = false;

    private void retryLiveConfigLoad() {
        if (loadingLiveConfigOnEnter) return;
        clearLiveChannelList(true);
        loadLiveConfigOnEnter();
    }

    private void showLiveConfigError(String details) {
        ErrorCallback.bind(this,
                "直播配置加载失败",
                "无法读取直播频道，请检查配置或网络后重试。",
                "重试",
                "返回",
                details == null ? "" : details,
                new ErrorCallback.ErrorActionListener() {
                    @Override
                    public void onPrimary() {
                        retryLiveConfigLoad();
                    }

                    @Override
                    public void onSecondary() {
                        onBackPressed();
                    }
                });
        showError();
    }

    private void loadLiveConfigOnEnter() {
        if (loadingLiveConfigOnEnter) return;
        loadingLiveConfigOnEnter = true;
        showLoading();
        ApiConfig.get().loadLiveConfig(true, new ApiConfig.LoadConfigCallback() {
            @Override
            public void success() {
                mHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        loadingLiveConfigOnEnter = false;
                        initLiveChannelList(true);
                        initLiveSettingGroupList();
                    }
                });
            }

            @Override
            public void error(String msg) {
                mHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        loadingLiveConfigOnEnter = false;
                        clearLiveChannelList(true);
                        showLiveConfigError(msg);
                    }
                });
            }

            @Override
            public void notice(String msg) {
                mHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        ToastUtil.info(LivePlayActivity.this, msg);
                    }
                });
            }
        });
    }

    // 判断直播地址是否为脚本型 spider（.py/.js）。必须用 URL 路径的扩展名判断，
    // 不能用 contains(".js")——否则 cdn.jsdelivr.net 这类域名里的 ".js" 会把
    // 纯 M3U 直链误判成 JS spider，导致 QuickJS 去 evaluate "#EXTM3U" 报语法错误、频道为空。
    private boolean liveUrlIsScript(String url) {
        if (url == null) return false;
        String path = url;
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);   // 去掉 query
        int h = path.indexOf('#');
        if (h >= 0) path = path.substring(0, h);   // 去掉 fragment
        path = path.toLowerCase();
        return path.endsWith(".py") || path.endsWith(".js");
    }

    public void loadProxyLives(String url) {
        try {
            Uri parsedUrl = Uri.parse(url);
            url = new String(Base64.decode(parsedUrl.getQueryParameter("ext"), Base64.DEFAULT | Base64.URL_SAFE | Base64.NO_WRAP), "UTF-8");
        } catch (Throwable th) {
            if (!url.startsWith("http://127.0.0.1")) {
                setEmptyLiveChannelList();
                return;
            }
        }
        if (!isValidLiveProxyUrl(url)) {
            setEmptyLiveChannelList();
            return;
        }
        if (!refreshingLiveChannelList) {
            showLoading();
        }

        LOG.i("echo-live-url:"+url);

        if(liveUrlIsScript(url)){
            String finalUrl = url;
            Runnable waitResponse = new Runnable() {
                @Override
                public void run() {
                    if (liveScriptExecutor.isShutdown()) return;
                    Future<String> future;
                    try {
                        future = liveScriptExecutor.submit(new Callable<String>() {
                            @Override
                            public String call() {
                                Spider sp = ApiConfig.get().getLiveCSP(finalUrl);
                                String json = sp.liveContent(finalUrl);
                                return json;
                            }
                        });
                    } catch (java.util.concurrent.RejectedExecutionException ignored) {
                        return;
                    }
                    String sortJson = null;
                    try {
                        sortJson = future.get(ApiConfig.get().getLiveConnectTimeoutSeconds(), TimeUnit.SECONDS);
                    } catch (TimeoutException e) {
                        e.printStackTrace();
                        future.cancel(true);
                    } catch (InterruptedException | ExecutionException e) {
                        e.printStackTrace();
                    } finally {
                        future.cancel(true);
                    }
                    if (sortJson == null || sortJson.isEmpty()) {
                        mHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (!isFinishing() && !isDestroyed()) setEmptyLiveChannelList();
                            }
                        });
                        return;
                    }
                    JsonArray livesArray = TxtSubscribe.parseToJsonArray(sortJson);
                    ApiConfig.get().loadLives(livesArray);
                    List<LiveChannelGroup> list = ApiConfig.get().getChannelGroupList();
                    if (list.isEmpty()) {
                        mHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (!isFinishing() && !isDestroyed()) setEmptyLiveChannelList();
                            }
                        });
                        return;
                    }
                    mHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (isFinishing() || isDestroyed()) return;
                            liveChannelGroupList.clear();
                            liveChannelGroupList.addAll(list);
                            if (currentChannelGroupIndex < 0 || currentChannelGroupIndex >= liveChannelGroupList.size()) {
                                currentChannelGroupIndex = 0;
                            }
                            LivePlayActivity.this.showSuccess();
                            initLiveState();
                        }
                    });
                }
            };
            if (!isFinishing() && !isDestroyed() && !snapshotExecutor.isShutdown()) {
                try {
                    snapshotExecutor.execute(waitResponse);
                } catch (java.util.concurrent.RejectedExecutionException ignored) {
                }
            }
        }else {
            OkGo.<String>get(url).tag("live_list").execute(new AbsCallback<String>() {

                @Override
                public String convertResponse(okhttp3.Response response) throws Throwable {
                    assert response.body() != null;
                    return response.body().string();
                }

                @Override
                public void onSuccess(Response<String> response) {
                    // 关键诊断日志：记录拉到的列表字节数，判断是"没拉到"还是"解析为空"
                    final String body = response.body();
                    LOG.i("echo-live-list-len:" + (body == null ? -1 : body.length()));
                    if (isFinishing() || isDestroyed() || snapshotExecutor.isShutdown()) return;
                    try {
                        snapshotExecutor.execute(() -> {
                            JsonArray livesArray = TxtSubscribe.parseToJsonArray(body);
                            ApiConfig.get().loadLives(livesArray);
                            final List<LiveChannelGroup> list = ApiConfig.get().getChannelGroupList();
                            // 记录解析结果：分组数与首组频道数，定位"拉到但解析失败"
                            int firstGroupChannels = list.isEmpty() ? 0 : list.get(0).getLiveChannels().size();
                            LOG.i("echo-live-parse groups:" + list.size() + " firstGroupChannels:" + firstGroupChannels);
                            mHandler.post(() -> {
                                if (isFinishing() || isDestroyed()) return;
                                // 当前线路解析为空时，自动 fallback 到下一条有频道的线路，避免直播页空白
                                if (list.isEmpty() && tryFallbackToNextLiveSource()) {
                                    return;
                                }
                                if (list.isEmpty()) {
                                    setEmptyLiveChannelList();
                                    return;
                                }
                                liveChannelGroupList.clear();
                                liveChannelGroupList.addAll(list);
                                // 成功解析出频道，重置降级记录，允许下次空源时再次自动切换
                                mAttemptedFallbackLiveSourceIndices.clear();
                                LivePlayActivity.this.showSuccess();
                                initLiveState();
                            });
                        });
                    } catch (java.util.concurrent.RejectedExecutionException ignored) {
                    }
                }

                @Override
                public void onError(Response<String> response) {
                    // 关键诊断日志：记录拉流失败原因（网络/超时/状态码）
                    String errMsg = response == null ? "null-response"
                            : (response.getException() != null ? response.getException().getMessage() : "code=" + response.code());
                    LOG.i("echo-live-list-error:" + errMsg);
                    mHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (isFinishing() || isDestroyed()) return;
                            if (!tryFallbackToNextLiveSource()) {
                                showLiveConfigError("直播源加载失败：" + errMsg);
                            }
                        }
                    });
                }
            });
        }
    }

    private boolean isValidLiveProxyUrl(String url) {
        if (TextUtils.isEmpty(url)) return false;
        String lowerUrl = url.trim().toLowerCase(Locale.US);
        return lowerUrl.startsWith("http://")
                || lowerUrl.startsWith("https://")
                || lowerUrl.startsWith("rtsp://")
                || lowerUrl.startsWith("rtmp://")
                || lowerUrl.startsWith("rtp://");
    }

    private void initLiveState() {
        refreshingLiveChannelList = false;
        String lastChannelName = pendingLiveRefreshChannelName == null ? Hawk.get(HawkConfig.LIVE_CHANNEL, "") : pendingLiveRefreshChannelName;
        int sourceIndex = pendingLiveRefreshSourceIndex;
        pendingLiveRefreshChannelName = null;
        pendingLiveRefreshSourceIndex = -1;

        int lastChannelGroupIndex = -1;
        int lastLiveChannelIndex = -1;
        LiveChannelItem lastLiveChannelItem = null;
        for (LiveChannelGroup liveChannelGroup : liveChannelGroupList) {
            ArrayList<LiveChannelItem> groupChannels = liveChannelGroup.getLiveChannels();
            if (groupChannels == null || groupChannels.isEmpty()) {
                continue;
            }
            for (LiveChannelItem liveChannelItem : groupChannels) {
                if (liveChannelItem.getChannelName().equals(lastChannelName)) {
                    lastChannelGroupIndex = liveChannelGroup.getGroupIndex();
                    lastLiveChannelIndex = liveChannelItem.getChannelIndex();
                    lastLiveChannelItem = liveChannelItem;
                    break;
                }
            }
            if (lastChannelGroupIndex != -1) break;
        }
        if (lastChannelGroupIndex == -1) {
            Integer[] cctv1Channel = getFirstChannelByName("CCTV1");
            if (cctv1Channel != null) {
                lastChannelGroupIndex = cctv1Channel[0];
                lastLiveChannelIndex = cctv1Channel[1];
            } else {
                lastChannelGroupIndex = getFirstNoPasswordChannelGroup();
                if (lastChannelGroupIndex == -1)
                    lastChannelGroupIndex = 0;
                lastLiveChannelIndex = 0;
            }
        }
        if (lastLiveChannelItem != null && sourceIndex >= 0 && lastLiveChannelItem.getSourceNum() > 0) {
            lastLiveChannelItem.setSourceIndex(Math.min(sourceIndex, lastLiveChannelItem.getSourceNum() - 1));
        }

        livePlayerManager.init(mVideoView);
        showTime();
        showNetSpeed();
        tvLeftChannelListLayout.setVisibility(View.INVISIBLE);
        tvRightSettingLayout.setVisibility(View.INVISIBLE);

        liveChannelGroupAdapter.setNewData(liveChannelGroupList);
        currentLiveChannelIndex = -1;
        selectChannelGroup(lastChannelGroupIndex, false, lastLiveChannelIndex);
    }

    private boolean isListOrSettingLayoutVisible() {
        return tvLeftChannelListLayout.getVisibility() == View.VISIBLE || tvRightSettingLayout.getVisibility() == View.VISIBLE;
    }

    private boolean hasCurrentLiveChannelSource() {
        return currentLiveChannelItem != null
                && currentLiveChannelItem.getChannelUrls() != null
                && currentLiveChannelItem.getSourceNum() > 0
                && currentLiveChannelItem.getSourceIndex() >= 0
                && currentLiveChannelItem.getSourceIndex() < currentLiveChannelItem.getChannelUrls().size();
    }

    private int getDefaultSettingGroupIndex() {
        if (hasCurrentLiveChannelSource()) return 0;
        return liveSettingGroupList != null && liveSettingGroupList.size() > 6 ? 6 : 0;
    }

    private ArrayList<LiveSettingGroup> getVisibleLiveSettingGroupList() {
        ArrayList<LiveSettingGroup> visibleGroups = new ArrayList<>();
        if (liveSettingGroupList == null) return visibleGroups;
        boolean showChannelOptions = hasCurrentLiveChannelSource();
        for (LiveSettingGroup group : liveSettingGroupList) {
            if (group == null) continue;
            int groupIndex = group.getGroupIndex();
            if (!showChannelOptions && groupIndex >= 0 && groupIndex <= 2) continue;
            visibleGroups.add(group);
        }
        return visibleGroups;
    }

    private void initLiveSettingGroupList() {
        liveSettingGroupList=ApiConfig.get().getLiveSettingGroupList();
        if (liveSettingGroupList.size() < 7) return;
        ArrayList<LiveSettingItem> timeoutItems = liveSettingGroupList.get(3).getLiveSettingItems();
        if (timeoutItems != null && !timeoutItems.isEmpty()) {
            int timeoutIdx = Math.max(0, Math.min(timeoutItems.size() - 1, Hawk.get(HawkConfig.LIVE_CONNECT_TIMEOUT, 1)));
            timeoutItems.get(timeoutIdx).setItemSelected(true);
        }
        liveSettingGroupList.get(4).getLiveSettingItems().get(0).setItemSelected(Hawk.get(HawkConfig.LIVE_SHOW_TIME, false));
        liveSettingGroupList.get(4).getLiveSettingItems().get(1).setItemSelected(Hawk.get(HawkConfig.LIVE_SHOW_NET_SPEED, true));
        liveSettingGroupList.get(4).getLiveSettingItems().get(2).setItemSelected(Hawk.get(HawkConfig.LIVE_SHOW_RESOLUTION, false));
        liveSettingGroupList.get(4).getLiveSettingItems().get(3).setItemSelected(Hawk.get(HawkConfig.LIVE_CHANNEL_REVERSE, false));
        liveSettingGroupList.get(4).getLiveSettingItems().get(4).setItemSelected(Hawk.get(HawkConfig.LIVE_CROSS_GROUP, HawkConfig.DEFAULT_LIVE_CROSS_GROUP));
        int liveGroupIndex = ApiConfig.getLiveGroupIndex();
        if (liveGroupIndex >= 0 && liveGroupIndex < liveSettingGroupList.get(5).getLiveSettingItems().size()) {
            liveSettingGroupList.get(5).getLiveSettingItems().get(liveGroupIndex).setItemSelected(true);
        }
    }

    private void loadCurrentSourceList() {
        if (liveSettingGroupList == null || liveSettingGroupList.isEmpty()) return;
        ArrayList<LiveSettingItem> liveSettingItemList = new ArrayList<>();
        if (currentLiveChannelItem != null && currentLiveChannelItem.getChannelSourceNames() != null) {
            ArrayList<String> currentSourceNames = currentLiveChannelItem.getChannelSourceNames();
            for (int j = 0; j < currentSourceNames.size(); j++) {
                LiveSettingItem liveSettingItem = new LiveSettingItem();
                liveSettingItem.setItemIndex(j);
                liveSettingItem.setItemName(currentSourceNames.get(j));
                liveSettingItemList.add(liveSettingItem);
            }
        }
        liveSettingGroupList.get(0).setLiveSettingItems(liveSettingItemList);
    }

    private void showResolutionAfterChannelSwitch() {
        resolutionInfoPending = true;
        resolutionInfoRetryCount = 0;
        if (tvResolution != null) {
            tvResolution.setText("");
            tvResolution.setVisibility(View.GONE);
        }
        mHandler.removeCallbacks(mHideResolutionInfoRun);
        mHandler.removeCallbacks(mUpdateResolutionInfoRun);
        mHandler.postDelayed(mUpdateResolutionInfoRun, RESOLUTION_INFO_RETRY_DELAY);
    }

    private void showResolutionSetting() {
        mHandler.removeCallbacks(mHideResolutionInfoRun);
        mHandler.removeCallbacks(mUpdateResolutionInfoRun);
        if (Hawk.get(HawkConfig.LIVE_SHOW_RESOLUTION, false)) {
            resolutionInfoPending = true;
            resolutionInfoRetryCount = 0;
            if (tvResolution != null) {
                tvResolution.setVisibility(View.GONE);
                mHandler.postDelayed(mUpdateResolutionInfoRun, RESOLUTION_INFO_RETRY_DELAY);
            }
        } else {
            resolutionInfoPending = false;
            if (tvResolution != null) {
                tvResolution.setText("");
                tvResolution.setVisibility(View.GONE);
            }
        }
    }

    private final Runnable mHideResolutionInfoRun = new Runnable() {
        @Override
        public void run() {
            if (tvResolution != null) {
                tvResolution.setVisibility(View.GONE);
            }
        }
    };

    private final Runnable mUpdateResolutionInfoRun = new Runnable() {
        @Override
        public void run() {
            if (tvResolution == null || mVideoView == null) {
                return;
            }
            if (mVideoView.getCurrentPlayState() != VideoView.STATE_PREPARED
                    && mVideoView.getCurrentPlayState() != VideoView.STATE_BUFFERED
                    && mVideoView.getCurrentPlayState() != VideoView.STATE_PLAYING) {
                retryOrHideResolutionInfo();
                return;
            }
            int[] videoSize = mVideoView.getVideoSize();
            if (videoSize != null && videoSize.length >= 2 && videoSize[0] > 0 && videoSize[1] > 0) {
                updateResolutionText(videoSize[0], videoSize[1]);
                return;
            }
            retryOrHideResolutionInfo();
        }
    };

    private void updateResolutionText(int width, int height) {
        resolutionInfoPending = false;
        if (tvResolution == null) return;
        if (!Hawk.get(HawkConfig.LIVE_SHOW_RESOLUTION, false)) {
            tvResolution.setText("");
            tvResolution.setVisibility(View.GONE);
            return;
        }
        String label;
        if (height >= 2160) {
            label = "4K · " + width + "×" + height;
        } else if (height >= 1080) {
            label = "1080P · " + width + "×" + height;
        } else if (height >= 720) {
            label = "720P · " + width + "×" + height;
        } else {
            label = width + "×" + height;
        }
        mHandler.removeCallbacks(mHideResolutionInfoRun);
        tvResolution.setText(label);
        tvResolution.setVisibility(View.VISIBLE);
    }

    private void retryOrHideResolutionInfo() {
        if (resolutionInfoPending && resolutionInfoRetryCount++ < RESOLUTION_INFO_MAX_RETRY) {
            mHandler.postDelayed(mUpdateResolutionInfoRun, RESOLUTION_INFO_RETRY_DELAY);
        } else {
            tvResolution.setVisibility(View.GONE);
        }
    }

    void showTime() {
        mHandler.removeCallbacks(mUpdateTimeRun);
        if (Hawk.get(HawkConfig.LIVE_SHOW_TIME, false)) {
            mHandler.post(mUpdateTimeRun);
            if (tvTime != null) tvTime.setVisibility(View.VISIBLE);
        } else {
            if (tvTime != null) tvTime.setVisibility(View.GONE);
        }
    }

    private Runnable mUpdateTimeRun = new Runnable() {
        @Override
        public void run() {
            Date day=new Date();
            @SuppressLint("SimpleDateFormat") SimpleDateFormat df = new SimpleDateFormat("HH:mm");
            if (tvTime != null) tvTime.setText(df.format(day));
            mHandler.postDelayed(this, 10000);
        }
    };

    private void showNetSpeed() {
        mHandler.removeCallbacks(mUpdateNetSpeedRun);
        if (Hawk.get(HawkConfig.LIVE_SHOW_NET_SPEED, true)) {
            mHandler.post(mUpdateNetSpeedRun);
        } else {
            if (tvNetSpeed != null) tvNetSpeed.setVisibility(View.GONE);
        }
    }

    private Runnable mUpdateNetSpeedRun = new Runnable() {
        @Override
        public void run() {
            if (mVideoView == null || tvNetSpeed == null) return;
            if (!Hawk.get(HawkConfig.LIVE_SHOW_NET_SPEED, true)) {
                tvNetSpeed.setVisibility(View.GONE);
                return;
            }
            String speed = PlayerHelper.getDisplaySpeedBps(mVideoView.getTcpSpeed(), false);
            tvNetSpeed.setText(speed);
            tvNetSpeed.setVisibility(TextUtils.isEmpty(speed) ? View.GONE : View.VISIBLE);
//            tv_right_top_tipnetspeed.setText(speed);
            mHandler.postDelayed(this, 1000);
        }
    };

    private void showPasswordDialog(int groupIndex, int liveChannelIndex) {
        if (tvLeftChannelListLayout.getVisibility() == View.VISIBLE)
            mHandler.removeCallbacks(mHideChannelListRun);

        LivePasswordDialog dialog = new LivePasswordDialog(this);
        dialog.setOnListener(new LivePasswordDialog.OnListener() {
            @Override
            public void onChange(String password) {
                if (password.equals(liveChannelGroupList.get(groupIndex).getGroupPassword())) {
                    channelGroupPasswordConfirmed.add(groupIndex);
                    loadChannelGroupDataAndPlay(groupIndex, liveChannelIndex);
                } else {
                    ToastUtil.error(App.getInstance(), "密码错误");
                }

                if (tvLeftChannelListLayout.getVisibility() == View.VISIBLE)
                    mHandler.postDelayed(mHideChannelListRun, postTimeout);
            }

            @Override
            public void onCancel() {
                if (tvLeftChannelListLayout.getVisibility() == View.VISIBLE) {
                    int groupIndex = liveChannelGroupAdapter.getSelectedGroupIndex();
                    liveChannelItemAdapter.setNewData(getLiveChannels(groupIndex));
                }
            }
        });
        dialog.show();
    }

    private void loadChannelGroupDataAndPlay(int groupIndex, int liveChannelIndex) {
        if (isNeedInputPassword(groupIndex)) {
            showPasswordDialog(groupIndex, liveChannelIndex);
            return;
        }
        mLastChannelGroupIndex = groupIndex;
        if (liveChannelGroupAdapter != null) {
            liveChannelGroupAdapter.setSelectedGroupIndex(groupIndex);
        }
        loadChannelGroupData(groupIndex);

        if (liveChannelIndex > -1) {
            clickLiveChannel(groupIndex, liveChannelIndex);
            mChannelGroupView.scrollToPosition(groupIndex);
            mLiveChannelView.scrollToPosition(liveChannelIndex);
        }
    }

    private void loadChannelGroupData(int groupIndex) {
        List<LiveChannelItem> list = getLiveChannels(groupIndex);
        liveChannelItemAdapter.setNewData(list);
        if (tvLiveChannelCount != null) {
            tvLiveChannelCount.setText("共 " + (list == null ? 0 : list.size()) + " 台");
        }
        String srcName = currentLiveApiHistoryName();
        if (tvLiveIslandSourceBadge != null && !TextUtils.isEmpty(srcName)) {
            tvLiveIslandSourceBadge.setText(srcName);
        }
        if (tvLiveBannerSource != null && !TextUtils.isEmpty(srcName)) {
            tvLiveBannerSource.setText(srcName);
        }
        if (groupIndex == currentChannelGroupIndex) {
            if (currentLiveChannelIndex > -1)
                mLiveChannelView.scrollToPosition(currentLiveChannelIndex);
            liveChannelItemAdapter.setSelectedChannelIndex(currentLiveChannelIndex);
        }
        else {
            mLiveChannelView.scrollToPosition(0);
            liveChannelItemAdapter.setSelectedChannelIndex(-1);
        }
    }

    private String currentLiveApiHistoryName() {
        try {
            String curUrl = Hawk.get(HawkConfig.LIVE_API_URL, "");
            com.google.gson.JsonArray liveGroups = Hawk.get(HawkConfig.LIVE_GROUP_LIST, new com.google.gson.JsonArray());
            if (liveGroups != null && liveGroups.size() > 0 && !TextUtils.isEmpty(curUrl)) {
                for (int i = 0; i < liveGroups.size(); i++) {
                    com.google.gson.JsonElement el = liveGroups.get(i);
                    if (el != null && el.isJsonObject()) {
                        com.google.gson.JsonObject obj = el.getAsJsonObject();
                        if (obj.has("url") && curUrl.equals(obj.get("url").getAsString()) && obj.has("name")) {
                            String n = obj.get("name").getAsString().trim();
                            if (!TextUtils.isEmpty(n)) return n;
                        }
                    }
                }
            }
            if (!TextUtils.isEmpty(curUrl)) {
                if (curUrl.contains("migu")) return "咪咕直播";
                if (curUrl.contains("aggregated")) return "聚合直播";
            }
            return "聚合直播";
        } catch (Throwable ignored) {
            return "聚合直播";
        }
    }

    private boolean isNeedInputPassword(int groupIndex) {
        if (liveChannelGroupList == null || groupIndex < 0 || groupIndex >= liveChannelGroupList.size()) {
            return false;
        }
        LiveChannelGroup group = liveChannelGroupList.get(groupIndex);
        return group != null
                && !group.getGroupPassword().isEmpty()
                && !isPasswordConfirmed(groupIndex);
    }

    private boolean isPasswordConfirmed(int groupIndex) {
        for (Integer confirmedNum : channelGroupPasswordConfirmed) {
            if (confirmedNum == groupIndex)
                return true;
        }
        return false;
    }

    private ArrayList<LiveChannelItem> getLiveChannels(int groupIndex) {
        if (liveChannelGroupList == null || groupIndex < 0 || groupIndex >= liveChannelGroupList.size()) {
            return new ArrayList<>();
        }
        if (!isNeedInputPassword(groupIndex)) {
            return liveChannelGroupList.get(groupIndex).getLiveChannels();
        } else {
            return new ArrayList<>();
        }
    }

    private Integer[] getFirstChannelByName(String keyword) {
        if (TextUtils.isEmpty(keyword)) return null;
        String upperKeyword = keyword.toUpperCase(Locale.US);
        for (LiveChannelGroup liveChannelGroup : liveChannelGroupList) {
            if (liveChannelGroup == null || isNeedInputPassword(liveChannelGroup.getGroupIndex())) continue;
            ArrayList<LiveChannelItem> groupChannels = liveChannelGroup.getLiveChannels();
            if (groupChannels == null || groupChannels.isEmpty()) continue;
            for (LiveChannelItem item : groupChannels) {
                if (item == null || TextUtils.isEmpty(item.getChannelName())) continue;
                if (item.getChannelName().toUpperCase(Locale.US).contains(upperKeyword)) {
                    return new Integer[]{liveChannelGroup.getGroupIndex(), item.getChannelIndex()};
                }
            }
        }
        return null;
    }

    private Integer[] getNextChannel(int direction) {
        if (liveChannelGroupList == null || liveChannelGroupList.isEmpty()) {
            return new Integer[]{0, 0};
        }
        int maxGroups = liveChannelGroupList.size();
        int[] groupSizes = new int[maxGroups];
        boolean[] groupLocked = new boolean[maxGroups];
        for (int i = 0; i < maxGroups; i++) {
            LiveChannelGroup group = liveChannelGroupList.get(i);
            groupLocked[i] = group == null || !group.getGroupPassword().isEmpty();
            groupSizes[i] = groupLocked[i] ? 0 : getLiveChannels(i).size();
        }
        boolean crossGroup = Hawk.get(HawkConfig.LIVE_CROSS_GROUP, HawkConfig.DEFAULT_LIVE_CROSS_GROUP);
        int[] next = com.github.tvbox.osc.player.LiveChannelNavigator.resolveNextChannel(
                groupSizes,
                groupLocked,
                currentChannelGroupIndex,
                currentLiveChannelIndex,
                direction,
                crossGroup
        );
        return new Integer[]{next[0], next[1]};
    }

    private int getFirstNoPasswordChannelGroup() {
        for (LiveChannelGroup liveChannelGroup : liveChannelGroupList) {
            if (liveChannelGroup.getGroupPassword().isEmpty())
                return liveChannelGroup.getGroupIndex();
        }
        return -1;
    }

    private boolean isCurrentLiveChannelValid() {
        if (currentLiveChannelItem == null) {
            ToastUtil.info(App.getInstance(), "请先选择频道");
            return false;
        }
        return true;
    }

    public static long computeCatchupDurationSec(long rawDiffSec) {
        return rawDiffSec <= 0 ? rawDiffSec + 86400L : rawDiffSec;
    }

    //计算两个时间相差的秒数
    public static long getTime(String startTime, String endTime)  {
        SimpleDateFormat df = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
        long eTime = 0;
        try {
            eTime = df.parse(endTime).getTime();
        } catch (ParseException e) {
            e.printStackTrace();
        }
        long sTime = 0;
        try {
            sTime = df.parse(startTime).getTime();
        } catch (ParseException e) {
            e.printStackTrace();
        }
        long diff = (eTime - sTime) / 1000;
        return diff;
    }
    private  String durationToString(int duration) {
        if (duration < 0) {
            duration = 0;
        }
        String result = "";
        int dur = duration / 1000;
        int hour=dur/3600;
        int min = (dur / 60) % 60;
        int sec = dur % 60;
        if(hour>0){
            if (min > 9) {
                if (sec > 9) {
                    result =hour+":"+ min + ":" + sec;
                } else {
                    result =hour+":"+ min + ":0" + sec;
                }
            } else {
                if (sec > 9) {
                    result =hour+":"+ "0" + min + ":" + sec;
                } else {
                    result = hour+":"+"0" + min + ":0" + sec;
                }
            }
        }else{
            if (min > 9) {
                if (sec > 9) {
                    result = min + ":" + sec;
                } else {
                    result = min + ":0" + sec;
                }
            } else {
                if (sec > 9) {
                    result ="0" + min + ":" + sec;
                } else {
                    result = "0" + min + ":0" + sec;
                }
            }
        }
        return result;
    }
    public void showProgressBars( boolean show){

        sBar.requestFocus();
        if(show){
            ll_right_top_huikan.setVisibility(View.VISIBLE);
            backcontroller.setVisibility(View.VISIBLE);
            ll_epg.setVisibility(View.GONE);
            syncTopRightLogoVisibility();
        }else{
            backcontroller.setVisibility(View.GONE);
            ll_right_top_huikan.setVisibility(View.GONE);
            ll_epg.setVisibility(View.VISIBLE);
            syncTopRightLogoVisibility();
        }



        if (!progressBarListenersBound) {
            progressBarListenersBound = true;
            iv_play.setOnClickListener(new View.OnClickListener() {

                @Override
                public void onClick(View arg0) {
                    mUserPaused = false;
                    if (mVideoView != null) mVideoView.start();
                    iv_play.setVisibility(View.INVISIBLE);
                    if (countDownTimer != null) countDownTimer.start();
                    if (countDownTimer3 != null) { countDownTimer3.cancel(); countDownTimer3.start(); }
                    iv_playpause.setBackground(ContextCompat.getDrawable(LivePlayActivity.this, R.drawable.icon_pause));
                }
            });

            iv_playpause.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View arg0) {
                    if (mVideoView != null && mVideoView.isPlaying()) {
                        mUserPaused = true;
                        mVideoView.pause();
                        if (countDownTimer != null) countDownTimer.cancel();
                        iv_play.setVisibility(View.VISIBLE);
                        iv_playpause.setBackground(ContextCompat.getDrawable(LivePlayActivity.this, R.drawable.icon_play));
                    } else {
                        mUserPaused = false;
                        if (mVideoView != null) mVideoView.start();
                        iv_play.setVisibility(View.INVISIBLE);
                        if (countDownTimer != null) countDownTimer.start();
                        if (countDownTimer3 != null) { countDownTimer3.cancel(); countDownTimer3.start(); }
                        iv_playpause.setBackground(ContextCompat.getDrawable(LivePlayActivity.this, R.drawable.icon_pause));
                    }
                }
            });
            sBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {


                @Override
                public void onStopTrackingTouch(SeekBar arg0) {

                }

                @Override
                public void onStartTrackingTouch(SeekBar arg0) {

                }

                @Override
                public void onProgressChanged(SeekBar sb, int progress, boolean fromuser) {
                    if (fromuser) {
                        if (mVideoView != null) {
                            mVideoView.seekTo(progress);
                        }
                        if (countDownTimer3 != null) {
                            countDownTimer3.cancel();
                            countDownTimer3.start();
                        } else if (countDownTimer != null) {
                            countDownTimer.cancel();
                            countDownTimer.start();
                        }
                    }
                }
            });
            sBar.setOnKeyListener(new View.OnKeyListener() {
                @Override
                public boolean onKey(View arg0, int keycode, KeyEvent event) {
                    if(event.getAction()==KeyEvent.ACTION_DOWN){
                        if(keycode==KeyEvent.KEYCODE_DPAD_CENTER||keycode==KeyEvent.KEYCODE_ENTER){
                            if (mVideoView != null && mVideoView.isPlaying()) {
                                mUserPaused = true;
                                mVideoView.pause();
                                if (countDownTimer != null) countDownTimer.cancel();
                                iv_play.setVisibility(View.VISIBLE);
                                iv_playpause.setBackground(ContextCompat.getDrawable(LivePlayActivity.this, R.drawable.icon_play));
                            } else {
                                mUserPaused = false;
                                if (mVideoView != null) mVideoView.start();
                                iv_play.setVisibility(View.INVISIBLE);
                                if (countDownTimer != null) countDownTimer.start();
                                if (countDownTimer3 != null) { countDownTimer3.cancel(); countDownTimer3.start(); }
                                iv_playpause.setBackground(ContextCompat.getDrawable(LivePlayActivity.this, R.drawable.icon_pause));
                            }
                        }
                    }
                    return false;
                }
            });
        }
        if(mVideoView.isPlaying()){
            iv_play.setVisibility(View.INVISIBLE);
 iv_playpause.setBackground(ContextCompat.getDrawable(LivePlayActivity.this, R.drawable.icon_pause));
        }else{
            iv_play.setVisibility(View.VISIBLE);
            iv_playpause.setBackground(ContextCompat.getDrawable(LivePlayActivity.this, R.drawable.icon_play));
        }
        if(countDownTimer3==null){
            countDownTimer3 = new CountDownTimer(postTimeout, 1000) {

                @Override
                public void onTick(long arg0) {

                    if(mVideoView != null){
                        sBar.setProgress(safeTimeMs(mVideoView.getCurrentPosition()));
                        tv_currentpos.setText(durationToString(safeTimeMs(mVideoView.getCurrentPosition())));
                    }

                }

                @Override
                public void onFinish() {
                    if(backcontroller.getVisibility() == View.VISIBLE){
                        backcontroller.setVisibility(View.GONE);
                    }
                }
            };
        }else{
            countDownTimer3.cancel();
        }
        countDownTimer3.start();
    }

    /**
     * 当播放列表为空或加载失败时，设置一个默认的播放列表，保证播放界面不会崩溃
     */
    private void clearLiveChannelList() {
        clearLiveChannelList(true);
    }

    private void clearLiveChannelList(boolean releasePlayer) {
        refreshingLiveChannelList = false;
        pendingLiveRefreshChannelName = null;
        pendingLiveRefreshSourceIndex = -1;
        currentLiveChannelItem = null;
        currentLiveChannelIndex = -1;
        currentLiveLookBackIndex = -1;
        currentLiveChangeSourceTimes = 0;
        liveChannelGroupList.clear();
        ApiConfig.get().invalidateLiveConfig();
        mHandler.removeCallbacks(mConnectTimeoutChangeSourceRun);
        mHandler.removeCallbacks(mLoadEpgRun);
        hideSwitchChannelSnapshot();
        if (releasePlayer && mVideoView != null) mVideoView.release();
        showSuccess();
        if (liveChannelGroupAdapter != null) {
            liveChannelGroupAdapter.setFocusedGroupIndex(-1);
            liveChannelGroupAdapter.setSelectedGroupIndex(-1);
            liveChannelGroupAdapter.setNewData(liveChannelGroupList);
        }
        if (liveChannelItemAdapter != null) {
            liveChannelItemAdapter.setFocusedChannelIndex(-1);
            liveChannelItemAdapter.setSelectedChannelIndex(-1);
            liveChannelItemAdapter.setNewData(new ArrayList<LiveChannelItem>());
        }
        if (tvLeftChannelListLayout != null) tvLeftChannelListLayout.setVisibility(View.INVISIBLE);
        if (tvRightSettingLayout != null) tvRightSettingLayout.setVisibility(View.INVISIBLE);
    }

    private void setEmptyLiveChannelList() {
        setEmptyLiveChannelList(true);
    }

    private void setEmptyLiveChannelList(boolean releasePlayer) {
        clearLiveChannelList(releasePlayer);
//        ToastUtil.error(App.getInstance(), "源异常,请切换到其他源");
    }

    /**
     * 直播列表解析为空时的自动降级：
     * 遍历多源配置中的其余线路，找到第一条能解析出频道的线路并切换过去。
     *
     * @return true 表示已触发一次切换（异步重新拉取），调用方应直接 return 等待结果；
     *         false 表示没有可切换的线路或全部失败，调用方走原有的空列表逻辑。
     */
    private boolean tryFallbackToNextLiveSource() {
        JsonArray liveGroups = Hawk.get(HawkConfig.LIVE_GROUP_LIST, new JsonArray());
        if (liveGroups == null || liveGroups.size() <= 1) {
            LOG.i("echo-live-fallback: no alternative source, size=" + (liveGroups == null ? 0 : liveGroups.size()));
            return false;
        }
        int currentIndex = ApiConfig.getLiveGroupIndex();
        mAttemptedFallbackLiveSourceIndices.add(currentIndex);
        // 从当前线路的下一条开始，环形遍历所有尚未尝试的线路
        for (int step = 1; step < liveGroups.size(); step++) {
            int next = (currentIndex + step) % liveGroups.size();
            if (next == currentIndex || mAttemptedFallbackLiveSourceIndices.contains(next)) continue;
            try {
                JsonObject nextObj = liveGroups.get(next).getAsJsonObject();
                String nextName = nextObj.has("name") ? nextObj.get("name").getAsString() : ("线路" + (next + 1));
                LOG.i("echo-live-fallback: try switch to index=" + next + " name=" + nextName);
                mAttemptedFallbackLiveSourceIndices.add(next);
                final int targetIndex = next;
                mHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        // 与"多源切换"菜单相同的切换路径：更新索引 -> 重新加载 -> 刷新列表
                        ApiConfig.setLiveGroupIndex(targetIndex);
                        ApiConfig.get().loadLiveApi(liveGroups.get(targetIndex).getAsJsonObject());
                        ToastUtil.info(LivePlayActivity.this, "当前源无频道，已切换：" + finalNameOf(liveGroups, targetIndex));
                        if (ApiConfig.get().getChannelGroupList().isEmpty()) {
                            setEmptyLiveChannelList(false);
                            return;
                        }
                        refreshLiveChannelListAndPlay(getPreferredLiveRefreshChannelName(), getPreferredLiveRefreshSourceIndex());
                    }
                });
                return true;
            } catch (Throwable th) {
                LOG.i("echo-live-fallback: switch error " + th.getMessage());
            }
        }
        LOG.i("echo-live-fallback: all sources exhausted, tried=" + mAttemptedFallbackLiveSourceIndices);
        return false;
    }

    /** 读取线路显示名，兜底为"线路N" */
    private String finalNameOf(JsonArray liveGroups, int index) {
        try {
            JsonObject o = liveGroups.get(index).getAsJsonObject();
            return o.has("name") ? o.get("name").getAsString() : ("线路" + (index + 1));
        } catch (Throwable th) {
            return "线路" + (index + 1);
        }
    }
}






