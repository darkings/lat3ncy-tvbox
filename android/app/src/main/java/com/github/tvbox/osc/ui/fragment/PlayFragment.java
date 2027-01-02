package com.github.tvbox.osc.ui.fragment;

import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.app.Activity;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.http.SslError;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Message;
import android.text.TextUtils;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.ConsoleMessage;
import android.webkit.CookieManager;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.SslErrorHandler;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.lifecycle.Observer;
import androidx.lifecycle.ViewModelProvider;
import androidx.recyclerview.widget.DiffUtil;

import com.github.catvod.crawler.Spider;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.api.DanmakuApi;
import com.github.tvbox.osc.base.App;
import com.github.tvbox.osc.base.BaseLazyFragment;
import com.github.tvbox.osc.bean.ParseBean;
import com.github.tvbox.osc.bean.SourceBean;
import com.github.tvbox.osc.bean.Subtitle;
import com.github.tvbox.osc.bean.VodInfo;
import com.github.tvbox.osc.cache.CacheManager;
import com.github.tvbox.osc.util.LoadingIndicator;
import com.github.tvbox.osc.dlna.CastVideo;
import com.github.tvbox.osc.event.RefreshEvent;
import com.github.tvbox.osc.player.ExoPlayer;
import com.github.tvbox.osc.player.IjkMediaPlayer;
import com.github.tvbox.osc.player.MyVideoView;
import com.github.tvbox.osc.player.render.SurfaceRenderViewFactory;
import com.github.tvbox.osc.ui.activity.DetailActivity;
import com.github.tvbox.osc.player.TrackInfo;
import com.github.tvbox.osc.player.TrackInfoBean;
import com.github.tvbox.osc.player.controller.VodController;
import com.github.tvbox.osc.player.danmu.DanmuLoadController;
import com.github.tvbox.osc.server.ControlManager;
import com.github.tvbox.osc.ui.adapter.SelectDialogAdapter;
import com.github.tvbox.osc.ui.dialog.CastDeviceDialog;
import com.github.tvbox.osc.ui.dialog.DanmuSettingDialog;
import com.github.tvbox.osc.ui.dialog.SearchSubtitleDialog;
import com.github.tvbox.osc.ui.dialog.SelectDialog;
import com.github.tvbox.osc.ui.dialog.SubtitleDialog;
import com.github.tvbox.osc.util.AdBlocker;
import com.github.tvbox.osc.util.DefaultConfig;
import com.github.tvbox.osc.util.FileUtils;
import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.util.ImgUtil;
import com.github.tvbox.osc.util.LOG;
import com.github.tvbox.osc.util.MD5;
import com.github.tvbox.osc.util.PlayerHelper;
import com.github.tvbox.osc.util.VodPlayData;
import com.github.tvbox.osc.util.VideoParseRuler;
import com.github.tvbox.osc.util.XWalkUtils;
import com.github.tvbox.osc.util.parser.SuperParse;
import com.github.tvbox.osc.util.thunder.Jianpian;
import com.github.tvbox.osc.util.thunder.Thunder;
import com.github.tvbox.osc.viewmodel.SourceViewModel;
import com.lzy.okgo.OkGo;
import com.lzy.okgo.callback.AbsCallback;
import com.lzy.okgo.model.HttpHeaders;
import com.lzy.okgo.model.Response;
import com.obsez.android.lib.filechooser.ChooserDialog;
import com.orhanobut.hawk.Hawk;

import org.greenrobot.eventbus.EventBus;
import org.greenrobot.eventbus.Subscribe;
import org.greenrobot.eventbus.ThreadMode;
import org.jetbrains.annotations.NotNull;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.xwalk.core.XWalkJavascriptResult;
import org.xwalk.core.XWalkResourceClient;
import org.xwalk.core.XWalkSettings;
import org.xwalk.core.XWalkUIClient;
import org.xwalk.core.XWalkView;
import org.xwalk.core.XWalkWebResourceRequest;
import org.xwalk.core.XWalkWebResourceResponse;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.net.URLEncoder;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import me.jessyan.autosize.AutoSize;
import master.flame.danmaku.ui.widget.DanmakuView;
import tv.danmaku.ijk.media.player.IMediaPlayer;
import tv.danmaku.ijk.media.player.IjkTimedText;
import xyz.doikki.videoplayer.player.AbstractPlayer;
import xyz.doikki.videoplayer.player.ProgressManager;
import xyz.doikki.videoplayer.player.VideoView;
import com.github.tvbox.osc.util.ToastUtil;

public class PlayFragment extends BaseLazyFragment {
    private static final int MSG_PARSE_TIMEOUT = 100;
    private static final int MSG_RESOLVE_PLAY_URL_TIMEOUT = 101;
    private static final int MSG_SWITCH_LINE_PLAY_TIMEOUT = 102;
    private static final long RESOLVE_PLAY_URL_TIMEOUT_MS = 90 * 1000L;
    private static final long SWITCH_LINE_PLAY_TIMEOUT_MS = 20 * 1000L;
    private MyVideoView mVideoView;
    private TextView mPlayLoadTip;
    private ImageView mPlayLoadErr;
    private ProgressBar mPlayLoading;
    /** 播放页缓冲调度器：300ms 延迟显示 + 3s 慢网提示 + reduced-motion 静态降级 */
    private LoadingIndicator mPlayLoadingIndicator;
    private VodController mController;
    private SourceViewModel sourceViewModel;
    private JSONObject qualityResult;
    private Handler mHandler;
    private boolean exitingPreview = false;
    private boolean previewMode = false;
    private DanmakuView mDanmuView;
    private DanmuLoadController danmuLoadController;
    private final java.util.concurrent.ExecutorService preloadExecutor = java.util.concurrent.Executors.newSingleThreadExecutor();
    private final java.util.concurrent.ExecutorService historyProgressExecutor = java.util.concurrent.Executors.newSingleThreadExecutor();
    private volatile long lastHistoryProgressPersistMs = 0L;
    private volatile long lastHistoryPersistedPos = -1L;
    private volatile String preloadedUrlHint = "";
    private com.github.tvbox.osc.player.TvAudioFocusHelper audioFocusHelper;

    private final long videoDuration = -1;

    @Override
    protected int getLayoutResID() {
        return R.layout.activity_play;
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void refresh(RefreshEvent event) {
        if (event.type == RefreshEvent.TYPE_SUBTITLE_SIZE_CHANGE) {
            mController.mSubtitleView.setTextSize((int) event.obj);
        }
        if (event.type == RefreshEvent.TYPE_SET_DANMU_SETTINGS) {
            setDanmuViewSettings(event.obj instanceof Boolean && (Boolean) event.obj);
        } else if (event.type == RefreshEvent.TYPE_DANMU_REFRESH) {
            checkDanmu(event.obj instanceof String ? (String) event.obj : "");
        }
    }

    @Override
    protected void init() {
        initView();
        initDanmuView();
        initViewModel();
        initData();
    }

    private void initDanmuView() {
        mDanmuView = findViewById(R.id.danmaku);
        danmuLoadController = new DanmuLoadController(mVideoView, mController, mDanmuView);
    }

    private void setDanmuViewSettings(boolean reload) {
        if (danmuLoadController != null) danmuLoadController.applySettings(reload);
    }

    private void checkDanmu(String danmu) {
        checkDanmu(danmu, null);
    }

    private void checkDanmu(String danmu, DanmuLoadController.LoadCallback callback) {
        if (danmuLoadController != null) {
            VodInfo.VodSeries series = mVodInfo == null ? null : getCurrentSeries(mVodInfo.playFlag, mVodInfo.playIndex);
            danmuLoadController.check(danmu, mVodInfo == null ? "" : mVodInfo.name, series == null ? "" : series.name, callback);
        }
    }

    private void startDanmuIfReady() {
        if (danmuLoadController != null) danmuLoadController.startIfReady();
    }

    private void resetDanmuState() {
        if (danmuLoadController != null) danmuLoadController.reset();
    }

    public long getSavedProgress(String url) {
        int st = 0;
        try {
            st = mVodPlayerCfg.getInt("st");
        } catch (JSONException e) {
            e.printStackTrace();
        }
        long skip = st * 1000L;
        Object theCache=CacheManager.getCache(MD5.string2MD5(url));
        if (theCache == null) {
            return skip;
        }
        long rec = 0;
        if (theCache instanceof Long) {
            rec = (Long) theCache;
        } else if (theCache instanceof String) {
            try {
                rec = Long.parseLong((String) theCache);
            } catch (NumberFormatException e) {
                LOG.i("echo-String value is not a valid long.");
            }
        } else {
            LOG.i("echo-Value cannot be converted to long.");
        }
        return Math.max(rec, skip);
    }

    private void initView() {
        EventBus.getDefault().register(this);
        mHandler = new Handler(new Handler.Callback() {
            @Override
            public boolean handleMessage(@NonNull Message msg) {
                switch (msg.what) {
                    case MSG_PARSE_TIMEOUT:
                        stopParse();
                        errorWithRetry("嗅探错误", false);
                        break;
                    case MSG_RESOLVE_PLAY_URL_TIMEOUT:
                        handleResolvePlayUrlTimeout();
                        break;
                    case MSG_SWITCH_LINE_PLAY_TIMEOUT:
                        handleSwitchLinePlayTimeout();
                        break;
                }
                return false;
            }
        });
        com.orhanobut.hawk.Hawk.put(com.github.tvbox.osc.util.HawkConfig.PLAYER_IS_LIVE, false);
        mVideoView = findViewById(R.id.mVideoView);
        if (mVideoView != null) {
            mVideoView.setEnableAudioFocus(false);
        }
        mPlayLoadTip = findViewById(R.id.play_load_tip);
        mPlayLoading = findViewById(R.id.play_loading);
        // 播放页不设独立慢网文案位：mPlayLoadTip 本身承担状态说明，spinner 只做延迟与降级
        mPlayLoadingIndicator = new LoadingIndicator(mPlayLoading, null);
        mPlayLoadErr = findViewById(R.id.play_load_error);
        mController = new VodController(requireContext());
        // 详情页预览在 controller 创建前就可能设过 previewMode，创建后同步一次，
        // 否则屏显（SCREEN_DISPLAY）在详情页预览里仍会显示
        mController.setPreviewMode(previewMode);
        mController.setCanChangePosition(true);
        mController.setEnableInNormal(true);
        mController.setGestureEnabled(true);
        ProgressManager progressManager = new ProgressManager() {
            @Override
            public void saveProgress(String url, long progress) {
                CacheManager.save(MD5.string2MD5(url), progress);
                if (webPlayUrl != null && progress > 0) {
                    markPlaybackStarted();
                    hideTipOnUiThread();
                }
                if (mVodInfo != null && mVideoView != null) {
                    long dur = mVideoView.getDuration();
                    mVodInfo.playPosition = Math.max(0L, progress);
                    if (dur > 0) {
                        mVodInfo.playDuration = dur;
                    }
                    if (!previewMode) {
                        persistVodHistoryProgress(progress, dur, false);
                    }
                }
            }

            @Override
            public long getSavedProgress(String url) {
                return PlayFragment.this.getSavedProgress(url);
            }
        };
        mVideoView.setProgressManager(progressManager);
        mVideoView.addOnStateChangeListener(new VideoView.SimpleOnStateChangeListener() {
            @Override
            public void onPlayStateChanged(int playState) {
                if (webPlayUrl != null && isStartedPlayState(playState)) {
                    markPlaybackStarted();
                    hideTipOnUiThread();
                }
                startDanmuIfReady();
            }
        });
        mController.setListener(new VodController.VodControlListener() {
            @Override
            public void showDanmuSetting() {
                DanmuSettingDialog dialog = new DanmuSettingDialog(requireContext(), mDanmuView);
                dialog.show();
            }

            @Override
            public void searchDanmuUi(boolean longClick) {
                VodInfo.VodSeries series = mVodInfo == null ? null : getCurrentSeries(mVodInfo.playFlag, mVodInfo.playIndex);
                ApiConfig.get().searchDanmuUi(mVodInfo == null ? "" : mVodInfo.name, series == null ? "" : series.name, longClick);
            }

            @Override
            public void playNext(boolean rmProgress) {
                String preProgressKey = progressKey;
                PlayFragment.this.playNext(rmProgress);
                if (rmProgress && preProgressKey != null)
                    CacheManager.delete(MD5.string2MD5(preProgressKey), 0);
            }

            @Override
            public void playPre() {
                PlayFragment.this.playPrevious();
            }

            @Override
            public void preloadNext() {
                if (previewMode || mVodInfo == null || mVodInfo.seriesMap == null) return;
                List<VodInfo.VodSeries> list = VodPlayData.getSeriesList(mVodInfo, mVodInfo.playFlag);
                int nextIdx = nextEpisodeIndex();
                if (list == null || nextIdx < 0 || nextIdx >= list.size()) return;
                VodInfo.VodSeries next = list.get(nextIdx);
                if (next == null || TextUtils.isEmpty(next.url)) return;
                final String targetUrl = next.url.trim();
                if (!targetUrl.startsWith("http://") && !targetUrl.startsWith("https://")) return;
                if (TextUtils.equals(targetUrl, preloadedUrlHint)) return;
                preloadedUrlHint = targetUrl;
                if (preloadExecutor == null || preloadExecutor.isShutdown()) return;
                try {
                    preloadExecutor.execute(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                String host = new java.net.URL(targetUrl).getHost();
                                if (!TextUtils.isEmpty(host)) {
                                    java.net.InetAddress.getByName(host);
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    });
                } catch (java.util.concurrent.RejectedExecutionException ignored) {
                }
            }

            @Override
            public void changeParse(ParseBean pb) {
                autoRetryCount = 0;
                hasAutoSwitchedPlayer = false;
                triedLineFlags.clear();
                doParse(pb);
            }

            @Override
            public void updatePlayerCfg() {
                mVodInfo.playerCfg = mVodPlayerCfg.toString();
                EventBus.getDefault().post(new RefreshEvent(RefreshEvent.TYPE_REFRESH, mVodPlayerCfg));
            }

            @Override
            public void replay(boolean replay) {
                autoRetryCount = 0;
                hasAutoSwitchedPlayer = false;
                triedLineFlags.clear();
                if(replay){
                    play(true);
                }else {
                    if(webPlayUrl!=null && !webPlayUrl.isEmpty()) {
                        stopParse();
                        initParseLoadFound();
                        if(mVideoView!=null) mVideoView.release();
                        goPlayUrl(webPlayUrl,webHeaderMap);
                    }else {
                        play(false);
                    }
                }
            }

            @Override
            public boolean errReplay() {
                // 收到播放器真实 STATE_ERROR 时必须重置 playbackStarted，
                // 防止播中 CDN 403/断流/解码异常被早退吞掉导致永久黑屏无错误面板
                playbackStarted = false;
                boolean handled = errorWithRetry("视频播放出错", false);
                hideTipOnUiThread();
                return handled;
            }

            @Override
            public void switchLine() {
                autoRetryCount = 0;
                triedLineFlags.clear();
                tryNextLine();
            }

            @Override
            public void backToDetail() {
                onBackPressed();
            }

            @Override
            public void selectSubtitle() {
                try {
                    selectMySubtitle();
                } catch (Exception e) {
                    e.printStackTrace();
                }
            }

            @Override
            public void selectAudioTrack() {
                selectMyAudioTrack();
            }

            @Override
            public void prepared() {
                initSubtitleView();
                if (mVideoView != null) mVideoView.prepared();
                startDanmuIfReady();
            }
            @Override
            public void startPlayUrl(String url, HashMap<String, String> headers) {
                if (!TextUtils.isEmpty(m3u8SourceUrl) && !isM3u8ProxyUrl(url)) clearM3u8ProxyUrl();
                goPlayUrl(url, headers);
            }

            @Override
            public void onM3u8ProxyUrl(String proxyUrl, String sourceUrl) {
                m3u8ProxyUrl = proxyUrl;
                m3u8SourceUrl = sourceUrl;
            }

            @Override
            public void clickCast() {
                showCastDialog();
            }

            @Override
            public void setAllowSwitchPlayer(boolean isAllow){allowSwitchPlayer=isAllow;}
        });
        mVideoView.setVideoController(mController);
    }

    private void showCastDialog() {
        if (TextUtils.isEmpty(webPlayUrl)) {
            ToastUtil.error(mContext, "暂无可投屏播放地址");
            return;
        }
        HashMap<String, String> headers = webHeaderMap == null ? null : new HashMap<>(webHeaderMap);
        CastVideo video = new CastVideo(getCastUrl(webPlayUrl), getCastTitle(), headers, getCastPosition());
        CastDeviceDialog dialog = new CastDeviceDialog(requireActivity(), video);
        dialog.setOnCastListener(new CastDeviceDialog.OnCastListener() {
            @Override
            public void onCastSuccess() {
                if (mVideoView != null) mVideoView.pause();
            }

            @Override
            public void onCastFailed() {
            }
        });
        dialog.show();
    }

    private String getCastTitle() {
        if (mVodInfo == null) return "TVBox";
        VodInfo.VodSeries series = getCurrentSeries(mVodInfo.playFlag, mVodInfo.playIndex);
        if (series != null && !TextUtils.isEmpty(series.name)) {
            return mVodInfo.name + " " + series.name;
        }
        return TextUtils.isEmpty(mVodInfo.name) ? "TVBox" : mVodInfo.name;
    }

    private long getCastPosition() {
        try {
            return mVideoView == null ? 0 : mVideoView.getCurrentPosition();
        } catch (Exception e) {
            return 0;
        }
    }

    private String getCastUrl(String url) {
        if (TextUtils.isEmpty(url)) return url;
        if (isM3u8ProxyUrl(url) && !TextUtils.isEmpty(m3u8SourceUrl)) return m3u8SourceUrl;
        String local = ControlManager.get().getAddress(true);
        String server = ControlManager.get().getAddress(false);
        if (!TextUtils.isEmpty(local) && !TextUtils.isEmpty(server) && url.startsWith(local)) {
            return server + url.substring(local.length());
        }
        return url;
    }

    private boolean isM3u8ProxyUrl(String url) {
        return !TextUtils.isEmpty(m3u8ProxyUrl) && url.equals(m3u8ProxyUrl);
    }

    private void clearM3u8ProxyUrl() {
        m3u8ProxyUrl = null;
        m3u8SourceUrl = null;
    }

    //设置字幕
    void setSubtitle(String path) {
        if (path != null && path .length() > 0) {
            // 设置字幕
            mController.mSubtitleView.setVisibility(View.GONE);
            mController.mSubtitleView.setSubtitlePath(path);
            mController.mSubtitleView.setVisibility(View.VISIBLE);
        }
    }

    void selectMySubtitle() throws Exception {
        SubtitleDialog subtitleDialog = new SubtitleDialog(getActivity());
        int playerType = mVodPlayerCfg.getInt("pl");
        if (mController.mSubtitleView.hasInternal && (playerType == 1 || playerType == 2)) {
            subtitleDialog.selectInternal.setVisibility(View.VISIBLE);
        } else {
            subtitleDialog.selectInternal.setVisibility(View.GONE);
        }
        subtitleDialog.setSubtitleViewListener(new SubtitleDialog.SubtitleViewListener() {
            @Override
            public void setTextSize(int size) {
                mController.mSubtitleView.setTextSize(size);
            }
            @Override
            public void setSubtitleDelay(int milliseconds) {
                mController.mSubtitleView.setSubtitleDelay(milliseconds);
            }
            @Override
            public void selectInternalSubtitle() {
                selectMyInternalSubtitle();
            }
            @Override
            public void setTextStyle(int style) {
                setSubtitleViewTextStyle(style);
            }
        });
        subtitleDialog.setSearchSubtitleListener(new SubtitleDialog.SearchSubtitleListener() {
            @Override
            public void openSearchSubtitleDialog() {
                SearchSubtitleDialog searchSubtitleDialog = new SearchSubtitleDialog(getActivity());
                searchSubtitleDialog.setSubtitleLoader(new SearchSubtitleDialog.SubtitleLoader() {
                    @Override
                    public void loadSubtitle(Subtitle subtitle) {
                        runOnUiThreadSafely(new Runnable() {
                            @Override
                            public void run() {
                                String zimuUrl = subtitle.getUrl();
                                LOG.i("echo-Remote Subtitle Url: " + zimuUrl);
                                setSubtitle(zimuUrl);//设置字幕
                                searchSubtitleDialog.dismiss();
                            }
                        });
                    }
                });
                if (mVodInfo != null && mVodInfo.playFlag != null
                        && (mVodInfo.playFlag.contains("Ali") || mVodInfo.playFlag.contains("parse"))) {
                    searchSubtitleDialog.setSearchWord(mVodInfo.playNote);
                } else if (mVodInfo != null) {
                    searchSubtitleDialog.setSearchWord(mVodInfo.name);
                }
                searchSubtitleDialog.show();
            }
        });
        subtitleDialog.setLocalFileChooserListener(new SubtitleDialog.LocalFileChooserListener() {
            @Override
            public void openLocalFileChooserDialog() {
                new ChooserDialog(getActivity())
                        .withFilter(false, false, "srt", "ass", "scc", "stl", "ttml")
                        .withStartFile("/storage/emulated/0/Download")
                        .withChosenListener(new ChooserDialog.Result() {
                            @Override
                            public void onChoosePath(String path, File pathFile) {
                                LOG.i("echo-Local Subtitle Path: " + path);
                                setSubtitle(path);//设置字幕
                            }
                        })
                        .build()
                        .show();
            }
        });
        subtitleDialog.show();
    }

    @SuppressLint("UseCompatLoadingForColorStateLists")
    void setSubtitleViewTextStyle(int style) {
        if (style == 0) {
            mController.mSubtitleView.setTextColor(getContext().getResources().getColor(R.color.md3_on_surface));
        } else if (style == 1) {
            mController.mSubtitleView.setTextColor(getContext().getResources().getColor(R.color.ponyo_gold));
        }
    }

    private boolean isSameTrack(TrackInfoBean left, TrackInfoBean right) {
        return left.renderId == right.renderId
                && left.trackGroupId == right.trackGroupId
                && left.trackId == right.trackId;
    }

    void selectMyAudioTrack() {
        AbstractPlayer mediaPlayer = mVideoView.getMediaPlayer();
        TrackInfo trackInfo = null;
        if (mediaPlayer instanceof IjkMediaPlayer) {
            trackInfo = ((IjkMediaPlayer)mediaPlayer).getTrackInfo();
        }
        if (mediaPlayer instanceof ExoPlayer) {
            trackInfo = ((ExoPlayer)mediaPlayer).getTrackInfo();
        }
        if (trackInfo == null) {
            ToastUtil.error(mContext, "没有音轨");
            return;
        }
        List<TrackInfoBean> bean = trackInfo.getAudio();
        if (bean == null || bean.isEmpty()) {
            ToastUtil.info(mContext, "当前视频无可选音轨");
            return;
        }
        SelectDialog<TrackInfoBean> dialog = new SelectDialog<>(getActivity());
        dialog.setTip("切换音轨");
        dialog.setAdapter(new SelectDialogAdapter.SelectDialogInterface<TrackInfoBean>() {
            @Override
            public void click(TrackInfoBean value, int pos) {
                try {
                    for (TrackInfoBean audio : bean) {
                        audio.selected = isSameTrack(audio, value);
                    }
                    mediaPlayer.pause();
                    long progress = mediaPlayer.getCurrentPosition();//保存当前进度，ijk 切换轨道 会有快进几秒
                    String trackKey = getSeriesTrackKey();
                    if (mediaPlayer instanceof IjkMediaPlayer)((IjkMediaPlayer)mediaPlayer).setTrack(value.trackId, trackKey);
                    if (mediaPlayer instanceof ExoPlayer)((ExoPlayer)mediaPlayer).setTrack(value, trackKey);
                    if (mHandler != null) {
                        mHandler.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                if (!isAdded() || mVideoView == null || mVideoView.getMediaPlayer() != mediaPlayer) return;
                                if (mediaPlayer instanceof IjkMediaPlayer) mediaPlayer.seekTo(progress);
                                mediaPlayer.start();
                            }
                        }, 200);
                    }
                    dialog.dismiss();
                } catch (Exception e) {
                    LOG.e("切换音轨出错");
                }
            }

            @Override
            public String getDisplay(TrackInfoBean val) {
                return val.name;
            }
        }, new DiffUtil.ItemCallback<TrackInfoBean>() {
            @Override
            public boolean areItemsTheSame(@NonNull @NotNull TrackInfoBean oldItem, @NonNull @NotNull TrackInfoBean newItem) {
                return isSameTrack(oldItem, newItem);
            }

            @Override
            public boolean areContentsTheSame(@NonNull @NotNull TrackInfoBean oldItem, @NonNull @NotNull TrackInfoBean newItem) {
                return isSameTrack(oldItem, newItem);
            }
        }, bean, trackInfo.getAudioSelected(false));
        dialog.show();
    }

    void selectMyInternalSubtitle() {
        AbstractPlayer mediaPlayer = mVideoView.getMediaPlayer();
        TrackInfo trackInfo = null;
        if (mediaPlayer instanceof IjkMediaPlayer) {
            trackInfo = ((IjkMediaPlayer) mediaPlayer).getTrackInfo();
        } else if (mediaPlayer instanceof ExoPlayer) {
            trackInfo = ((ExoPlayer) mediaPlayer).getTrackInfo();
        } else {
            return;
        }
        if (trackInfo == null) {
            ToastUtil.error(mContext, "没有内置字幕");
            return;
        }
        List<TrackInfoBean> bean = trackInfo.getSubtitle();
        if (bean.size() < 1) return;
        SelectDialog<TrackInfoBean> dialog = new SelectDialog<>(getActivity());
        dialog.setTip("切换内置字幕");
        dialog.setAdapter(new SelectDialogAdapter.SelectDialogInterface<TrackInfoBean>() {
            @Override
            public void click(TrackInfoBean value, int pos) {
                try {
                    for (TrackInfoBean subtitle : bean) {
                        subtitle.selected = isSameTrack(subtitle, value);
                    }
                    mController.mSubtitleView.destroy();
                    mController.mSubtitleView.clearSubtitleCache();
                    mController.mSubtitleView.isInternal = true;
                    mController.mSubtitleView.setVisibility(View.VISIBLE);
                    if (mediaPlayer instanceof IjkMediaPlayer) {
                        mediaPlayer.pause();
                        long progress = mediaPlayer.getCurrentPosition();//保存当前进度，ijk 切换轨道 会有快进几秒
                        ((IjkMediaPlayer) mediaPlayer).setTrack(value.trackId);
                        if (mHandler != null) {
                            mHandler.postDelayed(new Runnable() {
                                @Override
                                public void run() {
                                    if (!isAdded() || mVideoView == null || mVideoView.getMediaPlayer() != mediaPlayer) return;
                                    mediaPlayer.seekTo(progress);
                                    mediaPlayer.start();
                                }
                            }, 800);
                        }
                    } else if (mediaPlayer instanceof ExoPlayer) {
                        ((ExoPlayer) mediaPlayer).setTrack(value, "");
                    }
                    dialog.dismiss();
                } catch (Exception e) {
                    LOG.e("切换内置字幕出错");
                }
            }

            @Override
            public String getDisplay(TrackInfoBean val) {
                return val.name;
            }
        }, new DiffUtil.ItemCallback<TrackInfoBean>() {
            @Override
            public boolean areItemsTheSame(@NonNull @NotNull TrackInfoBean oldItem, @NonNull @NotNull TrackInfoBean newItem) {
                return isSameTrack(oldItem, newItem);
            }

            @Override
            public boolean areContentsTheSame(@NonNull @NotNull TrackInfoBean oldItem, @NonNull @NotNull TrackInfoBean newItem) {
                return isSameTrack(oldItem, newItem);
            }
        }, bean, trackInfo.getSubtitleSelected(false));
        dialog.show();
    }

    /**
     * 以带 300ms 延迟的方式展示缓冲 spinner；{@code msg} 作为慢网提示文案，
     * 超过 3s 未结束时才会浮现。快速完成的请求完全不闪 Loading。
     */
    private void runOnUiThreadSafely(Runnable action) {
        if (action == null || !isAdded()) return;
        androidx.fragment.app.FragmentActivity act = getActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        act.runOnUiThread(() -> {
            if (!isAdded() || act.isFinishing() || act.isDestroyed() || getView() == null) return;
            action.run();
        });
    }

    void setTip(String msg, boolean loading, boolean err) {
        runOnUiThreadSafely(new Runnable() { //影魔
            @Override
            public void run() {
                if (mPlayLoadTip != null) {
                    // 文案立即可见（它本身就是用户可读的状态说明），spinner 走延迟调度
                    mPlayLoadTip.setText(msg);
                    mPlayLoadTip.setVisibility(View.VISIBLE);
                }
                if (mPlayLoadingIndicator != null) {
                    if (loading) {
                        mPlayLoadingIndicator.show();
                    } else {
                        mPlayLoadingIndicator.hide();
                    }
                }
                if (mPlayLoadErr != null) {
                    mPlayLoadErr.setVisibility(err ? View.VISIBLE : View.GONE);
                }
            }
        });
    }

    void hideTip() {
        if (mPlayLoadTip != null) mPlayLoadTip.setVisibility(View.GONE);
        if (mPlayLoadingIndicator != null) mPlayLoadingIndicator.hide();
        if (mPlayLoadErr != null) mPlayLoadErr.setVisibility(View.GONE);
    }

    void hideTipOnUiThread() {
        runOnUiThreadSafely(new Runnable() {
            @Override
            public void run() {
                hideTip();
            }
        });
    }

    boolean errorWithRetry(String err, boolean finish) {
        if (isPlaybackStarted()) {
            cancelPlayTimeout();
            hideTipOnUiThread();
            return true;  // 已开播的瞬时错误不打断播放，视为已处理
        }
        if (!autoRetry()) {
            cancelPlayTimeout();
            if (!isAdded()) return true;  // fragment 已分离，无需展示错误面板
            runOnUiThreadSafely(new Runnable() {
                @Override
                public void run() {
                    if (previewMode) {
                        // 预览失败：由宿主页面回退显示海报，预览区域不再展示错误提示
                        hideTipOnUiThread();
                        EventBus.getDefault().post(new RefreshEvent(RefreshEvent.TYPE_PREVIEW_ERROR));
                        return;
                    }
                    if (mController != null) {
                        hideTipOnUiThread();
                        mController.showErrorPanel(err);
                    } else if (finish) {
                        setTip(err, false, true);
                        ToastUtil.info(mContext, err);
                    } else {
                        setTip(err, false, true);
                    }
                }
            });
            return false;  // 自动重试/换线均未接管，需要展示错误面板
        }
        return true;  // 自动重试或换线已接管
    }

    void playUrl(String url, HashMap<String, String> headers) {
        startSwitchLinePlayTimeout();
        url = attachProxySiteKey(url);
        if(!url.startsWith("data:application"))EventBus.getDefault().post(new RefreshEvent(RefreshEvent.TYPE_REFRESH, url));//更新播放地址
        if (!Hawk.get(HawkConfig.M3U8_PURIFY, false)) {
            goPlayUrl(url,headers);
            return;
        }
        if (url.startsWith("http://127.0.0.1") || !url.contains(".m3u8")) {
            goPlayUrl(url,headers);
            return;
        }
        if(DefaultConfig.noAd(mVodInfo.playFlag)){
            goPlayUrl(url,headers);
            return;
        }
        LOG.i("echo-playM3u8:" + url);
        mController.playM3u8(url,headers);
    }
    public void goPlayUrl(String url, HashMap<String, String> headers) {
        LOG.i("echo-goPlayUrl:" + url);
        if (TextUtils.isEmpty(url)) {
            handleResolvePlayUrlFailed("获取播放地址为空");
            return;
        }
        url = maybeWrapHls(url, headers);
        if(autoRetryCount==0)webPlayUrl=url;
        if (mActivity == null) return;
        if (!isAdded()) return;
        final String finalUrl = url;
        runOnUiThreadSafely(new Runnable() {
            @Override
            public void run() {
                stopParse();
                if (mVideoView != null) {
                    mVideoView.release();
                    if (finalUrl != null) {
                        String url = finalUrl;
                        try {
                            int playerType = mVodPlayerCfg.getInt("pl");
                            if (playerType >= 10) {
                                androidx.fragment.app.FragmentActivity act = getActivity();
                                if (act == null || act.isFinishing() || act.isDestroyed()) return;
                                VodInfo.VodSeries vs = getCurrentSeries(mVodInfo.playFlag, mVodInfo.playIndex);
                                String playTitle = mVodInfo.name + (vs == null || TextUtils.isEmpty(vs.name) ? "" : " " + vs.name);
                                setTip("调用外部播放器" + PlayerHelper.getPlayerName(playerType) + "进行播放", true, false);
                                boolean callResult = false;
                                long progress = getSavedProgress(progressKey);
                                callResult = PlayerHelper.runExternalPlayer(playerType, act, url, playTitle, playSubtitle, headers, progress);
                                setTip("调用外部播放器" + PlayerHelper.getPlayerName(playerType) + (callResult ? "成功" : "失败"), callResult, !callResult);
                                return;
                            }
                        } catch (JSONException e) {
                            e.printStackTrace();
                        }
                        hideTip();
                        playTimeoutBasePosition = getSavedProgress(progressKey);
                        // 回片头：把历史起播进度交给 controller，由其判定是否提示"长按左键返回片头"
                        // 注意：内部会按 previewMode 守卫，预览小窗（非全屏）不启用该逻辑
                        mController.prepareStartTipIfResumed(playTimeoutBasePosition);
                        if (url.startsWith("data:application/dash+xml;base64,")) {
                            PlayerHelper.updateCfg(mVideoView, mVodPlayerCfg, 2);
                            App.getInstance().setDashData(url.split("base64,")[1]);
                            url = ControlManager.get().getAddress(true) + "dash/proxy.mpd";
                        } else if (url.contains(".mpd") || url.contains("type=mpd")) {
                            PlayerHelper.updateCfg(mVideoView, mVodPlayerCfg, 2);
                        } else {
                            PlayerHelper.updateCfg(mVideoView, mVodPlayerCfg);
                        }
                        // 详情页预览强制 SurfaceView：TextureView 在容器尺寸切换后会复用旧 SurfaceTexture 导致黑屏。
                        applyPreviewRenderFactory();
                        mController.hidePauseRoot();
                        mVideoView.setProgressKey(progressKey);
                        if (headers != null) {
                            mVideoView.setUrl(url, headers);
                        } else {
                            mVideoView.setUrl(url);
                        }
                        startSwitchLinePlayTimeout();
                        mVideoView.start();
                        mController.resetSpeed();
                    }
                }
            }
        });
    }

    private String maybeWrapHls(String url, HashMap<String, String> headers) {
        if (url == null || url.isEmpty()) return url;
        if (url.startsWith("data:") || url.startsWith("http://127.0.0.1") || url.startsWith("http://localhost")) return url;
        if (url.contains(".mpd") || url.contains("type=mpd")) return url;
        if (!url.toLowerCase().contains(".m3u8")) return url;
        if (!Hawk.get(HawkConfig.HLS_CACHE, true)) return url;
        String wrapped = com.github.tvbox.osc.util.HlsCacheProxy.wrap(url, headers);
        return wrapped == null ? url : wrapped;
    }

    private String attachProxySiteKey(String url) {
        if (TextUtils.isEmpty(url) || TextUtils.isEmpty(sourceKey)) return url;
        if (!url.startsWith(ControlManager.get().getAddress(true) + "proxy?")) return url;
        if (url.contains("siteKey=")) return url;
        try {
            return url + (url.contains("?") ? "&" : "?") + "siteKey=" + URLEncoder.encode(sourceKey, "UTF-8");
        } catch (Throwable th) {
            return url + (url.contains("?") ? "&" : "?") + "siteKey=" + sourceKey;
        }
    }

    private void initSubtitleView() {
        TrackInfo trackInfo = null;
        AbstractPlayer mediaPlayer = mVideoView.getMediaPlayer();
        if (mediaPlayer instanceof IjkMediaPlayer) {
            trackInfo = ((IjkMediaPlayer)mediaPlayer).getTrackInfo();
            if (trackInfo != null && trackInfo.getSubtitle().size() > 0) {
                mController.mSubtitleView.hasInternal = true;
            }
            //默认选中第一个音轨 一般第一个音轨是国语 && 加载上一次选中的
            ((IjkMediaPlayer)mediaPlayer).loadDefaultTrack(trackInfo, getSeriesTrackKey());
            ((IjkMediaPlayer)mediaPlayer).setOnTimedTextListener(new IMediaPlayer.OnTimedTextListener() {
                @Override
                public void onTimedText(IMediaPlayer mp, IjkTimedText text) {
                    if(text==null)return;
                    if (mController.mSubtitleView.isInternal) {
                        com.github.tvbox.osc.subtitle.model.Subtitle subtitle = new com.github.tvbox.osc.subtitle.model.Subtitle();
                        subtitle.content = text.getText();
                        mController.mSubtitleView.onSubtitleChanged(subtitle);
                    }
                }
            });
        }
        if(mediaPlayer instanceof ExoPlayer){
            ExoPlayer exoPlayer = (ExoPlayer) mediaPlayer;
            trackInfo = exoPlayer.getTrackInfo();
            if (trackInfo != null && trackInfo.getSubtitle().size() > 0) {
                mController.mSubtitleView.hasInternal = true;
            }
            exoPlayer.setOnSubtitleCueListener(new ExoPlayer.OnSubtitleCueListener() {
                @Override
                public void onCueText(String text) {
                    if (mController != null && mController.mSubtitleView != null && mController.mSubtitleView.isInternal) {
                        com.github.tvbox.osc.subtitle.model.Subtitle subtitle = new com.github.tvbox.osc.subtitle.model.Subtitle();
                        subtitle.content = text == null ? "" : text;
                        mController.mSubtitleView.onSubtitleChanged(subtitle);
                    }
                }
            });
            //加载上一次选中的
            exoPlayer.loadDefaultTrack(getSeriesTrackKey());
            mController.setMediaTrackSummary(
                    exoPlayer.getVideoCodecLabel(),
                    exoPlayer.getVideoFrameRate(),
                    exoPlayer.getAudioTrackSummary());
        } else {
            mController.setMediaTrackSummary("", 0f, "");
        }
        mController.mSubtitleView.bindToMediaPlayer(mVideoView.getMediaPlayer());
        mController.mSubtitleView.setPlaySubtitleCacheKey(subtitleCacheKey);
        String subtitlePathCache = TextUtils.isEmpty(subtitleCacheKey)
                ? null
                : (String) CacheManager.getCache(MD5.string2MD5(subtitleCacheKey));
        if (subtitlePathCache != null && !subtitlePathCache.isEmpty()) {
            mController.mSubtitleView.setSubtitlePath(subtitlePathCache);
        } else {
            if (playSubtitle != null && playSubtitle .length() > 0) {
                mController.mSubtitleView.setSubtitlePath(playSubtitle);
            } else {
                if (mController.mSubtitleView.hasInternal) {
                    mController.mSubtitleView.isInternal = true;
                    if (trackInfo != null && trackInfo.getSubtitle().size()>0) {
                        List<TrackInfoBean> subtitleTrackList = trackInfo.getSubtitle();
                        int selectedIndex = trackInfo.getSubtitleSelected(true);
                        boolean hasCh =false;
                        for(TrackInfoBean subtitleTrackInfoBean : subtitleTrackList) {
                            String lowerLang = subtitleTrackInfoBean.language == null ? "" : subtitleTrackInfoBean.language.toLowerCase();
                            if (lowerLang.contains("zh") || lowerLang.contains("ch") || lowerLang.contains("国语")) {
                                hasCh=true;
                                boolean alreadySelected = subtitleTrackInfoBean.selected
                                        || (mediaPlayer instanceof IjkMediaPlayer && selectedIndex == subtitleTrackInfoBean.trackId);
                                if (!alreadySelected) {
                                    if (mediaPlayer instanceof IjkMediaPlayer) {
                                        ((IjkMediaPlayer) mediaPlayer).setTrack(subtitleTrackInfoBean.trackId);
                                    } else if (mediaPlayer instanceof ExoPlayer) {
                                        ((ExoPlayer) mediaPlayer).setTrack(subtitleTrackInfoBean, "");
                                    }
                                    break;
                                }
                            }
                        }
                        if(!hasCh) {
                            if (mediaPlayer instanceof IjkMediaPlayer) {
                                ((IjkMediaPlayer) mediaPlayer).setTrack(subtitleTrackList.get(0).trackId);
                            } else if (mediaPlayer instanceof ExoPlayer) {
                                ((ExoPlayer) mediaPlayer).setTrack(subtitleTrackList.get(0), "");
                            }
                        }
                    }
                }
            }
        }
    }

    private void initViewModel() {
        sourceViewModel = new ViewModelProvider(this).get(SourceViewModel.class);
        sourceViewModel.playResult.observe(this, new Observer<JSONObject>() {
            @Override
            public void onChanged(JSONObject info) {
                if (info == null) publishQuality(null);
                if (info != null) {
                    try {
                        if (isStalePlayResult(info)) {
                            LOG.i("echo-ignore stale play result");
                            return;
                        }
                        publishQuality(info);
                        webPlayUrl = null;
                        progressKey = info.optString("proKey", null);
                        boolean parse = info.optString("parse", "1").equals("1");
                        boolean jx = info.optString("jx", "0").equals("1");
                        playSubtitle = info.optString("subt", /*"https://dash.akamaized.net/akamai/test/caption_test/ElephantsDream/ElephantsDream_en.vtt"*/"");
                        if(playSubtitle.isEmpty() && info.has("subs")) {
                            try {
                                JSONObject obj =info.getJSONArray("subs").optJSONObject(0);
                                String url = obj.optString("url", "");
                                if (!TextUtils.isEmpty(url) && !FileUtils.hasExtension(url)) {
                                    String format = obj.optString("format", "");
                                    String name = obj.optString("name", "字幕");
                                    String ext = ".srt";
                                    switch (format) {
                                        case "text/x-ssa":
                                            ext = ".ass";
                                            break;
                                        case "text/vtt":
                                            ext = ".vtt";
                                            break;
                                        case "application/x-subrip":
                                            ext = ".srt";
                                            break;
                                        case "text/lrc":
                                            ext = ".lrc";
                                            break;
                                    }
                                    String filename = name + (name.toLowerCase().endsWith(ext) ? "" : ext);
                                    url += "#" + mController.encodeUrl(filename);
                                }
                                playSubtitle = url;
                            } catch (Throwable th) {
                            }
                        }
                        String newSubtKey = info.optString("subtKey", "");
                        if (!TextUtils.isEmpty(newSubtKey)) {
                            subtitleCacheKey = newSubtKey;
                        }
                        String playUrl = info.optString("playUrl", "");
                        String msg = info.optString("msg", "");
                        if (!TextUtils.isEmpty(msg)) {
                            handleResolvePlayUrlFailed(msg);
                            return;
                        }
                        String flag = info.optString("flag");
                        String url = info.getString("url");
                        String danmaku = info.optString("danmaku", "");
                        if (DanmakuApi.hasCustomApi()) danmaku = "";
                        final String danmuProgressKey = progressKey;
                        boolean fallbackToDefaultSearch = DanmakuApi.isUseDefault() && danmaku.trim().startsWith("http");
                        if(url.startsWith("[")){
                            url=mController.firstUrlByArray(url);
                        }
                        HashMap<String, String> headers = null;
                        webUserAgent = null;
                        webHeaderMap = null;
                        headers = getHeaders(info);
                        if (headers != null) {
                            webHeaderMap = headers;
                            webUserAgent = getHeaderValue(headers, "user-agent");
                            if (webUserAgent != null) webUserAgent = webUserAgent.trim();
                        }
                        if (parse || jx) {
                            // ===== 网盘参数直达服务器无损直连 =====
                            // jx=1：url 是网盘 Base64 参数（如 BY7b22...），不是可播地址。
                            // 本地解析器（type:0 web 嗅探）无法处理网盘参数，且按 flag 过滤后
                            // 常无可用解析器（15ms 即失败）。改为绕过 initParse 的解析器选择，
                            // 直达 doServerParse：服务器按 title/ep/ep_index 搜采集站直出 m3u8。
                            // parseFlag/webUrl 先赋值，doServerParse 依赖这两个字段构造请求。
                            if (jx) {
                                parseFlag = flag;
                                webUrl = url;
                                mController.showParse(false);
                                doServerParse(null, flag, url);
                            } else {
                                boolean userJxList = playUrl.isEmpty() && ApiConfig.get().getVipParseFlags().contains(flag);
                                initParse(flag, userJxList, playUrl, url);
                            }
                        } else {
                            mController.showParse(false);
                            playUrl(playUrl + url, headers);
                        }
                        checkDanmu(danmaku, fallbackToDefaultSearch ? () -> {
                            if (DanmakuApi.isUseDefault() && TextUtils.equals(danmuProgressKey, progressKey)) {
                                searchDanmu("");
                            }
                        } : null);
                        searchDanmu(danmaku);
                    } catch (Throwable th) {
                        handleResolvePlayUrlFailed("获取播放信息错误");
                    }
                } else {
//                    获取播放信息错误后只需再重试一次
                    handleResolvePlayUrlFailed("获取播放信息错误");
                }
            }
        });
    }

    public boolean selectQuality(int position) {
        if (qualityResult == null) return false;
        try {
            JSONArray urls = new JSONArray(qualityResult.optString("url"));
            String url = urls.optString(position * 2 + 1);
            if (TextUtils.isEmpty(url)) return false;
            String playUrl = qualityResult.optString("playUrl", "");
            String flag = qualityResult.optString("flag");
            boolean parse = qualityResult.optString("parse", "1").equals("1");
            boolean jx = qualityResult.optString("jx", "0").equals("1");
            HashMap<String, String> headers = getHeaders(qualityResult);
            if (parse || jx) {
                // 同 onChanged：jx=1 网盘参数直达服务器无损直连（见上方注释）
                if (jx) {
                    parseFlag = flag;
                    webUrl = url;
                    mController.showParse(false);
                    doServerParse(null, flag, url);
                } else {
                    boolean userJxList = playUrl.isEmpty() && ApiConfig.get().getVipParseFlags().contains(flag);
                    initParse(flag, userJxList, playUrl, url);
                }
            } else {
                mController.showParse(false);
                playUrl(playUrl + url, headers);
            }
            return true;
        } catch (Throwable th) {
            return false;
        }
    }

    private void publishQuality(JSONObject info) {
        try {
            JSONArray urls = new JSONArray(info == null ? "" : info.optString("url"));
            if (urls.length() < 4 || urls.length() % 2 != 0) throw new JSONException("invalid quality urls");
            qualityResult = new JSONObject(info.toString());
            EventBus.getDefault().post(new RefreshEvent(RefreshEvent.TYPE_PLAY_QUALITY, qualityResult));
        } catch (Throwable th) {
            qualityResult = null;
            EventBus.getDefault().post(new RefreshEvent(RefreshEvent.TYPE_PLAY_QUALITY, null));
        }
    }

    private void searchDanmu(String danmaku) {
        if (!TextUtils.isEmpty(danmaku) || !DanmakuApi.canSearch() || mVodInfo == null) return;
        VodInfo.VodSeries series = getCurrentSeries(mVodInfo.playFlag, mVodInfo.playIndex);
        String key = progressKey;
        DanmakuApi.search(mVodInfo.name, series == null ? "" : series.name, new DanmakuApi.SearchCallback() {
            @Override
            public void onFound(String url) {
                if (!TextUtils.equals(key, progressKey)) return;
                checkDanmu(url);
            }

            @Override
            public void onNotFound() {
                if (!TextUtils.equals(key, progressKey)) return;
                checkDanmu("");
            }
        });
    }

    boolean isStalePlayResult(JSONObject info) {
        if (mVodInfo == null || mVodInfo.seriesMap == null || TextUtils.isEmpty(progressKey)) return false;
        String resultKey = info.optString("proKey", "");
        if (!TextUtils.isEmpty(resultKey) && !progressKey.equals(resultKey)) return true;
        String resultFlag = info.optString("flag", "");
        if (!TextUtils.isEmpty(resultFlag) && !resultFlag.equals(mVodInfo.playFlag)) return true;
        String sourceUrl = info.optString("key", "");
        if (!TextUtils.isEmpty(sourceUrl)) {
            VodInfo.VodSeries vs = getCurrentSeries(mVodInfo.playFlag, mVodInfo.playIndex);
            return vs != null && !sourceUrl.equals(vs.url);
        }
        return false;
    }

    public void setData(Bundle bundle) {
        // 先作废进行中的 playerContent，避免旧线路解析结果盖住新源。
        if (sourceViewModel != null) {
            sourceViewModel.cancelPlayRequest();
        }
        mVodInfo = App.getInstance().getVodInfo();
        sourceKey = bundle.getString("sourceKey");
        sourceBean = ApiConfig.get().getSource(sourceKey);
        ApiConfig.get().setCurrentPlaySourceKey(sourceKey);
        initPlayerCfg();
        triedLineFlags.clear();
        LOG.i("echo-setData key=" + sourceKey
                + " flag=" + (mVodInfo == null ? "" : mVodInfo.playFlag)
                + " id=" + (mVodInfo == null ? "" : mVodInfo.id)
                + " index=" + (mVodInfo == null ? -1 : mVodInfo.playIndex));
        play(false);
    }

    private void initData() {
        /*Intent intent = getIntent();
        if (intent != null && intent.getExtras() != null) {

        }*/
    }

    void initPlayerCfg() {
        try {
            mVodPlayerCfg = new JSONObject(mVodInfo.playerCfg);
        } catch (Throwable th) {
            mVodPlayerCfg = new JSONObject();
        }
        try {
            if (!mVodPlayerCfg.has("pl")) {
                int defaultPlayType = Hawk.get(HawkConfig.PLAY_TYPE, 1);
                mVodPlayerCfg.put("pl", (sourceBean == null || sourceBean.getPlayerType() == -1) ? defaultPlayType : sourceBean.getPlayerType());
            }
            if (!mVodPlayerCfg.has("pr")) {
                mVodPlayerCfg.put("pr", Hawk.get(HawkConfig.PLAY_RENDER, HawkConfig.DEFAULT_PLAY_RENDER));
            }
            if (!mVodPlayerCfg.has("ijk")) {
                mVodPlayerCfg.put("ijk", Hawk.get(HawkConfig.IJK_CODEC, "硬解码"));
            }
            if (!mVodPlayerCfg.has("sc")) {
                mVodPlayerCfg.put("sc", Hawk.get(HawkConfig.PLAY_SCALE, 0));
            }
            if (!mVodPlayerCfg.has("sp")) {
                float savedSpeed = com.github.tvbox.osc.util.PlaybackPrefsHelper.clampSpeed(
                        Hawk.get(HawkConfig.PLAY_SPEED, 1.0f));
                mVodPlayerCfg.put("sp", savedSpeed);
            }
            if (!mVodPlayerCfg.has("st")) {
                mVodPlayerCfg.put("st", 0);
            }
            if (!mVodPlayerCfg.has("et")) {
                mVodPlayerCfg.put("et", 0);
            }
        } catch (Throwable th) {

        }
        mController.setPlayerConfig(mVodPlayerCfg);
    }

    public boolean onBackPressed() {
        int requestedOrientation = requireActivity().getRequestedOrientation();
        if (requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_PORTRAIT || requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT || requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT) {
            requireActivity().setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
            mController.mLandscapePortraitBtn.setText("竖屏");
        }
        if (mController.onBackPressed()) {
            return true;
        }
        return false;
    }

    public void setExitingPreview(boolean exitingPreview) {
        this.exitingPreview = exitingPreview;
    }

    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event != null) {
            if (mController.onKeyEvent(event)) {
                return true;
            }
        }
        return false;
    }

    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (event !=null) {
            if (mController.onKeyDown(keyCode,event)) {
                return true;
            }
        }
        return false;
    }

    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (event !=null) {
            if (mController.onKeyUp(keyCode,event)) {
                return true;
            }
        }
        return false;
    }

    private boolean mUserPaused = false;

    private void persistVodHistoryProgress(long progress, long dur, boolean force) {
        if (mVodInfo == null || dur <= 0 || progress <= 0
                || TextUtils.isEmpty(mVodInfo.sourceKey) || TextUtils.isEmpty(mVodInfo.id)) {
            return;
        }
        long nowElapsed = android.os.SystemClock.elapsedRealtime();
        if (!force
                && nowElapsed - lastHistoryProgressPersistMs < 15000L
                && lastHistoryPersistedPos >= 0L
                && Math.abs(progress - lastHistoryPersistedPos) < 15000L) {
            return;
        }
        lastHistoryProgressPersistMs = nowElapsed;
        lastHistoryPersistedPos = progress;
        VodInfo.VodSeries vs = getCurrentSeries(mVodInfo.playFlag, mVodInfo.playIndex);
        java.util.List<VodInfo.VodSeries> list = VodPlayData.getSeriesList(mVodInfo, mVodInfo.playFlag);
        boolean isSeries = list != null && list.size() > 1;
        final String sk = mVodInfo.sourceKey;
        final VodInfo snapshot = mVodInfo.copy();
        snapshot.playNote = vs == null ? "" : vs.name;
        snapshot.playPosition = Math.max(0L, progress);
        snapshot.playDuration = dur;
        if (!historyProgressExecutor.isShutdown()) {
            try {
                historyProgressExecutor.execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            com.github.tvbox.osc.cache.RoomDataManger.insertVodRecord(sk, snapshot);
                        } catch (Throwable ignored) {
                        }
                    }
                });
            } catch (java.util.concurrent.RejectedExecutionException ignored) {
            }
        }
        try {
            com.github.tvbox.osc.util.TvWatchNextHelper.publishOrUpdate(
                    getContext(),
                    mVodInfo.sourceKey,
                    mVodInfo.id,
                    mVodInfo.name,
                    vs == null ? "" : vs.name,
                    mVodInfo.pic,
                    progress,
                    dur,
                    isSeries
            );
        } catch (Throwable ignored) {
        }
    }

    private void flushCurrentPlaybackProgress() {
        try {
            if (mVodInfo == null) return;
            long pos = mVodInfo.playPosition;
            long dur = mVodInfo.playDuration;
            if (mVideoView != null) {
                long curPos = mVideoView.getCurrentPosition();
                long curDur = mVideoView.getDuration();
                if (curPos > 0) pos = curPos;
                if (curDur > 0) dur = curDur;
            }
            if (pos > 0 && !TextUtils.isEmpty(progressKey)) {
                CacheManager.save(MD5.string2MD5(progressKey), pos);
            }
            mVodInfo.playPosition = Math.max(0L, pos);
            if (dur > 0) mVodInfo.playDuration = dur;
            if (!previewMode && dur > 0 && pos > 0) {
                persistVodHistoryProgress(pos, dur, true);
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        if (mSysWebView != null) {
            try { mSysWebView.onPause(); } catch (Throwable ignored) {}
        }
        if (audioFocusHelper != null) audioFocusHelper.abandonFocus();
        flushCurrentPlaybackProgress();
        if (mVideoView != null) {
            if (exitingPreview) {
                mVideoView.setMute(true);
            }
            mVideoView.pause();
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        exitingPreview = false;
        if (!previewMode) {
            ensureAudioFocusHelper().requestFocus();
        }
        if (mVideoView != null && !mUserPaused) {
            mVideoView.setMute(false);
            mVideoView.resume();
        }
    }

    private com.github.tvbox.osc.player.TvAudioFocusHelper ensureAudioFocusHelper() {
        if (audioFocusHelper == null) {
            audioFocusHelper = new com.github.tvbox.osc.player.TvAudioFocusHelper(
                    getContext(),
                    new com.github.tvbox.osc.player.TvAudioFocusHelper.Listener() {
                        @Override
                        public void onPauseForAudioFocus() {
                            if (mVideoView != null && mVideoView.isPlaying()) {
                                mVideoView.pause();
                            }
                        }

                        @Override
                        public void onResumeForAudioFocus() {
                            if (mVideoView != null && !previewMode && !mUserPaused) {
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
    public void onHiddenChanged(boolean hidden) {
        if (hidden) {
            if (mVideoView != null) {
                mVideoView.pause();
            }
        } else {
            if (mVideoView != null) {
                mVideoView.resume();
            }
        }
        super.onHiddenChanged(hidden);
    }

    @Override
    public void onDestroyView() {
        if (audioFocusHelper != null) audioFocusHelper.abandonFocus();
        preloadExecutor.shutdownNow();
        flushCurrentPlaybackProgress();
        super.onDestroyView();
        ApiConfig.get().setCurrentPlaySourceKey("");
        cancelPlayTimeout();
        // 清空缓冲调度的 Handler 队列，避免泄漏
        if (mPlayLoadingIndicator != null) mPlayLoadingIndicator.release();
        EventBus.getDefault().unregister(this);
        if (danmuLoadController != null) {
            danmuLoadController.destroy();
            danmuLoadController = null;
        }
        if (mVideoView != null) {
            mVideoView.release();
            mVideoView = null;
        }
        historyProgressExecutor.shutdown();
        stopLoadWebView(true);
        stopParse();
        mHandler.removeCallbacksAndMessages(null);
        if (parseThreadPool != null) {
            parseThreadPool.shutdownNow();
        }
        mController.stopOther();
    }

    private VodInfo mVodInfo;
    private JSONObject mVodPlayerCfg;
    private String sourceKey;
    private SourceBean sourceBean;
    // G03: 当前解析请求的 Call 与会话编号，用于取消和丢弃旧响应
    private okhttp3.Call mCurrentParseCall;
    private int mParseSessionId = 0;

    public static int computeNextEpisodeIndex(int playIndex, boolean reverseSort) {
        return reverseSort ? playIndex - 1 : playIndex + 1;
    }

    public static int computePrevEpisodeIndex(int playIndex, boolean reverseSort) {
        return reverseSort ? playIndex + 1 : playIndex - 1;
    }

    public static int computeLogicalEpisodeNumber(int playIndex, int seriesCount, boolean reverseSort) {
        if (seriesCount <= 0) return playIndex + 1;
        return reverseSort ? (seriesCount - playIndex) : (playIndex + 1);
    }

    private int nextEpisodeIndex() {
        return mVodInfo == null ? -1 : computeNextEpisodeIndex(mVodInfo.playIndex, mVodInfo.reverseSort);
    }

    private int prevEpisodeIndex() {
        return mVodInfo == null ? -1 : computePrevEpisodeIndex(mVodInfo.playIndex, mVodInfo.reverseSort);
    }

    private int logicalEpisodeNumber(int seriesCount) {
        return mVodInfo == null ? 1 : computeLogicalEpisodeNumber(mVodInfo.playIndex, seriesCount, mVodInfo.reverseSort);
    }

    private String buildStableEpisodeKey(VodInfo.VodSeries vs, String suffix) {
        String idPart = (vs != null && !TextUtils.isEmpty(vs.name)) ? vs.name.trim()
                : (vs != null && !TextUtils.isEmpty(vs.url) ? MD5.string2MD5(vs.url) : String.valueOf(mVodInfo.playIndex));
        return mVodInfo.sourceKey + "-" + mVodInfo.id + "-" + mVodInfo.playFlag + "-" + idPart + suffix;
    }

    private void playNext(boolean isProgress) {
        triedLineFlags.clear();
        List<VodInfo.VodSeries> nextList = VodPlayData.getSeriesList(mVodInfo);
        int nextIdx = nextEpisodeIndex();
        boolean hasNext = !nextList.isEmpty() && nextIdx >= 0 && nextIdx < nextList.size();
        if (!hasNext) {
            ToastUtil.info(requireContext(), "已经是最后一集了!");
            return;
        }
        if (isProgress && !previewMode && mController != null) {
            VodInfo.VodSeries nextEp = nextList.get(nextIdx);
            if (nextEp != null && !TextUtils.isEmpty(nextEp.name)) {
                ToastUtil.info(requireContext(), "即将播放：" + nextEp.name);
            }
        }
        mVodInfo.playIndex = nextIdx;
        play(false);
    }

    private void playPrevious() {
        triedLineFlags.clear();
        List<VodInfo.VodSeries> previousList = VodPlayData.getSeriesList(mVodInfo);
        int prevIdx = prevEpisodeIndex();
        boolean hasPre = !previousList.isEmpty() && prevIdx >= 0 && prevIdx < previousList.size();
        if (!hasPre) {
            ToastUtil.info(requireContext(), "已经是第一集了!");
            return;
        }
        mVodInfo.playIndex = prevIdx;
        play(false);
    }

    private int autoRetryCount = 0;
    private long lastRetryTime = 0;  // 记录上次调用时间（毫秒）

    private boolean allowSwitchPlayer = true;
    private boolean hasAutoSwitchedPlayer = false;
    private int autoSwitchedPlayerType = -1;
    private boolean allowAutoSwitchLine = true;
    private boolean playbackStarted = false;
    private long playTimeoutBasePosition = 0;
    private java.util.Set<String> triedLineFlags = new java.util.HashSet<>();  // 记录已尝试过的线路

    private void restoreAutoSwitchedPlayer() {
        if (autoSwitchedPlayerType < 0) return;
        try {
            LOG.i("echo-autoRetry restore player: " + mVodPlayerCfg.optInt("pl", -1) + " -> " + autoSwitchedPlayerType);
            mVodPlayerCfg.put("pl", autoSwitchedPlayerType);
            mVodInfo.playerCfg = mVodPlayerCfg.toString();
            mController.setPlayerConfig(mVodPlayerCfg);
            EventBus.getDefault().post(new RefreshEvent(RefreshEvent.TYPE_REFRESH, mVodPlayerCfg));
        } catch (Throwable th) {
            th.printStackTrace();
        } finally {
            autoSwitchedPlayerType = -1;
        }
    }

    boolean autoRetry() {
        long currentTime = System.currentTimeMillis();
        if (currentTime - lastRetryTime > 60_000){
            LOG.i("echo-reset-autoRetryCount");
            autoRetryCount = 0;
            allowSwitchPlayer = true;
            hasAutoSwitchedPlayer = false;
            triedLineFlags.clear();
        }

        lastRetryTime = currentTime;  // 更新上次调用时间
        if (loadFoundVideoUrls != null && loadFoundVideoUrls.size() > 0) {
            autoRetryFromLoadFoundVideoUrls();
            return true;
        }
        if (webPlayUrl != null) {
            if (allowSwitchPlayer && !hasAutoSwitchedPlayer) {
                LOG.i("echo-autoRetry switch player and replay current url");
                int playerType = mVodPlayerCfg.optInt("pl", -1);
                boolean switchSkipped = mController.switchPlayer();
                hasAutoSwitchedPlayer = true;
                allowSwitchPlayer = false;
                if (!switchSkipped) {
                    autoSwitchedPlayerType = playerType;
                    if (!previewMode) {
                        runOnUiThreadSafely(() -> ToastUtil.info(mContext, "解码异常，已自动切换备用内核"));
                    }
                    stopParse();
                    initParseLoadFound();
                    if(mVideoView!=null) mVideoView.release();
                    playUrl(webPlayUrl, webHeaderMap);
                    return true;
                }
            }
            LOG.i("echo-autoRetry current url failed after player switch, try next line");
            return tryNextLineIfEnabled();
        }
        return tryNextLineIfEnabled();
    }

    boolean tryNextLineIfEnabled() {
        restoreAutoSwitchedPlayer();
        if (allowAutoSwitchLine && Hawk.get(HawkConfig.AUTO_SWITCH_LINE, true)) return tryNextLine();
        LOG.i("echo-autoRetry line switching disabled");
        autoRetryCount = 0;
        allowSwitchPlayer = true;
        hasAutoSwitchedPlayer = false;
        triedLineFlags.clear();
        return false;
    }

    boolean tryNextLine() {
        if (mVodInfo == null || mVodInfo.seriesMap == null || mVodInfo.seriesMap.isEmpty()) {
            autoRetryCount = 0;
            triedLineFlags.clear();
            return false;
        }
        // 将当前线路标记为已尝试
        String currentFlag = mVodInfo.playFlag;
        int currentIndex = Math.max(mVodInfo.playIndex, 0);
        VodInfo.VodSeries currentSeries = getCurrentSeries(currentFlag, currentIndex);
        if (!TextUtils.isEmpty(currentFlag)) {
            triedLineFlags.add(currentFlag);
        }
        List<String> lineFlags = getLineFlagsInDisplayOrder();
        int currentLineIndex = findLineFlagIndex(lineFlags, currentFlag);
        int startLineIndex = currentLineIndex >= 0 ? currentLineIndex + 1 : 0;
        // 查找下一条未尝试过的线路
        String nextFlag = null;
        int nextIndex = 0;
        int lineCount = lineFlags.size();
        // 从当前线路下一条开始回绕遍历全部线路，确保不会漏掉排在前面的可用线路
        for (int offset = 1; offset <= lineCount; offset++) {
            String flag = lineFlags.get((startLineIndex - 1 + offset + lineCount) % lineCount);
            List<VodInfo.VodSeries> seriesList = VodPlayData.getSeriesList(mVodInfo, flag);
            if (!triedLineFlags.contains(flag) && seriesList != null && !seriesList.isEmpty()) {
                nextFlag = flag;
                nextIndex = findSameEpisodeIndex(currentSeries, seriesList, currentIndex);
                break;
            }
        }
        if (nextFlag == null) {
            // 所有线路都已尝试过
            LOG.i("echo-autoRetry all lines exhausted");
            triedLineFlags.clear();
            autoRetryCount = 0;
            return false;
        }
        final String flagToSwitch = nextFlag;
        final String preProgressKey = progressKey;
        final long savedProgress = TextUtils.isEmpty(preProgressKey) ? 0 : getSavedProgress(preProgressKey);
        final long preProgress = Math.max(savedProgress, mVideoView == null ? 0 : mVideoView.getCurrentPosition());
        LOG.i("echo-autoRetry switch line: " + mVodInfo.playFlag + " -> " + flagToSwitch);
        // 显示切换线路提示
        runOnUiThreadSafely(new Runnable() {
            @Override
            public void run() {
                ToastUtil.info(mContext, "自动切换线路: " + flagToSwitch);
            }
        });
        // 切换到新线路
        mVodInfo.playFlag = flagToSwitch;
        mVodInfo.playIndex = nextIndex;
        autoRetryCount = 0;
        allowSwitchPlayer = true;
        hasAutoSwitchedPlayer = false;
        inheritProgressKey = preProgressKey;
        inheritProgress = preProgress;
        play(false);
        return true;
    }

    private List<String> getLineFlagsInDisplayOrder() {
        List<String> lineFlags = new java.util.ArrayList<>();
        if (mVodInfo == null || mVodInfo.seriesMap == null) {
            return lineFlags;
        }
        if (mVodInfo.seriesFlags != null) {
            for (VodInfo.VodSeriesFlag flag : mVodInfo.seriesFlags) {
                if (flag != null && !TextUtils.isEmpty(flag.name) && mVodInfo.seriesMap.containsKey(flag.name) && !lineFlags.contains(flag.name)) {
                    lineFlags.add(flag.name);
                }
            }
        }
        for (String flag : mVodInfo.seriesMap.keySet()) {
            if (!TextUtils.isEmpty(flag) && !lineFlags.contains(flag)) {
                lineFlags.add(flag);
            }
        }
        return lineFlags;
    }

    private int findLineFlagIndex(List<String> lineFlags, String currentFlag) {
        if (lineFlags == null || TextUtils.isEmpty(currentFlag)) {
            return -1;
        }
        for (int i = 0; i < lineFlags.size(); i++) {
            if (currentFlag.equals(lineFlags.get(i))) {
                return i;
            }
        }
        return -1;
    }

    private VodInfo.VodSeries getCurrentSeries(String flag, int index) {
        return VodPlayData.getSeries(mVodInfo, flag, index);
    }

    private int findSameEpisodeIndex(VodInfo.VodSeries currentSeries, List<VodInfo.VodSeries> targetList, int fallbackIndex) {
        if (targetList == null || targetList.isEmpty()) {
            return 0;
        }
        if (currentSeries != null && !TextUtils.isEmpty(currentSeries.name)) {
            String currentName = normalizeEpisodeName(currentSeries.name);
            for (int i = 0; i < targetList.size(); i++) {
                VodInfo.VodSeries targetSeries = targetList.get(i);
                if (targetSeries != null && currentName.equals(normalizeEpisodeName(targetSeries.name))) {
                    return i;
                }
            }
            int currentEpisode = extractEpisodeNumber(currentSeries.name);
            if (currentEpisode >= 0) {
                for (int i = 0; i < targetList.size(); i++) {
                    VodInfo.VodSeries targetSeries = targetList.get(i);
                    if (targetSeries != null && extractEpisodeNumber(targetSeries.name) == currentEpisode) {
                        return i;
                    }
                }
            }
        }
        return Math.max(0, Math.min(fallbackIndex, targetList.size() - 1));
    }

    private String normalizeEpisodeName(String name) {
        if (name == null) {
            return "";
        }
        return name.toLowerCase(Locale.ROOT)
                .replaceAll("\\s+", "")
                .replaceAll("[\\[\\]【】()（）]", "")
                .replace("第", "")
                .replace("集", "")
                .replace("话", "")
                .replace("期", "");
    }

    private int extractEpisodeNumber(String name) {
        if (name == null) {
            return -1;
        }
        Matcher episodeMatcher = Pattern.compile("(?:第)?(\\d+)(?:集|话|期|$)").matcher(name);
        if (episodeMatcher.find()) {
            try {
                return Integer.parseInt(episodeMatcher.group(1));
            } catch (NumberFormatException ignored) {
            }
        }
        Matcher matcher = Pattern.compile("\\d+").matcher(name);
        if (matcher.find()) {
            try {
                return Integer.parseInt(matcher.group());
            } catch (NumberFormatException ignored) {
            }
        }
        return -1;
    }

    void autoRetryFromLoadFoundVideoUrls() {
        String videoUrl = loadFoundVideoUrls.poll();
        if (TextUtils.isEmpty(videoUrl)) return;
        HashMap<String,String> header = loadFoundVideoUrlsHeader.get(videoUrl);
        playUrl(videoUrl, header);
    }

    void initParseLoadFound() {
        mWebViewSniffSessionId.incrementAndGet();
        loadFoundCount.set(0);
        loadedUrls.clear();
        loadFoundVideoUrls.clear();
        loadFoundVideoUrlsHeader.clear();
    }

    public void setPlayTitle(boolean show)
    {
        if(show){
            String playTitleInfo= "";
            if(mVodInfo!=null){
                VodInfo.VodSeries titleSeries = getCurrentSeries(mVodInfo.playFlag, mVodInfo.playIndex);
                playTitleInfo = mVodInfo.name + (titleSeries == null || TextUtils.isEmpty(titleSeries.name) ? "" : " " + titleSeries.name);
            }
            mController.setTitle(playTitleInfo);
        }else {
            mController.setTitle("");
        }
    }

    public void play(boolean reset) {
        if(mVodInfo==null)return;
        com.orhanobut.hawk.Hawk.put(com.github.tvbox.osc.util.HawkConfig.PLAYER_IS_LIVE, false);
        exitingPreview = false;
        mUserPaused = false;
        VodInfo.VodSeries vs = getCurrentSeries(mVodInfo.playFlag, mVodInfo.playIndex);
        if (vs == null || !VodPlayData.isValidPlayUrl(vs.url)) {
            ToastUtil.error(requireContext(), "当前集不可播放");
            return;
        }
        // 选集边界（兼容倒序列表）：第一集隐藏"上一集"、最后一集隐藏"下一集"
        java.util.List<VodInfo.VodSeries> seriesList = VodPlayData.getSeriesList(mVodInfo);
        int seriesSize = seriesList == null ? 0 : seriesList.size();
        int prevIdx = prevEpisodeIndex();
        int nextIdx = nextEpisodeIndex();
        mController.updateEpisodeButtons(
                seriesSize > 0 && prevIdx >= 0 && prevIdx < seriesSize,
                seriesSize > 0 && nextIdx >= 0 && nextIdx < seriesSize);
        EventBus.getDefault().post(new RefreshEvent(RefreshEvent.TYPE_REFRESH, mVodInfo));
        setTip("正在获取播放信息", true, false);
        // 标题：片名 + 集名（集名已含片名时去冗余）+ 集数 X/Y
        String epName = vs.name == null ? "" : vs.name.trim();
        String playTitleInfo;
        if (!epName.isEmpty() && epName.contains(mVodInfo.name)) {
            playTitleInfo = epName;
        } else {
            playTitleInfo = mVodInfo.name + (epName.isEmpty() ? "" : " " + epName);
        }
        if (seriesSize > 0) {
            playTitleInfo += "  " + logicalEpisodeNumber(seriesSize) + "/" + seriesSize;
        }
        mController.setTitle(playTitleInfo);

        stopParse();
        playbackStarted = false;
        playTimeoutBasePosition = 0;
        lastHistoryProgressPersistMs = 0L;
        lastHistoryPersistedPos = -1L;
        webPlayUrl = null;
        webHeaderMap = null;
        initParseLoadFound();
        allowSwitchPlayer=true;
        hasAutoSwitchedPlayer=false;
        mController.stopOther();
        resetDanmuState();
        if(mVideoView!=null) mVideoView.release();
        String legacySubtKey = mVodInfo.sourceKey + "-" + mVodInfo.id + "-" + mVodInfo.playFlag + "-" + mVodInfo.playIndex + "-" + vs.name + "-subt";
        String legacyProgKey = mVodInfo.sourceKey + mVodInfo.id + mVodInfo.playFlag + mVodInfo.playIndex + vs.name;
        subtitleCacheKey = buildStableEpisodeKey(vs, "-subt");
        progressKey = buildStableEpisodeKey(vs, "-prog");
        if (!reset && CacheManager.getCache(MD5.string2MD5(progressKey)) == null) {
            Object legacyPos = CacheManager.getCache(MD5.string2MD5(legacyProgKey));
            if (legacyPos instanceof Long && ((Long) legacyPos) > 0L) {
                CacheManager.save(MD5.string2MD5(progressKey), legacyPos);
            }
        }
        if (!reset && CacheManager.getCache(MD5.string2MD5(subtitleCacheKey)) == null) {
            Object legacySub = CacheManager.getCache(MD5.string2MD5(legacySubtKey));
            if (legacySub instanceof String && !TextUtils.isEmpty((String) legacySub)) {
                CacheManager.save(MD5.string2MD5(subtitleCacheKey), legacySub);
            }
        }
        startResolvePlayUrlTimeout();
        //重新播放清除现有进度
        if (reset) {
            CacheManager.delete(MD5.string2MD5(progressKey), 0);
            CacheManager.delete(MD5.string2MD5(subtitleCacheKey), 0);
        }else{
            inheritProgressIfNeeded();
            try{
                int playerType = mVodPlayerCfg.getInt("pl");
                if(playerType==1 || playerType==2){
                    mController.mSubtitleView.setVisibility(View.VISIBLE);
                }else {
                    mController.mSubtitleView.setVisibility(View.GONE);
                }
            }catch (JSONException e) {
                e.printStackTrace();
            }
        }

        if(Jianpian.isJpUrl(vs.url)){//荐片地址特殊判断
            String jp_url= vs.url;
            mController.showParse(false);
            if(vs.url.startsWith("tvbox-xg:")){
                playUrl(Jianpian.JPUrlDec(jp_url.substring(9)), null);
            }else {
                playUrl(Jianpian.JPUrlDec(jp_url), null);
            }
            return;
        }
        if (Thunder.play(vs.url, new Thunder.ThunderCallback() {
            @Override
            public void status(int code, String info) {
                if (code < 0) {
                    setTip(info, false, true);
                } else {
                    setTip(info, true, false);
                }
            }

            @Override
            public void list(Map<Integer, String> urlMap) {
            }

            @Override
            public void play(String url) {
                playUrl(url, null);
            }
        })) {
            mController.showParse(false);
            return;
        }
        sourceViewModel.getPlay(sourceKey, mVodInfo.playFlag, progressKey, vs.url, subtitleCacheKey);
    }

    private void inheritProgressIfNeeded() {
        try {
            if (TextUtils.isEmpty(inheritProgressKey) || TextUtils.isEmpty(progressKey)) return;
            if (TextUtils.equals(inheritProgressKey, progressKey)) return;
            if (inheritProgress <= 0) return;
            Object targetCache = CacheManager.getCache(MD5.string2MD5(progressKey));
            if (targetCache == null) {
                CacheManager.save(MD5.string2MD5(progressKey), inheritProgress);
            }
        } finally {
            inheritProgressKey = null;
            inheritProgress = 0;
        }
    }

    private String playSubtitle;
    private String subtitleCacheKey;
    private String getSeriesTrackKey() {
        return com.github.tvbox.osc.util.PlaybackPrefsHelper.buildSeriesTrackKey(
                sourceKey, mVodInfo != null ? mVodInfo.id : null, progressKey);
    }

    private String progressKey;
    private String inheritProgressKey;
    private long inheritProgress;
    private String parseFlag;
    private String webUrl;
    private String webUserAgent;
    private HashMap<String, String > webHeaderMap;
    private String webPlayUrl;
    private String m3u8ProxyUrl;
    private String m3u8SourceUrl;

    private void initParse(String flag, boolean useParse, String playUrl, final String url) {
        parseFlag = flag;
        webUrl = url;
        ParseBean parseBean = null;
        mController.showParse(useParse);
        if (useParse) {
            // 按当前平台过滤：真实出流测试没平台/用户没启用的解析器一律不显示、不使用
            java.util.List<ParseBean> usable = ApiConfig.get().getParseBeanListForFlag(flag);
            mController.updateParseListForFlag(flag);
            ParseBean def = ApiConfig.get().getDefaultParse();
            if (def != null && usable.contains(def)) {
                parseBean = def;
            } else if (!usable.isEmpty()) {
                parseBean = usable.get(0);
            }
            if (parseBean == null) {
                errorWithRetry("无可用解析器", false);
                return;
            }
        } else {
            if (playUrl.startsWith("json:")) {
                parseBean = new ParseBean();
                parseBean.setType(1);
                parseBean.setUrl(playUrl.substring(5));
            } else if (playUrl.startsWith("parse:")) {
                String parseRedirect = playUrl.substring(6);
                for (ParseBean pb : ApiConfig.get().getParseBeanList()) {
                    if (pb.getName().equals(parseRedirect)) {
                        parseBean = pb;
                        break;
                    }
                }
            }
            if (parseBean == null) {
                parseBean = new ParseBean();
                parseBean.setType(0);
                parseBean.setUrl(playUrl);
            }
        }
        doParse(parseBean);
    }

    JSONObject jsonParse(String input, String json) throws JSONException {
        JSONObject jsonPlayData = new JSONObject(json);
        JSONObject playData = jsonPlayData.optJSONObject("data");
        if (playData == null) {
            playData = jsonPlayData;
        }
        String url = playData.optString("url", jsonPlayData.optString("url", ""));
        if (url.startsWith("//")) {
            url = "http:" + url;
        }
        boolean parse = false;
        if (url.startsWith("video://")) {
            url = url.substring(8);
            parse = true;
        }
        url = DefaultConfig.checkReplaceProxy(url);
        if (!url.startsWith("http") && !url.startsWith("data:application")) {
            return null;
        }
        parse = parse || playData.optInt("parse", jsonPlayData.optInt("parse", 0)) == 1;
        JSONObject headers = new JSONObject();
        HashMap<String, String> headerMap = getHeaders(jsonPlayData);
        HashMap<String, String> dataHeaderMap = getHeaders(playData);
        if (headerMap != null) putHeaders(headers, headerMap);
        if (dataHeaderMap != null) putHeaders(headers, dataHeaderMap);
        String ua = playData.optString("user-agent", jsonPlayData.optString("user-agent", ""));
        if (ua.trim().length() > 0) {
            headers.put("User-Agent", " " + ua);
        }
        String referer = playData.optString("referer", jsonPlayData.optString("referer", ""));
        if (referer.trim().length() > 0) {
            headers.put("Referer", " " + referer);
        }
        JSONObject taskResult = new JSONObject();
        taskResult.put("header", headers);
        taskResult.put("url", url);
        taskResult.put("parse", parse ? 1 : 0);
        String jxFrom = playData.optString("jxFrom", jsonPlayData.optString("jxFrom", ""));
        if (!TextUtils.isEmpty(jxFrom)) {
            taskResult.put("jxFrom", jxFrom);
        }
        return taskResult;
    }

    private HashMap<String, String> getHeaders(JSONObject object) {
        if (object == null) return null;
        HashMap<String, String> headers = new HashMap<>();
        appendHeaders(headers, object.opt("header"));
        appendHeaders(headers, object.opt("headers"));
        return headers.isEmpty() ? null : headers;
    }

    private void appendHeaders(HashMap<String, String> headers, Object rawHeaders) {
        if (rawHeaders == null || rawHeaders == JSONObject.NULL) return;
        try {
            JSONObject json = null;
            if (rawHeaders instanceof JSONObject) {
                json = (JSONObject) rawHeaders;
            } else if (rawHeaders instanceof String) {
                String text = ((String) rawHeaders).trim();
                if (!TextUtils.isEmpty(text)) {
                    json = new JSONObject(text);
                }
            }
            if (json == null) return;
            Iterator<String> keys = json.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                if (!TextUtils.isEmpty(key)) {
                    headers.put(key, json.optString(key, ""));
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private void putHeaders(JSONObject target, HashMap<String, String> headers) throws JSONException {
        if (target == null || headers == null) return;
        for (String key : headers.keySet()) {
            target.put(key, headers.get(key));
        }
    }

    private String getHeaderValue(HashMap<String, String> headers, String name) {
        if (headers == null || name == null) return null;
        for (String key : headers.keySet()) {
            if (name.equalsIgnoreCase(key)) {
                return headers.get(key);
            }
        }
        return null;
    }

    void startResolvePlayUrlTimeout() {
        cancelPlayTimeout();
        mHandler.sendEmptyMessageDelayed(MSG_RESOLVE_PLAY_URL_TIMEOUT, getResolvePlayUrlTimeoutMs());
    }

    private long getResolvePlayUrlTimeoutMs() {
        if (sourceBean == null) return RESOLVE_PLAY_URL_TIMEOUT_MS;
        return Math.max(RESOLVE_PLAY_URL_TIMEOUT_MS, (sourceBean.getPlayTimeoutSeconds() + 1L) * 1000L);
    }

    void startSwitchLinePlayTimeout() {
        if (!allowAutoSwitchLine) {
            cancelPlayTimeout();
            return;
        }
        cancelPlayTimeout();
        LOG.i("echo-switchLinePlay start timeout");
        mHandler.sendEmptyMessageDelayed(MSG_SWITCH_LINE_PLAY_TIMEOUT, SWITCH_LINE_PLAY_TIMEOUT_MS);
    }

    void cancelSwitchLinePlayTimeout() {
        cancelPlayTimeout();
    }

    void cancelPlayTimeout() {
        mHandler.removeMessages(MSG_RESOLVE_PLAY_URL_TIMEOUT);
        mHandler.removeMessages(MSG_SWITCH_LINE_PLAY_TIMEOUT);
    }

    public void setAutoSwitchLineEnabled(boolean enabled) {
        allowAutoSwitchLine = enabled;
        if (!enabled) {
            cancelPlayTimeout();
            triedLineFlags.clear();
        }
    }

    public void setPreviewMode(boolean previewMode) {
        boolean enteringFullscreen = this.previewMode && !previewMode;
        this.previewMode = previewMode;
        if (mController != null) {
            mController.setPreviewMode(previewMode);
        }
        if (enteringFullscreen && getContext() != null) {
            ensureAudioFocusHelper().requestFocus();
        }
    }

    /**
     * 详情预览宿主一律用 SurfaceView，避免用户设置里的 TextureView 在小窗↔全屏时黑屏。
     */
    private void applyPreviewRenderFactory() {
        if (mVideoView == null || !(getActivity() instanceof DetailActivity)) {
            return;
        }
        mVideoView.setRenderViewFactory(SurfaceRenderViewFactory.create());
    }

    /**
     * 小窗/全屏切换后，等容器完成布局再重建并重绑 Surface。
     * 用两次 post：第一次等 LayoutParams 生效，第二次再换 render，避免旧尺寸 Surface 被复用。
     */
    public void rebindPreviewSurface() {
        if (mVideoView == null) {
            return;
        }
        applyPreviewRenderFactory();
        if (mVideoView.getMediaPlayer() == null) {
            return;
        }
        mVideoView.post(new Runnable() {
            @Override
            public void run() {
                if (mVideoView == null || mVideoView.getMediaPlayer() == null) {
                    return;
                }
                mVideoView.post(new Runnable() {
                    @Override
                    public void run() {
                        if (mVideoView == null || mVideoView.getMediaPlayer() == null) {
                            return;
                        }
                        mVideoView.rebindDisplay();
                    }
                });
            }
        });
    }

    public void pauseForHidden() {
        cancelPlayTimeout();
        stopParse();
        playbackStarted = false;
        if (mVideoView != null) {
            mVideoView.pause();
            mVideoView.release();
        }
        mController.stopOther();
        resetDanmuState();
        webPlayUrl = null;
        webHeaderMap = null;
        initParseLoadFound();
    }

    void markPlaybackStarted() {
        playbackStarted = true;
        cancelPlayTimeout();
        if (previewMode) {
            EventBus.getDefault().post(new RefreshEvent(RefreshEvent.TYPE_PREVIEW_RESUME));
        }
    }

    static boolean isStateErrorOrInactive(int state) {
        return state == VideoView.STATE_ERROR
                || state == VideoView.STATE_IDLE
                || state == VideoView.STATE_PLAYBACK_COMPLETED;
    }

    boolean isPlaybackStarted() {
        if (mVideoView == null) return playbackStarted;
        int state = mVideoView.getCurrentPlayState();
        if (isStateErrorOrInactive(state)) return false;
        if (playbackStarted) return true;
        return isStartedPlayState(state) || hasPlaybackProgress(mVideoView.getCurrentPosition()) || mVideoView.isPlaying();
    }

    /**
     * 供 DetailActivity 判断预览是否处于有效播放状态。
     * 播完、出错、被释放或从未起播时返回 false——此时直接进全屏只会黑屏，
     * 调用方应先重新起播（jumpToPlay）再进全屏。
     * 注意：isPlaybackStarted() 在播放完成后 playbackStarted 标志不会复位，
     * 且 hasPlaybackProgress() 可能因 getCurrentPosition() 残留旧进度而误判，
     * 因此这里必须显式排除 STATE_PLAYBACK_COMPLETED / STATE_ERROR / STATE_IDLE，
     * 只有处于 PREPARED / BUFFERED / PLAYING / PAUSED 等活跃状态才返回 true。
     */
    public boolean isPreviewPlaybackActive() {
        // 播放器视图不存在，必然没有活跃播放
        if (mVideoView == null) return false;
        // 获取当前播放状态（STATE_PLAYBACK_COMPLETED=5 等，见 VideoView 常量定义）
        int state = mVideoView.getCurrentPlayState();
        // 已播完：画面已黑，必须重新起播
        if (state == VideoView.STATE_PLAYBACK_COMPLETED) return false;
        // 出错或空闲：同样没有可继续的画面
        if (state == VideoView.STATE_ERROR || state == VideoView.STATE_IDLE) return false;
        // 其余情况沿用原有判断（含 playbackStarted 标志与进度兜底）
        return isPlaybackStarted();
    }

    boolean isStartedPlayState(int state) {
        return state == VideoView.STATE_PREPARED || state == VideoView.STATE_BUFFERED || state == VideoView.STATE_PLAYING;
    }

    boolean hasPlaybackProgress(long progress) {
        return progress > Math.max(playTimeoutBasePosition, 0) + 1000;
    }

    private void showPlaybackError(String msg) {
        cancelPlayTimeout();
        if (mController != null) {
            hideTipOnUiThread();
            mController.showErrorPanel(msg);
        } else {
            setTip(msg, false, true);
        }
    }

    void handleResolvePlayUrlTimeout() {
        LOG.i("echo-resolvePlayUrl timeout, try next line");
        if (sourceViewModel != null) sourceViewModel.cancelPlayRequest();
        stopParse();
        if (!tryNextLineIfEnabled()) {
            showPlaybackError("获取播放地址超时");
        }
    }

    void handleResolvePlayUrlFailed(String err) {
        LOG.i("echo-resolvePlayUrl failed, try next line: " + err);
        if (sourceViewModel != null) sourceViewModel.cancelPlayRequest();
        stopParse();
        if (tryNextLineIfEnabled()) return;
        showPlaybackError(err);
    }

    void handleSwitchLinePlayTimeout() {
        int state = mVideoView == null ? -1 : mVideoView.getCurrentPlayState();
        LOG.i("echo-switchLinePlay timeout state: " + state + ", started: " + playbackStarted);
        if (isPlaybackStarted()) {
            cancelPlayTimeout();
            hideTipOnUiThread();
            return;
        }
        LOG.i("echo-switchLinePlay timeout, try next line");
        stopParse();
        if (hasAutoSwitchedPlayer) {
            if (!tryNextLineIfEnabled()) {
                showPlaybackError("播放超时");
            }
            return;
        }
        if (!autoRetry()) {
            showPlaybackError("播放超时");
        }
    }

    private final AtomicInteger mWebViewSniffSessionId = new AtomicInteger(0);

    void stopParse() {
        mHandler.removeMessages(MSG_PARSE_TIMEOUT);
        stopLoadWebView(false);
        OkGo.getInstance().cancelTag("play");
        OkGo.getInstance().cancelTag("json_jx");
        OkGo.getInstance().cancelTag("m3u8-1");
        OkGo.getInstance().cancelTag("m3u8-2");
        if (mController != null) {
            mController.cancelM3u8Requests();
        }
        // G03: 使旧解析回调失效并取消底层 OkHttp 请求
        mParseSessionId++;
        if (mCurrentParseCall != null) {
            try {
                mCurrentParseCall.cancel();
            } catch (Throwable ignored) {
            }
            mCurrentParseCall = null;
        }
        if (parseThreadPool != null) {
            try {
                parseThreadPool.shutdownNow();
                parseThreadPool = null;
            } catch (Throwable th) {
                th.printStackTrace();
            }
        }
    }

    ExecutorService parseThreadPool;

    private void doParse(ParseBean pb) {
        stopParse();
        initParseLoadFound();
        if (pb.getType() == 4) {
            parseMix(pb,true);
        }
        else if (pb.getType() == 0) {
            // 官方源：type-0 解析器在 App 内 WebView 无法出流（手机 UA / WASM），统一走服务器
            if (isVipParseScenario()) {
                doServerParse(pb.getName(), parseFlag, webUrl);
                return;
            }
            setTip("正在嗅探播放地址", true, false);
            mHandler.removeMessages(MSG_PARSE_TIMEOUT);
            mHandler.sendEmptyMessageDelayed(MSG_PARSE_TIMEOUT, 90 * 1000);
            if(pb.getExt()!=null){
                // 解析ext
                try {
                    HashMap<String, String> reqHeaders = new HashMap<>();
                    JSONObject jsonObject = new JSONObject(pb.getExt());
                    HashMap<String, String> headerMap = getHeaders(jsonObject);
                    if (headerMap != null) {
                        for (String key : headerMap.keySet()) {
                            if (key.equalsIgnoreCase("user-agent")) {
                                webUserAgent = headerMap.get(key).trim();
                            } else {
                                reqHeaders.put(key, headerMap.get(key));
                            }
                        }
                        if(reqHeaders.size()>0)webHeaderMap = reqHeaders;
                    }
                } catch (Throwable e) {
                    e.printStackTrace();
                }
            }
            loadWebView(pb.getUrl() + webUrl);

        } else if (pb.getType() == 1) { // json 解析
            // 官方源：Ponyo解析 就是服务器多解析器入口，带上当前平台 + 用户启用的解析器列表
            if (isVipParseScenario()) {
                doServerParse(null, parseFlag, webUrl);
                return;
            }
            setTip("正在解析播放地址", true, false);
            // 解析ext
            HttpHeaders reqHeaders = new HttpHeaders();
            try {
                JSONObject jsonObject = new JSONObject(pb.getExt());
                HashMap<String, String> headerMap = getHeaders(jsonObject);
                if (headerMap != null) {
                    for (String key : headerMap.keySet()) {
                        reqHeaders.put(key, headerMap.get(key));
                    }
                }
            } catch (Throwable e) {
                e.printStackTrace();
            }
            final int jxSessionId = mParseSessionId;
            OkGo.<String>get(pb.getUrl() + mController.encodeUrl(webUrl))
                    .tag("json_jx")
                    .headers(reqHeaders)
                    .execute(new AbsCallback<String>() {
                        @Override
                        public String convertResponse(okhttp3.Response response) throws Throwable {
                            if (response.body() != null) {
                                return response.body().string();
                            } else {
                                throw new IllegalStateException("网络请求错误");
                            }
                        }

                        @Override
                        public void onSuccess(Response<String> response) {
                            if (jxSessionId != mParseSessionId) return;
                            String json = response.body();
                            try {
                                JSONObject rs = jsonParse(webUrl, json);
                                HashMap<String, String> headers = getHeaders(rs);
                                if (rs.optInt("parse", 0) == 1) {
                                    webHeaderMap = headers;
                                    if (headers != null) {
                                        webUserAgent = getHeaderValue(headers, "user-agent");
                                        if (webUserAgent != null) webUserAgent = webUserAgent.trim();
                                    }
                                    loadWebView(DefaultConfig.checkReplaceProxy(rs.getString("url")));
                                } else {
                                    playUrl(rs.getString("url"), headers);
                                }
                            } catch (Throwable e) {
                                e.printStackTrace();
                                errorWithRetry("解析错误", false);
//                                setTip("解析错误", false, true);
                            }
                        }

                        @Override
                        public void onError(Response<String> response) {
                            super.onError(response);
                            if (jxSessionId != mParseSessionId) return;
                            errorWithRetry("解析错误", false);
//                            setTip("解析错误", false, true);
                        }
                    });
        } else if (pb.getType() == 2) { // json 扩展
            setTip("正在解析播放地址", true, false);
            final int extSessionId = mParseSessionId;
            parseThreadPool = Executors.newSingleThreadExecutor();
            LinkedHashMap<String, String> jxs = new LinkedHashMap<>();
            for (ParseBean p : ApiConfig.get().getParseBeanList()) {
                if (p.getType() == 1) {
                    jxs.put(p.getName(), p.mixUrl());
                }
            }
            parseThreadPool.execute(new Runnable() {
                @Override
                public void run() {
                    JSONObject rs = ApiConfig.get().jsonExt(pb.getUrl(), jxs, webUrl);
                    if (extSessionId != mParseSessionId) return;
                    if (rs == null || !rs.has("url") || rs.optString("url").isEmpty()) {
                        runOnUiThreadSafely(() -> errorWithRetry("解析错误", false));
                    } else {
                        HashMap<String, String> headers = getHeaders(rs);
                        if (rs.has("jxFrom")) {
                            runOnUiThreadSafely(new Runnable() {
                                @Override
                                public void run() {
                                    ToastUtil.info(mContext, "解析来自:" + rs.optString("jxFrom"));
                                }
                            });
                        }
                        boolean parseWV = rs.optInt("parse", 0) == 1;
                        if (parseWV) {
                            String wvUrl = DefaultConfig.checkReplaceProxy(rs.optString("url", ""));
                            loadUrl(wvUrl);
                        } else {
                            playUrl(rs.optString("url", ""), headers);
                        }
                    }
                }
            });
        } else if (pb.getType() == 3) { // json 聚合
             parseMix(pb,false);
        }
    }

    /** 当前是否官方源解析场景（平台在 vipParseFlags 里，flag 做别名归一化比较）。 */
    private boolean isVipParseScenario() {
        if (parseFlag == null || parseFlag.isEmpty()) return false;
        String norm = ParseBean.normFlag(parseFlag);
        if (norm.isEmpty()) return false;
        for (String f : ApiConfig.get().getVipParseFlags()) {
            if (norm.equals(ParseBean.normFlag(f))) return true;
        }
        return false;
    }

    /**
     * 官方源统一走服务器解析（Ponyo解析 type-1）：
     * name=指定只跑某个解析器（null=全部启用且当前平台可用的）；parsers=用户启用的解析器名；
     * flag=平台，服务器按真实出流测试结果过滤无用解析器。
     */
    /**
     * 从片名提取语言标记（四平台多语言版本统一）。
     * 腾讯: "小猪佩奇 第12季[普通话版]" -> "普通话"
     * 爱奇艺: "小猪佩奇 第12季 英文版" -> "英文"
     * B站: "蜡笔小新 第二季（中文）" -> "普通话"（中文=普通话桶）
     * 优酷/芒果: 标题通常不带语言标记 -> null（服务端按无语言处理，行为不变）
     * 普通内容: 无关键词 -> null
     */
    private String extractLangTag(String name) {
        if (name == null || name.isEmpty()) return null;
        // 关键词按长度降序排列，保证"普通话"优先于"国语"等短词误匹配
        String[][] langKeywords = {
                {"普通话", "普通话"}, {"国语", "国语"}, {"中文", "普通话"}, {"粤语", "粤语"},
                {"英文", "英文"}, {"英语", "英文"}, {"原声", "原声"}, {"原版", "原声"},
                {"日语", "日语"}, {"台配", "台配"}, {"中配", "普通话"},
        };
        for (String[] pair : langKeywords) {
            if (name.contains(pair[0])) return pair[1];
        }
        return null;
    }

    /**
     * 语言标记提取（片名优先 + 集名兜底）。
     * 场景：B站电影"超级马力欧银河大电影"片名不带语言词，但集名是"原版/中文版"——
     * 语言版本信息只在集名里。片名扫不到时再扫当前集名：
     *   片名"小猪佩奇 第12季[普通话版]" -> "普通话"（片名命中，集名不再参与）
     *   片名"超级马力欧银河大电影" + 集名"中文版" -> "普通话"（集名兜底命中）
     *   片名"超级马力欧银河大电影" + 集名"原版" -> "原声"（集名兜底命中）
     *   普通内容片名/集名都无关键词 -> null（服务端按无语言处理，行为不变）
     */
    private String extractLangTag(String title, String episodeName) {
        // 1) 片名优先：腾讯"[普通话版]"/爱奇艺" 英文版"后缀在片名上
        String tag = extractLangTag(title);
        if (tag != null) return tag;
        // 2) 集名兜底：B站电影"原版/中文版"、多语言剧集分集命名场景
        return extractLangTag(episodeName);
    }

    /**
     * G04: 显式定位 Ponyo 服务器入口，避免多个 type=1 解析器时按顺序误选。
     */
    private ParseBean findPonyoServerParse() {
        for (ParseBean p : ApiConfig.get().getParseBeanList()) {
            if (p.getType() == 1 && "Ponyo解析".equals(p.getName())) {
                return p;
            }
        }
        // 兜底：第一个 type=1
        for (ParseBean p : ApiConfig.get().getParseBeanList()) {
            if (p.getType() == 1) {
                return p;
            }
        }
        return null;
    }

    private void doServerParse(String nameParam, String flag, String vipUrl) {
        ParseBean ponyo = findPonyoServerParse();
        if (ponyo == null) {
            errorWithRetry("无可用解析器", false);
            return;
        }
        setTip("正在解析播放地址", true, false);
        StringBuilder sb = new StringBuilder(ponyo.getUrl()).append(mController.encodeUrl(vipUrl));
        if (nameParam != null && !nameParam.isEmpty()) {
            sb.append("&name=").append(mController.encodeUrl(nameParam));
        }
        // ===== 无损云直连：把片名 + 集名 + 集序号带给服务器 =====
        // 服务端优先按"片名+集数"搜采集站直出 m3u8（parse:0 直接播放），
        // miss 时自动回退旧 Playwright 路径。旧服务端不认识这些参数会直接忽略，双向兼容。
        // mVodInfo 在 initParse 之前必然已赋值（detail 回调才有播放动作），仍做判空防护
        if (mVodInfo != null && !TextUtils.isEmpty(mVodInfo.name)) {
            // 片名：服务端按"精确>前缀>包含"排序采集站候选
            sb.append("&title=").append(mController.encodeUrl(mVodInfo.name));
            // 当前集：getCurrentSeries 拿 vs.name（如"第01集"/"中文版"），服务端归一化提取数字
            // 提前到 lang 之前：集名是语言标记的兜底来源（B站电影"原版/中文版"）
            VodInfo.VodSeries curSeries = getCurrentSeries(mVodInfo.playFlag, mVodInfo.playIndex);
            // ===== 语言标记（四平台多语言版本统一支持）=====
            // 腾讯"[普通话版]"/爱奇艺" 英文版"后缀在服务端 norm_title 也会自动识别，
            // 这里显式传 lang 是双保险 + 覆盖芒果 detail.language 场景（标题不带后缀）。
            // 提取规则：片名优先（普通话/国语/粤语/英文/原声/日语/台配），
            // 片名无语言词时扫当前集名（B站电影集名"中文版"->普通话/"原版"->原声）。
            // 服务端拿到 lang=普通话 后：命中采集站"HD中字"（原声中字）资源时
            // jxFrom 会带"~原声中字"标注，Toast 提示用户当前流非中文配音。
            String langTag = extractLangTag(mVodInfo.name,
                    curSeries == null ? null : curSeries.name);
            if (langTag != null) {
                sb.append("&lang=").append(mController.encodeUrl(langTag));
            }
            if (curSeries != null && !TextUtils.isEmpty(curSeries.name)) {
                sb.append("&ep=").append(mController.encodeUrl(curSeries.name));
            }
            // 集序号（从 1 开始）：集名无数字时（如"高清"/"正片"）的兜底匹配依据
            // 电影单集场景 playIndex=0 -> epIndex=1，服务端对单集条目直接取第一条
            List<VodInfo.VodSeries> epList = VodPlayData.getSeriesList(mVodInfo);
            sb.append("&ep_index=").append(logicalEpisodeNumber(epList == null ? 0 : epList.size()));
        }
        String parsers = ApiConfig.get().getEnabledParserNamesForFlag(flag);
        if (!parsers.isEmpty()) {
            sb.append("&parsers=").append(mController.encodeUrl(parsers));
        }
        if (flag != null && !flag.isEmpty()) {
            sb.append("&flag=").append(mController.encodeUrl(flag));
        }
        HttpHeaders reqHeaders = new HttpHeaders();
        try {
            JSONObject jsonObject = new JSONObject(ponyo.getExt());
            HashMap<String, String> headerMap = getHeaders(jsonObject);
            if (headerMap != null) {
                for (String key : headerMap.keySet()) {
                    reqHeaders.put(key, headerMap.get(key));
                }
            }
        } catch (Throwable e) {
            e.printStackTrace();
        }
        final String reqUrl = sb.toString();
        // 用 OkHttp 自定义 45s 超时（OkGo 全局只有 10s，优酷出流 >10s 会超时）
        okhttp3.OkHttpClient okClient = com.github.catvod.net.OkHttp.client(45000);
        okhttp3.Headers.Builder hb = new okhttp3.Headers.Builder();
        try {
            JSONObject jsonObject = new JSONObject(ponyo.getExt());
            HashMap<String, String> headerMap = getHeaders(jsonObject);
            if (headerMap != null) {
                for (String key : headerMap.keySet()) {
                    if (key != null && headerMap.get(key) != null) hb.add(key, headerMap.get(key));
                }
            }
        } catch (Throwable e) {
            e.printStackTrace();
        }
        okhttp3.Request okRequest = new okhttp3.Request.Builder().url(reqUrl).headers(hb.build()).build();
        // G03: 保存 Call 引用并绑定会话编号，切集/退出时可取消、可丢弃旧响应
        final int parseSessionId = ++mParseSessionId;
        mCurrentParseCall = okClient.newCall(okRequest);
        mCurrentParseCall.enqueue(new okhttp3.Callback() {
            @Override
            public void onFailure(okhttp3.Call call, java.io.IOException e) {
                mHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        // G03: 旧会话的失败不再触发当前集的重试/换线
                        if (parseSessionId != mParseSessionId) return;
                        errorWithRetry("解析错误", false);
                    }
                });
            }

            @Override
            public void onResponse(okhttp3.Call call, okhttp3.Response response) throws java.io.IOException {
                final String json;
                try (okhttp3.Response res = response) {
                    json = res.body() != null ? res.body().string() : "";
                }
                mHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        // G03: 旧会话的响应直接丢弃，防止覆盖新集
                        if (parseSessionId != mParseSessionId) return;
                        try {
                            JSONObject rs = jsonParse(vipUrl, json);
                            if (rs == null) {
                                errorWithRetry("解析错误", false);
                                return;
                            }
                            HashMap<String, String> headers = getHeaders(rs);
                            if (rs.optInt("parse", 0) == 1) {
                                webHeaderMap = headers;
                                if (headers != null) {
                                    webUserAgent = getHeaderValue(headers, "user-agent");
                                    if (webUserAgent != null) webUserAgent = webUserAgent.trim();
                                }
                                loadWebView(DefaultConfig.checkReplaceProxy(rs.getString("url")));
                            } else {
                                if (rs.has("url") && !rs.optString("url").isEmpty()) {
                                    // jxFrom 透传：服务端 direct:lzm3u8~原声中字 等标注在此路径
                                    // （Ponyo解析 type-1，B站官方线路）也要 Toast 提示用户。
                                    // 此处已在 mHandler.post 的 UI 线程内，无需再切线程。
                                    if (rs.has("jxFrom")) {
                                        ToastUtil.info(mContext, "解析来自:" + rs.optString("jxFrom"));
                                    }
                                    playUrl(rs.getString("url"), headers);
                                } else {
                                    errorWithRetry("解析错误", false);
                                }
                            }
                        } catch (Throwable e) {
                            e.printStackTrace();
                            errorWithRetry("解析错误", false);
                        }
                    }
                });
            }
        });
    }

    private void parseMix(ParseBean pb,boolean isSuper)
    {
        setTip("正在解析播放地址", true, false);
        parseThreadPool = Executors.newSingleThreadExecutor();
        LinkedHashMap<String, HashMap<String, String>> jxs = new LinkedHashMap<>();
        LinkedHashMap<String, String> json_jxs = new LinkedHashMap<>();
        String extendName = "";
        for (ParseBean p : ApiConfig.get().getParseBeanList()) {
            HashMap<String, String> data = new HashMap<String, String>();
            data.put("url", p.getUrl());
            if (p.getUrl().equals(pb.getUrl())) {
                extendName = p.getName();
            }
            data.put("type", p.getType() + "");
            data.put("ext", p.getExt());
            jxs.put(p.getName(), data);

            if (p.getType() == 1) {
                json_jxs.put(p.getName(), p.mixUrl());
            }
        }
        String finalExtendName = extendName;
        final int mixSessionId = mParseSessionId;
        final ExecutorService localPool = parseThreadPool;
        localPool.execute(new Runnable() {
            @Override
            public void run() {
                if (mixSessionId != mParseSessionId) return;
                if(isSuper){
                    // 优先 json 解析器（更可靠），失败或无 json 再回退 web iframe
                    setTip("超级解析中", true, false);
                    if (!json_jxs.isEmpty()) {
                        JSONObject res = SuperParse.doJsonJx(json_jxs, webUrl);
                        if (mixSessionId != mParseSessionId) return;
                        if (res != null && res.has("url") && !res.optString("url").isEmpty()) {
                            rsJsonJX(res, true);
                        } else {
                            runSuperWeb(jxs, parseFlag, webUrl, mixSessionId);
                        }
                    } else {
                        runSuperWeb(jxs, parseFlag, webUrl, mixSessionId);
                    }
                }else {
                    JSONObject rs = ApiConfig.get().jsonExtMix(parseFlag + "111", pb.getUrl(), finalExtendName, jxs, webUrl);
                    if (mixSessionId != mParseSessionId) return;
                    if (rs == null || !rs.has("url") || rs.optString("url").isEmpty()) {
                        runOnUiThreadSafely(() -> errorWithRetry("解析错误", false));
                    } else {
                        if (rs.has("parse") && rs.optInt("parse", 0) == 1) {
                            if (rs.has("ua")) {
                                webUserAgent = rs.optString("ua").trim();
                            }
                            runOnUiThreadSafely(new Runnable() {
                                @Override
                                public void run() {
                                    String mixParseUrl = DefaultConfig.checkReplaceProxy(rs.optString("url", ""));
                                    stopParse();
                                    setTip("正在嗅探播放地址", true, false);
                                    mHandler.removeMessages(MSG_PARSE_TIMEOUT);
                                    mHandler.sendEmptyMessageDelayed(MSG_PARSE_TIMEOUT, 90 * 1000);
                                    loadWebView(mixParseUrl);
                                }
                            });
                        } else {
                            rsJsonJX(rs,false);
                        }
                    }
                }
            }
        });
    }

    /** 超级解析的 web 兜底：并行 iframe 加载所有 web 解析器。 */
    private void runSuperWeb(LinkedHashMap<String, HashMap<String, String>> jxs, String parseFlag, String webUrl, int sessionId) {
        JSONObject rs = SuperParse.parse(jxs, parseFlag + "123", webUrl);
        if (sessionId != mParseSessionId) return;
        if (rs == null || !rs.has("url") || rs.optString("url").isEmpty()) {
            runOnUiThreadSafely(() -> errorWithRetry("解析错误", false));
            return;
        }
        if (rs.has("parse") && rs.optInt("parse", 0) == 1) {
            if (rs.has("ua")) {
                webUserAgent = rs.optString("ua").trim();
            }
            runOnUiThreadSafely(new Runnable() {
                @Override
                public void run() {
                    String mixParseUrl = DefaultConfig.checkReplaceProxy(rs.optString("url", ""));
                    stopParse();
                    mHandler.removeMessages(MSG_PARSE_TIMEOUT);
                    mHandler.sendEmptyMessageDelayed(MSG_PARSE_TIMEOUT, 90 * 1000);
                    loadWebView(mixParseUrl);
                }
            });
        } else {
            rsJsonJX(rs, false);
        }
    }

    private void rsJsonJX(JSONObject rs,boolean isSuper){
        if(isSuper){
            if(rs==null || !rs.has("url"))return;
            stopLoadWebView(false);
        }
        HashMap<String, String> headers = getHeaders(rs);
        if (rs.has("jxFrom")) {
            runOnUiThreadSafely(new Runnable() {
                @Override
                public void run() {
                    ToastUtil.info(mContext, "解析来自:" + rs.optString("jxFrom"));
                }
            });
        }
        playUrl(rs.optString("url", ""), headers);
    }
    public MyVideoView getPlayer() {
        return mVideoView;
    }

    // webview
    private XWalkView mXwalkWebView;
    private WebView mSysWebView;
    private final Map<String, Boolean> loadedUrls = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentLinkedQueue<String> loadFoundVideoUrls = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final java.util.concurrent.ConcurrentHashMap<String, HashMap<String, String>> loadFoundVideoUrlsHeader = new java.util.concurrent.ConcurrentHashMap<>();
    private final AtomicInteger loadFoundCount = new AtomicInteger(0);

    void loadWebView(String url) {
        if (mSysWebView == null && mXwalkWebView == null) {
            boolean useSystemWebView = Hawk.get(HawkConfig.PARSE_WEBVIEW, true);
            if (!useSystemWebView) {
                XWalkUtils.tryUseXWalk(mContext, new XWalkUtils.XWalkState() {
                    @Override
                    public void success() {
                        initWebView(false);
                        loadUrl(url);
                    }

                    @Override
                    public void fail() {
                        ToastUtil.info(mContext, "XWalkView不兼容，已替换为系统自带WebView");
                        initWebView(true);
                        loadUrl(url);
                    }

                    @Override
                    public void ignore() {
                        ToastUtil.info(mContext, "XWalkView运行组件未下载，已替换为系统自带WebView");
                        initWebView(true);
                        loadUrl(url);
                    }
                });
            } else {
                initWebView(true);
                loadUrl(url);
            }
        } else {
            loadUrl(url);
        }
    }

    void initWebView(boolean useSystemWebView) {
        if (useSystemWebView) {
            mSysWebView = new MyWebView(mContext);
            configWebViewSys(mSysWebView);
        } else {
            mXwalkWebView = new MyXWalkView(mContext);
            configWebViewX5(mXwalkWebView);
        }
    }

    void loadUrl(String url) {
        runOnUiThreadSafely(new Runnable() {
            @Override
            public void run() {
                if (mXwalkWebView != null) {
                    mXwalkWebView.stopLoading();
                    if(webUserAgent != null) {
                        mXwalkWebView.getSettings().setUserAgentString(webUserAgent);
                    }
                    //mXwalkWebView.clearCache(true);
                    if(webHeaderMap != null){
                        mXwalkWebView.loadUrl(url,webHeaderMap);
                    }else {
                        mXwalkWebView.loadUrl(url);
                    }
                }
                if (mSysWebView != null) {
                    mSysWebView.stopLoading();
                    if(webUserAgent != null) {
                        mSysWebView.getSettings().setUserAgentString(webUserAgent);
                    }
                    //mSysWebView.clearCache(true);
                    if(webHeaderMap != null){
                        mSysWebView.loadUrl(url,webHeaderMap);
                    }else {
                        mSysWebView.loadUrl(url);
                    }
                }
            }
        });
    }

    public static boolean shouldDispatchSniffedUrl(int sniffGen, int currentGen, boolean isAdded) {
        return isAdded && sniffGen == currentGen;
    }

    void stopLoadWebViewKeepSession() {
        stopLoadWebViewInternal(false, false);
    }

    void stopLoadWebView(boolean destroy) {
        stopLoadWebViewInternal(destroy, true);
    }

    private void stopLoadWebViewInternal(boolean destroy, boolean invalidateSession) {
        if (invalidateSession) {
            mWebViewSniffSessionId.incrementAndGet();
        }
        if (!destroy && (mActivity == null || !isAdded())) return;
        new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                if (mXwalkWebView != null) {
                    mXwalkWebView.stopLoading();
                    mXwalkWebView.loadUrl("about:blank");
                    if (destroy) {
                        android.view.ViewParent parent = mXwalkWebView.getParent();
                        if (parent instanceof android.view.ViewGroup) {
                            ((android.view.ViewGroup) parent).removeView(mXwalkWebView);
                        }
                        mXwalkWebView.clearCache(true);
                        mXwalkWebView.removeAllViews();
                        mXwalkWebView.onDestroy();
                        mXwalkWebView = null;
                    }
                }
                if (mSysWebView != null) {
                    mSysWebView.stopLoading();
                    mSysWebView.onPause();
                    mSysWebView.loadUrl("about:blank");
                    if (destroy) {
                        android.view.ViewParent parent = mSysWebView.getParent();
                        if (parent instanceof android.view.ViewGroup) {
                            ((android.view.ViewGroup) parent).removeView(mSysWebView);
                        }
                        mSysWebView.clearCache(true);
                        mSysWebView.removeAllViews();
                        mSysWebView.destroy();
                        mSysWebView = null;
                    }
                }
            }
        });
    }

    boolean checkVideoFormat(String url) {
        try{
            if (url.contains("url=http") || url.contains(".html")) {
                return false;
            }
            if (sourceBean != null && sourceBean.getType() == 3) {
                Spider sp = ApiConfig.get().getCSP(sourceBean);
                if (sp != null && sp.manualVideoCheck()){
                    return sp.isVideoFormat(url);
                }
            }
            return VideoParseRuler.checkIsVideoForParse(webUrl, url);
        }catch (Exception e){
            return false;
        }
    }

    class MyWebView extends WebView {
        public MyWebView(@NonNull Context context) {
            super(context);
        }

        @Override
        public void setOverScrollMode(int mode) {
            super.setOverScrollMode(mode);
            if (mContext instanceof Activity)
                AutoSize.autoConvertDensityOfCustomAdapt((Activity) mContext, PlayFragment.this);
        }

        @Override
        public boolean dispatchKeyEvent(KeyEvent event) {
            return false;
        }
    }

    class MyXWalkView extends XWalkView {
        public MyXWalkView(Context context) {
            super(context);
        }

        @Override
        public void setOverScrollMode(int mode) {
            super.setOverScrollMode(mode);
            if (mContext instanceof Activity)
                AutoSize.autoConvertDensityOfCustomAdapt((Activity) mContext, PlayFragment.this);
        }

        @Override
        public boolean dispatchKeyEvent(KeyEvent event) {
            return false;
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void configWebViewSys(WebView webView) {
        if (webView == null) {
            return;
        }
        ViewGroup.LayoutParams layoutParams = Hawk.get(HawkConfig.DEBUG_OPEN, false)
                ? new ViewGroup.LayoutParams(800, 400) :
                new ViewGroup.LayoutParams(1, 1);
        webView.setFocusable(false);
        webView.setFocusableInTouchMode(false);
        webView.clearFocus();
        webView.setOverScrollMode(View.OVER_SCROLL_ALWAYS);
        if(!isAdded())return;
        requireActivity().addContentView(webView, layoutParams);
        /* 添加webView配置 */
        final WebSettings settings = webView.getSettings();
        settings.setNeedInitialFocus(false);
        settings.setAllowContentAccess(false);
        settings.setAllowFileAccess(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setDatabaseEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setJavaScriptEnabled(true);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1) {
            settings.setMediaPlaybackRequiresUserGesture(false);
        }
        if (Hawk.get(HawkConfig.DEBUG_OPEN, false)) {
            settings.setBlockNetworkImage(false);
        } else {
            settings.setBlockNetworkImage(true);
        }
        settings.setUseWideViewPort(true);
        settings.setDomStorageEnabled(true);
        settings.setJavaScriptCanOpenWindowsAutomatically(true);
        settings.setSupportMultipleWindows(false);
        settings.setLoadWithOverviewMode(true);
        settings.setBuiltInZoomControls(true);
        settings.setSupportZoom(false);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        }
//        settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        /* 添加webView配置 */
        //设置编码
        settings.setDefaultTextEncodingName("utf-8");
        settings.setUserAgentString(webView.getSettings().getUserAgentString());
//         settings.setUserAgentString(ANDROID_UA);

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage consoleMessage) {
                return false;
            }

            @Override
            public boolean onJsAlert(WebView view, String url, String message, JsResult result) {
                result.cancel();
                return true;
            }

            @Override
            public boolean onJsConfirm(WebView view, String url, String message, JsResult result) {
                result.cancel();
                return true;
            }

            @Override
            public boolean onJsPrompt(WebView view, String url, String message, String defaultValue, JsPromptResult result) {
                result.cancel();
                return true;
            }
        });
        SysWebClient mSysWebClient = new SysWebClient();
        webView.setWebViewClient(mSysWebClient);
        webView.setBackgroundColor(Color.BLACK);
    }

    private class SysWebClient extends WebViewClient {

        @SuppressLint("WebViewClientOnReceivedSslError")
        @Override
        public void onReceivedSslError(WebView webView, SslErrorHandler sslErrorHandler, SslError sslError) {
            if (Hawk.get(HawkConfig.DEBUG_OPEN, false)) {
                sslErrorHandler.proceed();
            } else {
                sslErrorHandler.cancel();
            }
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            return false;
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, String url) {
            return false;
        }

        @Override
        public void onPageStarted(WebView view, String url, Bitmap favicon) {
            super.onPageStarted( view,  url, favicon);
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            super.onPageFinished(view, url);
            LOG.i("echo-onPageFinished url:" + url);
            if(!url.equals("about:blank")){
                mController.evaluateScript(sourceBean,url,view,null);
            }
        }

        WebResourceResponse checkIsVideo(String url, HashMap<String, String> headers) {
            if (url.endsWith("/favicon.ico")) {
                if (url.startsWith("http://127.0.0.1")) {
                    return new WebResourceResponse("image/x-icon", "UTF-8", null);
                }
                return null;
            }

            boolean isFilter = VideoParseRuler.isFilter(webUrl, url);
            if (isFilter) {
                LOG.i( "shouldInterceptLoadRequest filter:" + url);
                return null;
            }

            boolean ad;
            if (!loadedUrls.containsKey(url)) {
                ad = AdBlocker.isAd(url);
                loadedUrls.put(url, ad);
            } else {
                ad = Boolean.TRUE.equals(loadedUrls.get(url));
            }

            final int sniffGen = mWebViewSniffSessionId.get();
            if (!ad) {
                if (checkVideoFormat(url)) {
                    if (sniffGen != mWebViewSniffSessionId.get()) {
                        return AdBlocker.createEmptyResource();
                    }
                    loadFoundVideoUrls.add(url);
                    loadFoundVideoUrlsHeader.put(url, headers);
                    LOG.i("echo-loadFoundVideoUrl:" + url );
                    if (loadFoundCount.incrementAndGet() == 1) {
                        stopLoadWebViewKeepSession();
                        SuperParse.stopJsonJx();
                        final String foundUrl = loadFoundVideoUrls.poll();
                        if (!TextUtils.isEmpty(foundUrl)) {
                            mHandler.removeMessages(MSG_PARSE_TIMEOUT);
                            String cookie = CookieManager.getInstance().getCookie(foundUrl);
                            if (!TextUtils.isEmpty(cookie)) headers.put("Cookie", " " + cookie);
                            final HashMap<String, String> foundHeaders = new HashMap<>(headers);
                            mHandler.post(() -> {
                                if (!shouldDispatchSniffedUrl(sniffGen, mWebViewSniffSessionId.get(), isAdded())) return;
                                playUrl(foundUrl, foundHeaders);
                            });
                        }
                    }
                }
            }

            return ad || loadFoundCount.get() > 0 ?
                    AdBlocker.createEmptyResource() :
                    null;
        }

        @Nullable
        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, String url) {
//            WebResourceResponse response = checkIsVideo(url, new HashMap<>());
            return null;
        }

        @Nullable
        @Override
        @TargetApi(Build.VERSION_CODES.LOLLIPOP)
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            String url = request.getUrl().toString();
            LOG.i("echo-shouldInterceptRequest url:" + url);
            HashMap<String, String> webHeaders = new HashMap<>();
            Map<String, String> hds = request.getRequestHeaders();
            if (hds != null && hds.keySet().size() > 0) {
                for (String k : hds.keySet()) {
                    if (k.equalsIgnoreCase("user-agent")
                            || k.equalsIgnoreCase("referer")
                            || k.equalsIgnoreCase("origin")) {
                        webHeaders.put(k," " + hds.get(k));
                    }
                }
            }
            return checkIsVideo(url, webHeaders);
        }

        @Override
        public void onLoadResource(WebView webView, String url) {
            super.onLoadResource(webView, url);
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void configWebViewX5(XWalkView webView) {
        if (webView == null) {
            return;
        }
        ViewGroup.LayoutParams layoutParams = Hawk.get(HawkConfig.DEBUG_OPEN, false)
                ? new ViewGroup.LayoutParams(800, 400) :
                new ViewGroup.LayoutParams(1, 1);
        webView.setFocusable(false);
        webView.setFocusableInTouchMode(false);
        webView.clearFocus();
        webView.setOverScrollMode(View.OVER_SCROLL_ALWAYS);
        if(!isAdded())return;
        requireActivity().addContentView(webView, layoutParams);
        /* 添加webView配置 */
        final XWalkSettings settings = webView.getSettings();
        settings.setAllowContentAccess(false);
        settings.setAllowFileAccess(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setDatabaseEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setJavaScriptEnabled(true);

        if (Hawk.get(HawkConfig.DEBUG_OPEN, false)) {
            settings.setBlockNetworkImage(false);
        } else {
            settings.setBlockNetworkImage(true);
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1) {
            settings.setMediaPlaybackRequiresUserGesture(false);
        }
        settings.setUseWideViewPort(true);
        settings.setDomStorageEnabled(true);
        settings.setJavaScriptCanOpenWindowsAutomatically(true);
        settings.setSupportMultipleWindows(false);
        settings.setLoadWithOverviewMode(true);
        settings.setBuiltInZoomControls(true);
        settings.setSupportZoom(false);
//        settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        // settings.setUserAgentString(ANDROID_UA);

        webView.setBackgroundColor(Color.BLACK);
        webView.setUIClient(new XWalkUIClient(webView) {
            @Override
            public boolean onConsoleMessage(XWalkView view, String message, int lineNumber, String sourceId, ConsoleMessageType messageType) {
                return false;
            }

            @Override
            public boolean onJsAlert(XWalkView view, String url, String message, XWalkJavascriptResult result) {
                return true;
            }

            @Override
            public boolean onJsConfirm(XWalkView view, String url, String message, XWalkJavascriptResult result) {
                return true;
            }

            @Override
            public boolean onJsPrompt(XWalkView view, String url, String message, String defaultValue, XWalkJavascriptResult result) {
                return true;
            }
        });
        XWalkWebClient mX5WebClient = new XWalkWebClient(webView);
        webView.setResourceClient(mX5WebClient);
    }

    private class XWalkWebClient extends XWalkResourceClient {
        public XWalkWebClient(XWalkView view) {
            super(view);
        }

        @Override
        public void onDocumentLoadedInFrame(XWalkView view, long frameId) {
            super.onDocumentLoadedInFrame(view, frameId);
        }

        @Override
        public void onLoadStarted(XWalkView view, String url) {
            super.onLoadStarted(view, url);
        }

        @Override
        public void onLoadFinished(XWalkView view, String url) {
            super.onLoadFinished(view, url);
            LOG.i("echo-onLoadFinished url:" + url);
            if(!url.equals("about:blank")){
                mController.evaluateScript(sourceBean,url,null,view);
            }
        }

        @Override
        public void onProgressChanged(XWalkView view, int progressInPercent) {
            super.onProgressChanged(view, progressInPercent);
        }

        @Override
        public XWalkWebResourceResponse shouldInterceptLoadRequest(XWalkView view, XWalkWebResourceRequest request) {
            String url = request.getUrl().toString();
            LOG.i("echo-shouldInterceptLoadRequest url:" + url);
            // suppress favicon requests as we don't display them anywhere
            if (url.endsWith("/favicon.ico")) {
                if (url.startsWith("http://127.0.0.1")) {
                    return createXWalkWebResourceResponse("image/x-icon", "UTF-8", null);
                }
                return null;
            }

            boolean isFilter = VideoParseRuler.isFilter(webUrl, url);
            if (isFilter) {
                LOG.i( "shouldInterceptLoadRequest filter:" + url);
                return null;
            }

            boolean ad;
            if (!loadedUrls.containsKey(url)) {
                ad = AdBlocker.isAd(url);
                loadedUrls.put(url, ad);
            } else {
                ad = Boolean.TRUE.equals(loadedUrls.get(url));
            }
            final int sniffGen = mWebViewSniffSessionId.get();
            if (!ad ) {
                if (checkVideoFormat(url)) {
                    if (sniffGen != mWebViewSniffSessionId.get()) {
                        return createXWalkWebResourceResponse("text/plain", "utf-8", new ByteArrayInputStream("".getBytes()));
                    }
                    HashMap<String, String> webHeaders = new HashMap<>();
                    Map<String, String> hds = request.getRequestHeaders();
                    if (hds != null && hds.keySet().size() > 0) {
                        for (String k : hds.keySet()) {
                            if (k.equalsIgnoreCase("user-agent")
                                    || k.equalsIgnoreCase("referer")
                                    || k.equalsIgnoreCase("origin")) {
                                webHeaders.put(k," " + hds.get(k));
                            }
                        }
                    }
                    loadFoundVideoUrls.add(url);
                    loadFoundVideoUrlsHeader.put(url, webHeaders);
                    LOG.i("echo-loadFoundVideoUrl:" + url );
                    if (loadFoundCount.incrementAndGet() == 1) {
                        stopLoadWebViewKeepSession();
                        SuperParse.stopJsonJx();
                        mHandler.removeMessages(MSG_PARSE_TIMEOUT);
                        url = loadFoundVideoUrls.poll();
                        if (!TextUtils.isEmpty(url)) {
                            String cookie = CookieManager.getInstance().getCookie(url);
                            if(!TextUtils.isEmpty(cookie))webHeaders.put("Cookie", " " + cookie);//携带cookie
                            final String foundUrl = url;
                            mHandler.post(() -> {
                                if (!shouldDispatchSniffedUrl(sniffGen, mWebViewSniffSessionId.get(), isAdded())) return;
                                playUrl(foundUrl, webHeaders);
                            });
                        }
                    }
                }
            }
            return ad || loadFoundCount.get() > 0 ?
                    createXWalkWebResourceResponse("text/plain", "utf-8", new ByteArrayInputStream("".getBytes())) :
                    null;
        }

        @Override
        public boolean shouldOverrideUrlLoading(XWalkView view, String s) {
            return false;
        }

        @Override
        public void onReceivedSslError(XWalkView view, ValueCallback<Boolean> callback, SslError error) {
            boolean allowInvalidSsl = Hawk.get(HawkConfig.DEBUG_OPEN, false);
            callback.onReceiveValue(allowInvalidSsl);
        }
    }

}
