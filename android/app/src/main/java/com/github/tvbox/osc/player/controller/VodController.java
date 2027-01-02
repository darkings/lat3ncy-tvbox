package com.github.tvbox.osc.player.controller;

import android.app.Activity;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Handler;
import android.os.Message;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.DiffUtil;

import com.chad.library.adapter.base.BaseQuickAdapter;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.base.App;
import com.github.tvbox.osc.bean.IJKCode;
import com.github.tvbox.osc.bean.ParseBean;
import com.github.tvbox.osc.bean.SourceBean;
import com.github.tvbox.osc.server.ControlManager;
import com.github.tvbox.osc.server.RemoteServer;
import com.github.tvbox.osc.subtitle.widget.SimpleSubtitleView;
import com.github.tvbox.osc.ui.adapter.ParseAdapter;
import com.github.tvbox.osc.ui.adapter.SelectDialogAdapter;
import com.github.tvbox.osc.ui.dialog.SelectDialog;
import com.github.tvbox.osc.util.FastClickCheckUtil;
import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.util.LOG;
import com.github.tvbox.osc.util.M3u8;
import com.github.tvbox.osc.util.PlayerHelper;
import com.github.tvbox.osc.util.ScreenUtils;
import com.github.tvbox.osc.util.SubtitleHelper;
import com.github.tvbox.osc.util.VideoParseRuler;
import com.github.tvbox.osc.util.thunder.Jianpian;
import com.github.tvbox.osc.util.thunder.Thunder;
import com.lzy.okgo.OkGo;
import com.lzy.okgo.callback.AbsCallback;
import com.lzy.okgo.model.HttpHeaders;
import com.lzy.okgo.model.Response;
import com.orhanobut.hawk.Hawk;
import com.owen.tvrecyclerview.widget.TvRecyclerView;
import com.owen.tvrecyclerview.widget.V7LinearLayoutManager;

import org.jetbrains.annotations.NotNull;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.xwalk.core.XWalkView;

import java.io.UnsupportedEncodingException;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLEncoder;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

import java.util.Date;
import java.util.Map;

import xyz.doikki.videoplayer.player.VideoView;
import com.github.tvbox.osc.util.ToastUtil;

import static xyz.doikki.videoplayer.util.PlayerUtils.stringForTime;
import static xyz.doikki.videoplayer.util.PlayerUtils.seconds2Time;
import static xyz.doikki.videoplayer.util.PlayerUtils.safeTimeMs;

public class VodController extends BaseController {
    private static final float PORTRAIT_EPISODE_SWIPE_DP = 80f;
    private static final long PORTRAIT_EPISODE_TITLE_SHOW_MS = 3000L;
    private boolean portraitEpisodeSwipeTriggered;
    private final Runnable portraitEpisodeTitleRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isBottomVisible()) mTopRoot1.setVisibility(GONE);
        }
    };

    private View mSeekStartTipView;
    private boolean hasShownStartTip = false;
    private boolean isWaitingActualPlay = false;
    private int initialPlayPosition = -1;
    private long dpadLeftDownTime = 0;
    private boolean isLongPressSeekHandled = false;

    private final Runnable hideTipRunnable = new Runnable() {
        @Override
        public void run() {
            if (mSeekStartTipView != null && mSeekStartTipView.getVisibility() == View.VISIBLE) {
                mSeekStartTipView.animate()
                        .alpha(0f)
                        .setDuration(400)
                        .withEndAction(new Runnable() {
                            @Override
                            public void run() {
                                if (mSeekStartTipView != null) {
                                    mSeekStartTipView.setVisibility(View.GONE);
                                }
                            }
                        })
                        .start();
            }
        }
    };

    public void resetStartTipState() {
        hasShownStartTip = false;
        isWaitingActualPlay = false;
        initialPlayPosition = -1;
        isLongPressSeekHandled = false;
        if (mSeekStartTipView != null) {
            mSeekStartTipView.removeCallbacks(hideTipRunnable);
            mSeekStartTipView.setVisibility(View.GONE);
        }
    }

    /**
     * 起播时根据历史进度准备"返回片头"提示。
     * 仅当存在有效的历史进度（savedPositionMs 明显越过片头）且当前为全屏播放（非预览小窗）时才开启判定；
     * 预览模式下直接复位，确保左上角小窗绝不出现回片头提示。
     *
     * @param savedPositionMs 起播前的历史进度（毫秒）；<=5000 视为片头内，不提示
     */
    public void prepareStartTipIfResumed(long savedPositionMs) {
        // 先复位旧状态，避免上一集/上一源残留
        resetStartTipState();
        // 非全屏（预览小窗）不运行回片头逻辑
        if (previewMode) {
            return;
        }
        // 只有历史进度超过片头阈值才进入"等待实际起播"状态
        if (savedPositionMs > 5000) {
            isWaitingActualPlay = true;
            initialPlayPosition = (int) savedPositionMs;
        }
    }

    private void triggerShowStartTip() {
        // 预览模式（非全屏）下被触发：停止等待并复位，避免小窗里空转判定
        if (previewMode) {
            isWaitingActualPlay = false;
            return;
        }
        if (hasShownStartTip || mSeekStartTipView == null) return;
        hasShownStartTip = true;
        isWaitingActualPlay = false;

        mSeekStartTipView.removeCallbacks(hideTipRunnable);
        mSeekStartTipView.setAlpha(0f);
        mSeekStartTipView.setVisibility(View.VISIBLE);
        mSeekStartTipView.animate()
                .alpha(1.0f)
                .setDuration(350)
                .start();

        // 提示停留更久(7s)，方便用户在电视上读完并操作
        mSeekStartTipView.postDelayed(hideTipRunnable, 7000);
    }

    /**
     * "回片头提示"当前是否正在显示。
     * 显示期间长按左键=从片头播放；提示消失后长按左键=连续快退。
     */
    private boolean isSeekStartTipShowing() {
        return mSeekStartTipView != null && mSeekStartTipView.getVisibility() == View.VISIBLE;
    }

    public void seekToBeginning() {
        if (mControlWrapper != null && isInPlaybackState()) {
            if (mSeekStartTipView != null) {
                mSeekStartTipView.removeCallbacks(hideTipRunnable);
                mSeekStartTipView.setVisibility(View.GONE);
            }
            simSlideStart = false;
            simSeekPosition = 0;
            simSlideOffset = 0;
            mControlWrapper.seekTo(0);
            if (!mControlWrapper.isPlaying()) {
                mControlWrapper.start();
            }
            updateSeekUI(safeTimeMs(mControlWrapper.getCurrentPosition()), 0, safeTimeMs(mControlWrapper.getDuration()));
            ToastUtil.info(getContext(), "已回到视频开头");
        }
    }

    public VodController(@NonNull @NotNull Context context) {
        super(context);
        mHandlerCallback = new HandlerCallback() {
            @Override
            public void callback(Message msg) {
                switch (msg.what) {
                    case 1000: { // seek 刷新
                        mProgressRoot.setVisibility(VISIBLE);
                        break;
                    }
                    case 1001: { // seek 关闭
                        mProgressRoot.setVisibility(GONE);
                        break;
                    }
                    case 1002: { // 显示底部菜单
                        updateDanmuSearchUiBtn();
                        mBottomRoot.setVisibility(VISIBLE);
                        mTopRoot1.setVisibility(VISIBLE);
                        updateTechnicalInfoVisibility(mPlayLoadNetSpeedRightTop.getText().toString(), mVideoSize.getVisibility() == VISIBLE);
                        mPlayTitle.setVisibility(GONE);
                        boolean isPortrait = getResources().getConfiguration().orientation == Configuration.ORIENTATION_PORTRAIT;
                        backBtn.setVisibility(ScreenUtils.isTv(context) || isPortrait ? INVISIBLE : VISIBLE);
                        showLockView();
                        updateSubtitleSafeArea();
                        break;
                    }
                    case 1003: { // 隐藏底部菜单
                        mBottomRoot.setVisibility(GONE);
                        mTopRoot1.setVisibility(GONE);
                        hideSecondaryMenu();
                        updateTechnicalInfoVisibility(mPlayLoadNetSpeedRightTop.getText().toString(), mVideoSize.getVisibility() == VISIBLE);
                        backBtn.setVisibility(INVISIBLE);
                        updateSubtitleSafeArea();
                        mHandler.removeCallbacks(lockRunnable);
                        if (mLockView != null) {
                            mLockView.setVisibility(INVISIBLE);
                        }
                        break;
                    }
                    case 1004: { // 设置速度
                        if (isInPlaybackState()) {
                            try {
                                float speed = (float) mPlayerConfig.getDouble("sp");
                                mControlWrapper.setSpeed(speed);
                            } catch (JSONException e) {
                                e.printStackTrace();
                            }
                        } else
                            mHandler.sendEmptyMessageDelayed(1004, 100);
                        break;
                    }
                }
            }
        };
    }

    @Override
    public boolean onDown(MotionEvent e) {
        portraitEpisodeSwipeTriggered = false;
        return super.onDown(e);
    }

    @Override
    public boolean onScroll(MotionEvent e1, MotionEvent e2, float distanceX, float distanceY) {
        if (isPortraitEpisodeSwipe(e1, e2)) {
            if (!portraitEpisodeSwipeTriggered && Math.abs(e2.getY() - e1.getY()) >= portraitEpisodeSwipeThreshold()) {
                portraitEpisodeSwipeTriggered = true;
                if (listener != null) {
                    if (e2.getY() < e1.getY()) listener.playNext(false);
                    else listener.playPre();
                    showPortraitEpisodeTitle();
                }
            }
            return true;
        }
        return super.onScroll(e1, e2, distanceX, distanceY);
    }

    private boolean isPortraitEpisodeSwipe(MotionEvent e1, MotionEvent e2) {
        if (e1 == null || e2 == null || !canHandleGesture(e1)) return false;
        if (getResources().getConfiguration().orientation != Configuration.ORIENTATION_PORTRAIT) return false;
        return Math.abs(e2.getY() - e1.getY()) > Math.abs(e2.getX() - e1.getX());
    }

    private float portraitEpisodeSwipeThreshold() {
        return getResources().getDisplayMetrics().density * PORTRAIT_EPISODE_SWIPE_DP;
    }

    private void showPortraitEpisodeTitle() {
        if (isBottomVisible()) return;
        mHandler.removeCallbacks(portraitEpisodeTitleRunnable);
        mTopRoot1.setVisibility(VISIBLE);
        mHandler.postDelayed(portraitEpisodeTitleRunnable, PORTRAIT_EPISODE_TITLE_SHOW_MS);
    }

    SeekBar mSeekBar;
    TextView mCurrentTime;
    TextView mTotalTime;
    boolean mIsDragging;
    private boolean mSeekBarKeyTracking;
    LinearLayout mProgressRoot;
    TextView mProgressText;
    ImageView mProgressIcon;
    ImageView mLockView;
    LinearLayout mBottomRoot;
    LinearLayout mPlayBtnGroup;
    LinearLayout mTopRoot1;
    LinearLayout mTopRoot2;
    LinearLayout mParseRoot;
    TvRecyclerView mGridParseView;
    TextView mPlayTitle;
    TextView mPlayTitle1;
    TextView mPlayLabel;
    TextView mPlayLoadNetSpeedRightTop;
    TextView mNextBtn;
    TextView mPreBtn;
    TextView mPlayerScaleBtn;
    public TextView mPlayerSpeedBtn;
    TextView mPlayerBtn;
    TextView mPlayerIJKBtn;
    TextView mPlayerRetry;
    TextView mPlayrefresh;
    public TextView mPlayerTimeStartEndText;
    public TextView mPlayerTimeStartBtn;
    public TextView mPlayerTimeSkipBtn;
    public TextView mPlayerTimeResetBtn;
    TextView mPlayPauseTime;
    TextView mPlayLoadNetSpeed;
    TextView mTvLoadStage;
    TextView mVideoSize;
    View mErrorPanel;
    TextView mErrorText;
    TextView mErrorRetryBtn;
    TextView mErrorSwitchLineBtn;
    TextView mErrorBackBtn;
    public SimpleSubtitleView mSubtitleView;
    TextView mZimuBtn;
    TextView mAudioTrackBtn;
    TextView mDanmuSettingBtn;
    TextView mDanmuSearchUiBtn;
    public TextView mLandscapePortraitBtn;
    private View backBtn;//返回键
    private boolean isClickBackBtn;
    TextView seekTime; //右上角进度时间显示
    TextView mScreenDisplay; //增加屏显开关
    LinearLayout tv_screen_display; //增加屏显布局
    TextView mCastBtn;
    TextView mMoreBtn;
    View mSecondaryMenu;
    private boolean secondaryMenuExpanded;
    private boolean moreButtonConfirmPressed;
    private boolean errorActionsVisible;
    TextView net_play_speed;
    private int subtitleBaseBottomMargin;
    private boolean hasDanmu = false;
    private boolean showParse;

    LockRunnable lockRunnable = new LockRunnable();
    private boolean isLock = false;
    private boolean previewMode = false;
    // 是否有上一集/下一集（用于选集按钮动态显示）
    private boolean episodeHasPre = true;
    private boolean episodeHasNext = true;
    Handler myHandle;
    Runnable myRunnable;
    int myHandleSeconds = 10000;//闲置多少毫秒秒关闭底栏  默认6秒

    int videoPlayState = 0;

    @SuppressLint("SimpleDateFormat")
    private final SimpleDateFormat hudTimeFormat = new SimpleDateFormat("HH:mm");
    private String mediaVideoCodec = "";
    private float mediaVideoFps = 0f;
    private String mediaAudioSummary = "";

    public void setMediaTrackSummary(String videoCodec, float fps, String audioSummary) {
        this.mediaVideoCodec = videoCodec == null ? "" : videoCodec.trim();
        this.mediaVideoFps = fps > 0f ? fps : 0f;
        this.mediaAudioSummary = audioSummary == null ? "" : audioSummary.trim();
    }

    private long lastOutroEditedAtMs = 0L;

    private final Runnable myRunnable2 = new Runnable() {
        @SuppressLint("SetTextI18n")
        @Override
        public void run() {
            if (previewMode || !isAttachedToWindow()) {
                return;
            }
            mPlayPauseTime.setText(hudTimeFormat.format(new Date()));
            long mSpeed = mControlWrapper.getTcpSpeed();
            // show=true：速度为 0 也显示（0B/s），加载时网速一直可见
            String speed = PlayerHelper.getDisplaySpeed(mSpeed,true);
            // show=false：速度为 0 时返回空串，不显示 0bps 无效值（审计 QA-10）
            String speedBps = PlayerHelper.getDisplaySpeedBps(mSpeed,false);
            mPlayLoadNetSpeedRightTop.setText(speedBps);
            mPlayLoadNetSpeed.setText(speed);
            net_play_speed.setText(speedBps);
            int[] mVideoSizes = mControlWrapper.getVideoSize();
            boolean hasVideoSize = mVideoSizes[0] > 0 && mVideoSizes[1] > 0;
            if (hasVideoSize) {
                String badge = formatQualityBadge(mVideoSizes[0], mVideoSizes[1], mediaVideoCodec, mediaVideoFps);
                if (!mediaAudioSummary.isEmpty()) {
                    badge = badge.substring(0, badge.length() - 2) + " · " + mediaAudioSummary + " ]";
                }
                mVideoSize.setText(badge);
            }
            updateTechnicalInfoVisibility(speedBps, hasVideoSize);
            setBufferSpeedVisible(videoPlayState == VideoView.STATE_PREPARING || videoPlayState == VideoView.STATE_BUFFERING);
            // 加载阶段只显示缓冲网速（0 也显示 0B/s），不再显示"正在缓冲/正在连接媒体"文案
            if (mTvLoadStage != null && mTvLoadStage.getVisibility() != View.GONE) {
                mTvLoadStage.setVisibility(View.GONE);
            }

            if (!previewMode && isAttachedToWindow()) {
                mHandler.postDelayed(this, 1000);
            }
        }
    };

    public static String formatQualityBadge(int width, int height) {
        return formatQualityBadge(width, height, null, 0f);
    }

    public static String formatQualityBadge(int width, int height, String videoCodec, float fps) {
        int longEdge = Math.max(width, height);
        int shortEdge = Math.min(width, height);
        StringBuilder sb = new StringBuilder("[ ");
        if (longEdge >= 3840 && shortEdge >= 1600) {
            sb.append("4K · ");
        } else if (longEdge >= 1920 && shortEdge >= 720) {
            sb.append("1080P · ");
        } else if (longEdge >= 1280 && shortEdge >= 540) {
            sb.append("720P · ");
        }
        if (videoCodec != null && !videoCodec.trim().isEmpty()) {
            sb.append(videoCodec.trim().toUpperCase(java.util.Locale.US)).append(" · ");
        }
        if (fps >= 1f) {
            if (Math.abs(fps - Math.round(fps)) < 0.05f) {
                sb.append(Math.round(fps)).append("fps · ");
            } else {
                sb.append(String.format(java.util.Locale.US, "%.1ffps · ", fps));
            }
        }
        sb.append(width).append("×").append(height).append(" ]");
        return sb.toString();
    }
    
    private void updateTechnicalInfoVisibility(String speedBps, boolean hasVideoSize) {
        // 屏显仅正式播放页显示：详情页预览（previewMode）中关闭开关也一律不显示技术信息
        boolean enabled = !previewMode && Hawk.get(HawkConfig.SCREEN_DISPLAY, GONE) == VISIBLE;
        boolean hasSpeed = speedBps != null && !speedBps.trim().isEmpty();
        boolean hasTitle = mPlayTitle1 != null && mPlayTitle1.getText() != null
                && mPlayTitle1.getText().toString().trim().length() > 0;
        mPlayTitle1.setVisibility(hasTitle ? VISIBLE : GONE);
        mTopRoot2.setVisibility(enabled ? VISIBLE : GONE);
        seekTime.setVisibility(enabled ? VISIBLE : GONE);
        mPlayPauseTime.setVisibility(enabled ? VISIBLE : GONE);
        net_play_speed.setVisibility(enabled && hasSpeed ? VISIBLE : GONE);
        mPlayLoadNetSpeedRightTop.setVisibility(enabled && hasSpeed && mTopRoot1.getVisibility() == VISIBLE ? VISIBLE : GONE);
        mVideoSize.setVisibility(enabled && hasVideoSize ? VISIBLE : GONE);
    }

    private void setBufferSpeedVisible(boolean visible) {
        // 缓冲速度在加载/缓冲时一直显示（0 也显示 0B/s），不随网速有无隐藏
        if (mPlayLoadNetSpeed != null) {
            mPlayLoadNetSpeed.setVisibility(visible ? VISIBLE : GONE);
        }
    }

    /** 错误态面板：错误类型 + 重试/换线/返回详情，替代藏在"更多"里的重播/刷新。 */
    public void showErrorPanel(String reason) {
        if (mErrorText != null && reason != null && !reason.trim().isEmpty()) {
            mErrorText.setText(reason);
        }
        showErrorPanel();
    }

    private void showErrorPanel() {
        if (mErrorPanel == null) return;
        hideLoading();
        if (mTvLoadStage != null) mTvLoadStage.setVisibility(View.GONE);
        if (mPlayLoadNetSpeed != null) {
            mPlayLoadNetSpeed.setVisibility(View.GONE);
            if (mPlayLoadNetSpeed.getParent() instanceof View) {
                View parent = (View) mPlayLoadNetSpeed.getParent();
                if (parent != mErrorPanel && parent != this) {
                    parent.setVisibility(View.GONE);
                }
            }
        }
        View loadingView = findViewWithTag("vod_control_loading");
        if (loadingView != null) loadingView.setVisibility(View.GONE);
        mErrorPanel.bringToFront();
        mErrorPanel.setVisibility(View.VISIBLE);
        if (mErrorRetryBtn != null) mErrorRetryBtn.requestFocus();
    }

    private void hideErrorPanel() {
        if (mErrorPanel != null) mErrorPanel.setVisibility(View.GONE);
        if (mPlayLoadNetSpeed != null && mPlayLoadNetSpeed.getParent() instanceof View) {
            View parent = (View) mPlayLoadNetSpeed.getParent();
            if (parent != mErrorPanel && parent != this) {
                parent.setVisibility(View.VISIBLE);
            }
        }
    }

    private void updateSubtitleSafeArea() {
        if (mSubtitleView == null || mBottomRoot == null) return;
        if (!(mSubtitleView.getLayoutParams() instanceof android.widget.FrameLayout.LayoutParams)) return;
        android.widget.FrameLayout.LayoutParams params =
                (android.widget.FrameLayout.LayoutParams) mSubtitleView.getLayoutParams();
        int safeMargin = mBottomRoot.getVisibility() == VISIBLE && mBottomRoot.getHeight() > 0
                ? mBottomRoot.getHeight() + getResources().getDimensionPixelSize(R.dimen.vs_10)
                : subtitleBaseBottomMargin;
        if (params.bottomMargin != safeMargin) {
            params.bottomMargin = safeMargin;
            mSubtitleView.setLayoutParams(params);
        }
    }

    private void setSecondaryMenuExpanded(boolean expanded) {
        secondaryMenuExpanded = expanded;
        mSecondaryMenu.setVisibility(expanded ? VISIBLE : GONE);
        mMoreBtn.setText(expanded ? "收起" : "更多");
        updateSubtitleSafeArea();
        if (expanded) {
            mSecondaryMenu.post(new Runnable() {
                @Override
                public void run() {
                    View first = findFirstFocusable(mSecondaryMenu);
                    if (first != null) first.requestFocus();
                    updateSubtitleSafeArea();
                }
            });
        }
    }

    private void hideSecondaryMenu() {
        if (mSecondaryMenu == null) return;
        secondaryMenuExpanded = false;
        mSecondaryMenu.setVisibility(GONE);
        if (mMoreBtn != null) mMoreBtn.setText("更多");
    }

    private View findFirstFocusable(View view) {
        if (view.getVisibility() != VISIBLE) return null;
        if (view != mSecondaryMenu && view.isFocusable()) return view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View child = findFirstFocusable(group.getChildAt(i));
                if (child != null) return child;
            }
        }
        return null;
    }

    private void showLockView() {
        if (previewMode || getResources().getConfiguration().orientation == Configuration.ORIENTATION_PORTRAIT) {
            if (getResources().getConfiguration().orientation == Configuration.ORIENTATION_PORTRAIT) isLock = false;
            mHandler.removeCallbacks(lockRunnable);
            if (mLockView != null) {
                mLockView.setVisibility(INVISIBLE);
            }
            return;
        }
        mLockView.setVisibility(ScreenUtils.isTv(getContext()) ? INVISIBLE : VISIBLE);
        mHandler.removeCallbacks(lockRunnable);
        if (isLock) {
            mHandler.postDelayed(lockRunnable, 3000);
        }
    }

    public void setPreviewMode(boolean previewMode) {
        boolean wasPreview = this.previewMode;
        this.previewMode = previewMode;
        // 进入全屏（预览 -> 全屏）时，若此前正在播放且进度已越过片头，则此刻才开启回片头判定
        // 这样保证：非全屏小窗不提示；用户按确定进入全屏后，才出现"长按左键返回片头"
        if (wasPreview && !previewMode && !hasShownStartTip && mControlWrapper != null) {
            long cur = 0;
            try {
                cur = mControlWrapper.getCurrentPosition();
            } catch (Throwable ignored) {
            }
            if (cur > 5000) {
                isWaitingActualPlay = true;
                initialPlayPosition = (int) cur;
            }
        }
        // 退回预览（全屏 -> 预览）时，隐藏并重置回片头提示，小窗内不残留，并停止 1Hz 空转定时器
        if (previewMode) {
            resetStartTipState();
            mHandler.removeCallbacks(myRunnable2);
        } else {
            mHandler.removeCallbacks(myRunnable2);
            mHandler.post(myRunnable2);
        }
        // 预览模式切换时立即刷新屏显（详情页预览隐藏技术信息，进入播放页再显示）
        try {
            updateTechnicalInfoVisibility(
                    mPlayLoadNetSpeedRightTop != null ? mPlayLoadNetSpeedRightTop.getText().toString() : "",
                    mVideoSize != null && mVideoSize.getVisibility() == VISIBLE);
        } catch (Throwable ignored) {
        }
        mHandler.removeCallbacks(lockRunnable);
        if (mLockView != null) {
            mLockView.setVisibility(INVISIBLE);
        }
        applyEpisodeButtonsVisibility();
    }

    /** 选集边界：播放/切集时更新"上一集/下一集"按钮的可用性。 */
    public void updateEpisodeButtons(boolean hasPre, boolean hasNext) {
        episodeHasPre = hasPre;
        episodeHasNext = hasNext;
        applyEpisodeButtonsVisibility();
    }

    /** 上一集/下一集按钮可见性：预览小窗隐藏；非预览按是否有上/下集动态显示。 */
    private void applyEpisodeButtonsVisibility() {
        if (mPreBtn == null || mNextBtn == null) return;
        boolean showPre = !previewMode && episodeHasPre;
        boolean showNext = !previewMode && episodeHasNext;
        mPreBtn.setVisibility(showPre ? View.VISIBLE : View.GONE);
        mNextBtn.setVisibility(showNext ? View.VISIBLE : View.GONE);
        updateEpisodeFocusChain(showPre, showNext);
    }

    /** 主控制行从左到右的可焦点按钮。隐藏项（无上/下集、直播无倍速等）必须从焦点链里摘掉。 */
    private View[] primaryRowViews() {
        return new View[]{mNextBtn, mPreBtn, mPlayerSpeedBtn, mZimuBtn, mMoreBtn};
    }

    private boolean isRowFocusable(View v) {
        return v != null && v.getVisibility() == VISIBLE && v.isFocusable();
    }

    private View firstPrimaryRowFocus() {
        for (View v : primaryRowViews()) {
            if (isRowFocusable(v)) return v;
        }
        return mSeekBar;
    }

    private View nextPrimaryRowFocus(View current, int direction) {
        View[] row = primaryRowViews();
        int idx = -1;
        for (int i = 0; i < row.length; i++) {
            if (row[i] == current) {
                idx = i;
                break;
            }
        }
        if (idx < 0) return null;
        for (int i = idx + direction; i >= 0 && i < row.length; i += direction) {
            if (isRowFocusable(row[i])) return row[i];
        }
        return null;
    }

    private View findFirstVisibleFocusable(View root) {
        if (root == null || root.getVisibility() != VISIBLE) return null;
        if (root.isFocusable() && root.isEnabled() && root.getId() != View.NO_ID) {
            return root;
        }
        if (root instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) root;
            for (int i = 0; i < vg.getChildCount(); i++) {
                View found = findFirstVisibleFocusable(vg.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    private View firstSecondaryMenuFocus() {
        if (mSecondaryMenu == null || mSecondaryMenu.getVisibility() != VISIBLE) return null;
        return findFirstVisibleFocusable(mSecondaryMenu);
    }

    private boolean hasVisibleParseRow() {
        return mParseRoot != null && mParseRoot.getVisibility() == VISIBLE
                && mGridParseView != null && mGridParseView.getAdapter() != null
                && mGridParseView.getAdapter().getItemCount() > 0;
    }

    /** 按当前可见按钮重建左右焦点链，避免方向键落到 GONE/INVISIBLE 控件上。 */
    private void rebuildPrimaryRowFocusChain() {
        View prev = null;
        View first = null;
        View secondaryFirst = firstSecondaryMenuFocus();
        int primaryDownId = secondaryFirst != null ? secondaryFirst.getId()
                : (hasVisibleParseRow() ? R.id.mGridParseView : R.id.seekBar);
        for (View v : primaryRowViews()) {
            if (!isRowFocusable(v)) continue;
            if (first == null) first = v;
            if (prev != null) {
                prev.setNextFocusRightId(v.getId());
                v.setNextFocusLeftId(prev.getId());
            }
            v.setNextFocusDownId(primaryDownId);
            prev = v;
        }
        if (first != null) first.setNextFocusLeftId(first.getId());
        if (prev != null) prev.setNextFocusRightId(prev.getId());
        if (mSeekBar != null && first != null) {
            int seekUpId = hasVisibleParseRow() ? R.id.mGridParseView
                    : (secondaryFirst != null ? secondaryFirst.getId() : first.getId());
            mSeekBar.setNextFocusUpId(seekUpId);
        }
    }

    /** 选集按钮可见性变化时同步焦点链，避免右键焦点指向被隐藏的按钮而卡住。 */
    private void updateEpisodeFocusChain(boolean showPre, boolean showNext) {
        rebuildPrimaryRowFocusChain();
    }

    @Override
    protected void initView() {
        super.initView();
        mCurrentTime = findViewById(R.id.curr_time);
        mTotalTime = findViewById(R.id.total_time);
        mPlayTitle = findViewById(R.id.tv_info_name);
        mPlayTitle1 = findViewById(R.id.tv_info_name1);
        mPlayLabel = findViewById(R.id.play_label);
        mPlayLoadNetSpeedRightTop = findViewById(R.id.tv_play_load_net_speed_right_top);
        mSeekBar = findViewById(R.id.seekBar);
        CircleThumbDrawable seekThumb = new CircleThumbDrawable(getContext());
        mSeekBar.setThumb(seekThumb);
        mSeekBar.setThumbOffset(seekThumb.getIntrinsicWidth() / 2);
        mProgressRoot = findViewById(R.id.tv_progress_container);
        mProgressIcon = findViewById(R.id.tv_progress_icon);
        mProgressText = findViewById(R.id.tv_progress_text);
        mBottomRoot = findViewById(R.id.bottom_container);
        mTopRoot1 = findViewById(R.id.tv_top_l_container);
        mTopRoot2 = findViewById(R.id.tv_top_r_container);
        mPlayBtnGroup = findViewById(R.id.play_btn_group);
        mMoreBtn = findViewById(R.id.play_more);
        mSecondaryMenu = findViewById(R.id.play_secondary_scroll);
        tv_screen_display = findViewById(R.id.tv_screen_display);
        net_play_speed = findViewById(R.id.net_play_speed);
        mParseRoot = findViewById(R.id.parse_root);
        mGridParseView = findViewById(R.id.mGridParseView);
        mPlayerRetry = findViewById(R.id.play_retry);
        mPlayrefresh = findViewById(R.id.play_refresh);
        mNextBtn = findViewById(R.id.play_next);
        mPreBtn = findViewById(R.id.play_pre);
        mPlayerScaleBtn = findViewById(R.id.play_scale);
        mPlayerSpeedBtn = findViewById(R.id.play_speed);
        mPlayerBtn = findViewById(R.id.play_player);
        mPlayerIJKBtn = findViewById(R.id.play_ijk);
        mPlayerTimeStartEndText = findViewById(R.id.play_time_start_end_text);
        mPlayerTimeStartBtn = findViewById(R.id.play_time_start);
        mPlayerTimeSkipBtn = findViewById(R.id.play_time_end);
        mPlayerTimeResetBtn = findViewById(R.id.play_time_reset);
        mPlayPauseTime = findViewById(R.id.tv_sys_time);
        mPlayLoadNetSpeed = findViewById(R.id.tv_play_load_net_speed);
        mTvLoadStage = findViewById(R.id.tv_load_stage);
        mErrorPanel = findViewById(R.id.tv_error_panel);
        mErrorText = findViewById(R.id.tv_error_text);
        mErrorRetryBtn = findViewById(R.id.btn_error_retry);
        mErrorSwitchLineBtn = findViewById(R.id.btn_error_switch_line);
        mErrorBackBtn = findViewById(R.id.btn_error_back);
        if (mErrorRetryBtn != null) {
            mErrorRetryBtn.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    hideErrorPanel();
                    listener.replay(true);
                    hideBottom();
                }
            });
        }
        if (mErrorSwitchLineBtn != null) {
            mErrorSwitchLineBtn.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    hideErrorPanel();
                    listener.switchLine();
                }
            });
        }
        if (mErrorBackBtn != null) {
            mErrorBackBtn.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    hideErrorPanel();
                    listener.backToDetail();
                }
            });
        }
        mVideoSize = findViewById(R.id.tv_videosize);
        mSubtitleView = findViewById(R.id.subtitle_view);
        if (mSubtitleView.getLayoutParams() instanceof android.widget.FrameLayout.LayoutParams) {
            subtitleBaseBottomMargin = ((android.widget.FrameLayout.LayoutParams) mSubtitleView.getLayoutParams()).bottomMargin;
        }
        mZimuBtn = findViewById(R.id.zimu_select);
        mAudioTrackBtn = findViewById(R.id.audio_track_select);
        mDanmuSettingBtn = findViewById(R.id.danmu_setting);
        mDanmuSearchUiBtn = findViewById(R.id.danmu_search_ui);
        mLandscapePortraitBtn = findViewById(R.id.landscape_portrait);
        backBtn = findViewById(R.id.tv_back);
        // 返回/锁定在电视上是 INVISIBLE 而不是 GONE，默认仍可获焦，会把方向键从「下一集」等按钮上吸走
        if (backBtn != null) {
            backBtn.setFocusable(false);
            backBtn.setFocusableInTouchMode(false);
        }
        seekTime = findViewById(R.id.tv_seek_time);
        mScreenDisplay = findViewById(R.id.screen_display);
        mCastBtn = findViewById(R.id.play_cast);
        mSeekStartTipView = findViewById(R.id.ll_seek_to_start_tip);
        mMoreBtn.setFocusableInTouchMode(true);
        mNextBtn.setFocusableInTouchMode(true);
        mPreBtn.setFocusableInTouchMode(true);
        mPlayerSpeedBtn.setFocusableInTouchMode(true);
        mZimuBtn.setFocusableInTouchMode(true);
        mNextBtn.setNextFocusRightId(R.id.play_pre);
        mPreBtn.setNextFocusLeftId(R.id.play_next);
        mPreBtn.setNextFocusRightId(R.id.play_speed);
        mPlayerSpeedBtn.setNextFocusLeftId(R.id.play_pre);
        mPlayerSpeedBtn.setNextFocusRightId(R.id.zimu_select);
        mZimuBtn.setNextFocusLeftId(R.id.play_speed);
        mZimuBtn.setNextFocusRightId(R.id.play_more);
        mMoreBtn.setNextFocusLeftId(R.id.zimu_select);
        mPlayLabel.setVisibility(GONE);
        mMoreBtn.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View view) {
                setSecondaryMenuExpanded(!secondaryMenuExpanded);
            }
        });
        updateDanmuSearchUiBtn();
        backBtn.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                if (getResources().getConfiguration().orientation == Configuration.ORIENTATION_PORTRAIT) {
                    setLandscapePortrait();
                    hideBottom();
                    return;
                }
                if (getContext() instanceof Activity) {
                    isClickBackBtn = true;
                    ((Activity) getContext()).onBackPressed();
                }
            }
        });
        mLockView = findViewById(R.id.tv_lock);
        if (mLockView != null) {
            mLockView.setFocusable(false);
            mLockView.setFocusableInTouchMode(false);
        }
        mLockView.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                isLock = !isLock;
                mLockView.setImageResource(isLock ? R.drawable.icon_lock : R.drawable.icon_unlock);
                if (isLock) {
                    Message obtain = Message.obtain();
                    obtain.what = 1003;//隐藏底部菜单
                    mHandler.sendMessage(obtain);
                }
                showLockView();
            }
        });
        View rootView = findViewById(R.id.rootView);
        rootView.setOnTouchListener(new OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                if (previewMode) {
                    return false;
                }
                if (isLock) {
                    if (event.getAction() == MotionEvent.ACTION_UP) {
                        showLockView();
                    }
                }
                return isLock;
            }
        });

        initSubtitleInfo();

        myHandle = new Handler();
        myRunnable = new Runnable() {
            @Override
            public void run() {
                hideBottom();
            }
        };

        mPlayPauseTime.post(new Runnable() {
            @Override
            public void run() {
                mHandler.post(myRunnable2);
            }
        });

        mGridParseView.setLayoutManager(new com.github.tvbox.osc.ui.tv.widget.SafeLinearLayoutManager(getContext(), 0, false));
        ParseAdapter parseAdapter = new ParseAdapter();
        parseAdapter.setOnItemClickListener(new BaseQuickAdapter.OnItemClickListener() {
            @Override
            public void onItemClick(BaseQuickAdapter adapter, View view, int position) {
                ParseBean parseBean = parseAdapter.getItem(position);
                // 当前默认解析需要刷新
                int currentDefault = parseAdapter.getData().indexOf(ApiConfig.get().getDefaultParse());
                if (currentDefault >= 0 && currentDefault < parseAdapter.getItemCount()) {
                    parseAdapter.notifyItemChanged(currentDefault);
                }
                ApiConfig.get().setDefaultParse(parseBean);
                if (position >= 0 && position < parseAdapter.getItemCount()) {
                    parseAdapter.notifyItemChanged(position);
                }
                listener.changeParse(parseBean);
                hideBottom();
            }
        });
        mGridParseView.setAdapter(parseAdapter);
        parseAdapter.setNewData(ApiConfig.get().getParseBeanList());

        mSeekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (!fromUser) {
                    return;
                }

                updateSeekBarTime(progress);
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
                beginSeekBarTracking();
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                finishSeekBarTracking();
            }
        });
        mSeekBar.setOnHoverListener(new OnHoverListener() {
            @Override
            public boolean onHover(View v, MotionEvent event) {
                switch (event.getAction()) {
                    case MotionEvent.ACTION_HOVER_ENTER:
                        keepSeekBarActive();
                        v.setSelected(true);
                        v.refreshDrawableState();
                        v.jumpDrawablesToCurrentState();
                        v.invalidate();
                        break;
                    case MotionEvent.ACTION_HOVER_MOVE:
                        keepSeekBarActive();
                        break;
                    case MotionEvent.ACTION_HOVER_EXIT:
                        v.setSelected(false);
                        v.refreshDrawableState();
                        v.jumpDrawablesToCurrentState();
                        v.invalidate();
                        break;
                }
                return false;
            }
        });
        mSeekBar.setOnFocusChangeListener(new OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean hasFocus) {
                if (hasFocus) {
                    View secondaryFirst = firstSecondaryMenuFocus();
                    View up = firstPrimaryRowFocus();
                    int upId = hasVisibleParseRow() ? R.id.mGridParseView
                            : (secondaryFirst != null ? secondaryFirst.getId() : (up != null ? up.getId() : R.id.play_more));
                    mSeekBar.setNextFocusUpId(upId);
                    keepSeekBarActive();
                    v.setSelected(true);
                    v.refreshDrawableState();
                    v.jumpDrawablesToCurrentState();
                    v.invalidate();
                } else {
                    v.setSelected(false);
                    v.refreshDrawableState();
                    v.jumpDrawablesToCurrentState();
                    v.invalidate();
                    if (mSeekBarKeyTracking) {
                        finishSeekBarTracking();
                    }
                }
            }
        });
        mSeekBar.setOnKeyListener(new OnKeyListener() {
            @Override
            public boolean onKey(View v, int keyCode, KeyEvent event) {
                if (keyCode != KeyEvent.KEYCODE_DPAD_LEFT && keyCode != KeyEvent.KEYCODE_DPAD_RIGHT) {
                    return false;
                }
                if (!isInPlaybackState()) {
                    return true;
                }
                if (event.getAction() == KeyEvent.ACTION_DOWN) {
                    beginSeekBarTracking();
                    mSeekBarKeyTracking = true;
                    v.setSelected(true);
                    v.jumpDrawablesToCurrentState();
                    v.invalidate();
                    moveSeekBarByKey(keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : -1);
                    return true;
                } else if (event.getAction() == KeyEvent.ACTION_UP) {
                    v.setSelected(v.hasFocus());
                    v.jumpDrawablesToCurrentState();
                    v.invalidate();
                    if (mSeekBarKeyTracking) {
                        finishSeekBarTracking();
                    }
                    return true;
                }
                return true;
            }
        });
        mSeekBar.setOnGenericMotionListener(new OnGenericMotionListener() {
            @Override
            public boolean onGenericMotion(View v, MotionEvent event) {
                if (event.getAction() != MotionEvent.ACTION_SCROLL || !isInPlaybackState()) {
                    return false;
                }
                float scroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL);
                if (scroll == 0) {
                    scroll = event.getAxisValue(MotionEvent.AXIS_HSCROLL);
                }
                if (scroll == 0) {
                    return false;
                }
                beginSeekBarTracking();
                moveSeekBarByKey(scroll > 0 ? 1 : -1);
                finishSeekBarTracking();
                return true;
            }
        });
        mPlayerRetry.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                listener.replay(true);
                hideBottom();
            }
        });
        mPlayrefresh.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                listener.replay(false);
                hideBottom();
            }
        });
        mNextBtn.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View view) {
                listener.playNext(false);
                hideBottom();
            }
        });
        mPreBtn.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View view) {
                listener.playPre();
                hideBottom();
            }
        });
        mPlayerScaleBtn.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View view) {
                myHandle.removeCallbacks(myRunnable);
                myHandle.postDelayed(myRunnable, myHandleSeconds);
                try {
                    int scaleType = mPlayerConfig.getInt("sc");
                    scaleType++;
                    if (scaleType > 5)
                        scaleType = 0;
                    mPlayerConfig.put("sc", scaleType);
                    updatePlayerCfgView();
                    listener.updatePlayerCfg();
                    mControlWrapper.setScreenScaleType(scaleType);
                } catch (JSONException e) {
                    e.printStackTrace();
                }
            }
        });
        mPlayerSpeedBtn.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View view) {
                myHandle.removeCallbacks(myRunnable);
                myHandle.postDelayed(myRunnable, myHandleSeconds);
                try {
                    float speed = (float) mPlayerConfig.getDouble("sp");
                    speed += 0.25f;
                    if (speed > 3)
                        speed = 0.5f;
                    speed = com.github.tvbox.osc.util.PlaybackPrefsHelper.clampSpeed(speed);
                    mPlayerConfig.put("sp", speed);
                    Hawk.put(HawkConfig.PLAY_SPEED, speed);
                    updatePlayerCfgView();
                    listener.updatePlayerCfg();
                    speed_old = speed;
                    mControlWrapper.setSpeed(speed);
                } catch (JSONException e) {
                    e.printStackTrace();
                }
            }
        });

        mPlayerSpeedBtn.setOnLongClickListener(new OnLongClickListener() {
            @Override
            public boolean onLongClick(View view) {
                try {
                    mPlayerConfig.put("sp", 1.0f);
                    Hawk.put(HawkConfig.PLAY_SPEED, 1.0f);
                    updatePlayerCfgView();
                    listener.updatePlayerCfg();
                    speed_old = 1.0f;
                    mControlWrapper.setSpeed(1.0f);
                } catch (JSONException e) {
                    e.printStackTrace();
                }
                return true;
            }
        });
        mPlayerBtn.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View view) {
                myHandle.removeCallbacks(myRunnable);
                myHandle.postDelayed(myRunnable, myHandleSeconds);
                try {
                    int playerType = mPlayerConfig.getInt("pl");
                    ArrayList<Integer> exsitPlayerTypes = PlayerHelper.getExistPlayerTypes();
                    int playerTypeIdx = 0;
                    int playerTypeSize = exsitPlayerTypes.size();
                    for(int i = 0; i<playerTypeSize; i++) {
                        if (playerType == exsitPlayerTypes.get(i)) {
                            if (i == playerTypeSize - 1) {
                                playerTypeIdx = 0;
                            } else {
                                playerTypeIdx = i + 1;
                            }
                        }
                    }
                    playerType = exsitPlayerTypes.get(playerTypeIdx);
                    mPlayerConfig.put("pl", playerType);
                    updatePlayerCfgView();
                    listener.updatePlayerCfg();
                    listener.replay(false);
                    listener.setAllowSwitchPlayer(false);
                    hideBottom();
                } catch (JSONException e) {
                    e.printStackTrace();
                }
            }
        });

        mPlayerBtn.setOnLongClickListener(new OnLongClickListener() {
            @Override
            public boolean onLongClick(View view) {
                myHandle.removeCallbacks(myRunnable);
                myHandle.postDelayed(myRunnable, myHandleSeconds);
                FastClickCheckUtil.check(view);
                try {
                    int playerType = mPlayerConfig.getInt("pl");
                    int defaultPos = 0;
                    ArrayList<Integer> players = PlayerHelper.getExistPlayerTypes();
                    ArrayList<Integer> renders = new ArrayList<>();
                    for(int p = 0; p<players.size(); p++) {
                        renders.add(p);
                        if (players.get(p) == playerType) {
                            defaultPos = p;
                        }
                    }
                    SelectDialog<Integer> dialog = new SelectDialog<>(mActivity);
                    dialog.setTip("请选择播放器");
                    dialog.setAdapter(new SelectDialogAdapter.SelectDialogInterface<Integer>() {
                        @Override
                        public void click(Integer value, int pos) {
                            try {
                                dialog.cancel();
                                int thisPlayType = players.get(pos);
                                if (thisPlayType != playerType) {
                                    mPlayerConfig.put("pl", thisPlayType);
                                    updatePlayerCfgView();
                                    listener.updatePlayerCfg();
                                    listener.replay(false);
                                    listener.setAllowSwitchPlayer(false);
                                    hideBottom();
                                }
                            } catch (Exception e) {
                                e.printStackTrace();
                            }
                        }

                        @Override
                        public String getDisplay(Integer val) {
                            Integer playerType = players.get(val);
                            return PlayerHelper.getPlayerName(playerType);
                        }
                    }, new DiffUtil.ItemCallback<Integer>() {
                        @Override
                        public boolean areItemsTheSame(@NonNull @NotNull Integer oldItem, @NonNull @NotNull Integer newItem) {
                            return oldItem.intValue() == newItem.intValue();
                        }

                        @Override
                        public boolean areContentsTheSame(@NonNull @NotNull Integer oldItem, @NonNull @NotNull Integer newItem) {
                            return oldItem.intValue() == newItem.intValue();
                        }
                    }, renders, defaultPos);
                    dialog.show();
                } catch (JSONException e) {
                    e.printStackTrace();
                }
                return true;
            }
        });
        mPlayerIJKBtn.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View view) {
                myHandle.removeCallbacks(myRunnable);
                myHandle.postDelayed(myRunnable, myHandleSeconds);
                try {
                    String ijk = mPlayerConfig.getString("ijk");
                    List<IJKCode> codecs = ApiConfig.get().getIjkCodes();
                    for (int i = 0; i < codecs.size(); i++) {
                        if (ijk.equals(codecs.get(i).getName())) {
                            if (i >= codecs.size() - 1)
                                ijk = codecs.get(0).getName();
                            else {
                                ijk = codecs.get(i + 1).getName();
                            }
                            break;
                        }
                    }
                    mPlayerConfig.put("ijk", ijk);
                    updatePlayerCfgView();
                    listener.updatePlayerCfg();
                    listener.replay(false);
                    hideBottom();
                } catch (JSONException e) {
                    e.printStackTrace();
                }
            }
        });
//        增加播放页面片头片尾时间重置
        mPlayerTimeResetBtn.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                myHandle.removeCallbacks(myRunnable);
                myHandle.postDelayed(myRunnable, myHandleSeconds);
                try {
                    mPlayerConfig.put("et", 0);
                    mPlayerConfig.put("st", 0);
                    updatePlayerCfgView();
                    listener.updatePlayerCfg();
                } catch (JSONException e) {
                    e.printStackTrace();
                }
            }
        });
        mPlayerTimeStartBtn.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View view) {
                myHandle.removeCallbacks(myRunnable);
                myHandle.postDelayed(myRunnable, myHandleSeconds);
                try {
                    int current = safeTimeMs(mControlWrapper.getCurrentPosition());
                    int duration = safeTimeMs(mControlWrapper.getDuration());
                    if (current > duration / 2) {
                        ToastUtil.info(getContext(), "请在前半段设置片头");
                        return;
                    }
                    mPlayerConfig.put("st",current/1000);
                    updatePlayerCfgView();
                    listener.updatePlayerCfg();
                } catch (JSONException e) {
                    e.printStackTrace();
                }
            }
        });
        mPlayerTimeStartBtn.setOnLongClickListener(new OnLongClickListener() {
            @Override
            public boolean onLongClick(View view) {
                try {
                    mPlayerConfig.put("st", 0);
                    updatePlayerCfgView();
                    listener.updatePlayerCfg();
                } catch (JSONException e) {
                    e.printStackTrace();
                }
                return true;
            }
        });
        mPlayerTimeSkipBtn.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View view) {
                myHandle.removeCallbacks(myRunnable);
                myHandle.postDelayed(myRunnable, myHandleSeconds);
                try {
                    int current = safeTimeMs(mControlWrapper.getCurrentPosition());
                    int duration = safeTimeMs(mControlWrapper.getDuration());
                    if (current < duration / 2) {
                        ToastUtil.info(getContext(), "请在后半段设置片尾");
                        return;
                    }
                    lastOutroEditedAtMs = android.os.SystemClock.uptimeMillis();
                    mPlayerConfig.put("et", (duration - current)/1000);
                    updatePlayerCfgView();
                    listener.updatePlayerCfg();
                } catch (JSONException e) {
                    e.printStackTrace();
                }
            }
        });
        mPlayerTimeSkipBtn.setOnLongClickListener(new OnLongClickListener() {
            @Override
            public boolean onLongClick(View view) {
                try {
                    mPlayerConfig.put("et", 0);
                    updatePlayerCfgView();
                    listener.updatePlayerCfg();
                } catch (JSONException e) {
                    e.printStackTrace();
                }
                return true;
            }
        });
        mZimuBtn.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View view) {
                FastClickCheckUtil.check(view);
                listener.selectSubtitle();
                hideBottom();
            }
        });
        mZimuBtn.setOnLongClickListener(new OnLongClickListener() {
            @Override
            public boolean onLongClick(View view) {
                mSubtitleView.setVisibility(View.GONE);
                mSubtitleView.destroy();
                mSubtitleView.clearSubtitleCache();
                mSubtitleView.isInternal = false;
                hideBottom();
                ToastUtil.info(getContext(), "字幕已关闭");
                return true;
            }
        });
        mAudioTrackBtn.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View view) {
                FastClickCheckUtil.check(view);
                listener.selectAudioTrack();
                hideBottom();
            }
        });
        mDanmuSettingBtn.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View view) {
                FastClickCheckUtil.check(view);
                listener.showDanmuSetting();
            }
        });
        mDanmuSearchUiBtn.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View view) {
                listener.searchDanmuUi(false);
                hideBottom();
            }
        });
        mDanmuSearchUiBtn.setOnLongClickListener(new OnLongClickListener() {
            @Override
            public boolean onLongClick(View view) {
                listener.searchDanmuUi(true);
                hideBottom();
                return true;
            }
        });
        mLandscapePortraitBtn.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View view) {
                FastClickCheckUtil.check(view);
                setLandscapePortrait();
                hideBottom();
            }
        });
        //屏显
        int disPlay = Hawk.get(HawkConfig.SCREEN_DISPLAY, GONE);
        updateTechnicalInfoVisibility(mPlayLoadNetSpeedRightTop.getText().toString(), mVideoSize.getVisibility() == VISIBLE);
        mScreenDisplay.setTextColor(disPlay==VISIBLE?getResources().getColor(R.color.md3_primary): getResources().getColor(R.color.md3_video_control_text));
        mScreenDisplay.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View view) {
                int disPlay =(Hawk.get(HawkConfig.SCREEN_DISPLAY, GONE) == VISIBLE) ? GONE : VISIBLE;
                Hawk.put(HawkConfig.SCREEN_DISPLAY, disPlay);
                updateTechnicalInfoVisibility(mPlayLoadNetSpeedRightTop.getText().toString(), mVideoSize.getVisibility() == VISIBLE);
                mScreenDisplay.setTextColor(disPlay==VISIBLE?getResources().getColor(R.color.md3_primary): getResources().getColor(R.color.md3_video_control_text));
                hideBottom();
            }
        });
        mCastBtn.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View view) {
                if (listener != null) listener.clickCast();
            }
        });
        if (Build.VERSION.SDK_INT < 30) {
            mCastBtn.setVisibility(GONE);
        } else {
            mCastBtn.setVisibility(VISIBLE);
        }
        mScreenDisplay.setNextFocusRightId(R.id.play_more);
    }

    private void hideLiveAboutBtn() {
        if (mControlWrapper != null && mControlWrapper.getDuration() <= 0) {
            mPlayerSpeedBtn.setVisibility(GONE);
            mPlayerTimeStartEndText.setVisibility(GONE);
            mPlayerTimeStartBtn.setVisibility(GONE);
            mPlayerTimeSkipBtn.setVisibility(GONE);
            mPlayerTimeResetBtn.setVisibility(GONE);
        } else {
            mPlayerSpeedBtn.setVisibility(View.VISIBLE);
            mPlayerTimeStartEndText.setVisibility(View.VISIBLE);
            mPlayerTimeStartBtn.setVisibility(View.VISIBLE);
            mPlayerTimeSkipBtn.setVisibility(View.VISIBLE);
            mPlayerTimeResetBtn.setVisibility(View.VISIBLE);
        }
        rebuildPrimaryRowFocusChain();
    }

    public void initLandscapePortraitBtnInfo() {
        boolean isPortrait = getResources().getConfiguration().orientation == Configuration.ORIENTATION_PORTRAIT;
        if (mCurrentTime != null) mCurrentTime.setVisibility(isPortrait ? GONE : VISIBLE);
        if (mTotalTime != null) mTotalTime.setVisibility(isPortrait ? GONE : VISIBLE);
        if (isPortrait) {
            if (backBtn != null) backBtn.setVisibility(INVISIBLE);
            if (mLockView != null) mLockView.setVisibility(INVISIBLE);
        }
        updatePortraitMenu(isPortrait);

        if (mLandscapePortraitBtn == null) return;
        boolean showButton = false;
        if (mControlWrapper != null && mActivity != null && !ScreenUtils.isTv(mActivity)) {
            int[] videoSize = mControlWrapper.getVideoSize();
            int width = videoSize[0];
            int height = videoSize[1];
            showButton = width > 0 && height > 0 && width <= height && ScreenUtils.getSqrt(mActivity) < 10.0;
        }
        mLandscapePortraitBtn.setVisibility(showButton ? VISIBLE : GONE);
        if (showButton) mLandscapePortraitBtn.setText(isPortrait ? "横屏" : "竖屏");
    }

    private void updatePortraitMenu(boolean isPortrait) {
        if (isPortrait) {
            mParseRoot.setVisibility(GONE);
            mPlayLabel.setVisibility(GONE);
            mPlayrefresh.setVisibility(GONE);
            mPlayerScaleBtn.setVisibility(GONE);
            mPlayerIJKBtn.setVisibility(GONE);
            mPlayerTimeStartEndText.setVisibility(GONE);
            mPlayerTimeStartBtn.setVisibility(GONE);
            mPlayerTimeSkipBtn.setVisibility(GONE);
            mPlayerTimeResetBtn.setVisibility(GONE);
            mCastBtn.setVisibility(GONE);
            mZimuBtn.setVisibility(GONE);
            mAudioTrackBtn.setVisibility(GONE);
            mDanmuSettingBtn.setVisibility(GONE);
            mDanmuSearchUiBtn.setVisibility(GONE);
            mScreenDisplay.setVisibility(GONE);
            return;
        }

        mParseRoot.setVisibility(showParse ? VISIBLE : GONE);
        mPlayrefresh.setVisibility(errorActionsVisible ? VISIBLE : GONE);
        mPlayerScaleBtn.setVisibility(VISIBLE);
        mPlayerTimeStartEndText.setVisibility(VISIBLE);
        mPlayerTimeStartBtn.setVisibility(VISIBLE);
        mPlayerTimeSkipBtn.setVisibility(VISIBLE);
        mPlayerTimeResetBtn.setVisibility(VISIBLE);
        mZimuBtn.setVisibility(VISIBLE);
        mScreenDisplay.setVisibility(VISIBLE);
        mCastBtn.setVisibility(Build.VERSION.SDK_INT < 30 ? GONE : VISIBLE);
        if (mPlayerConfig != null) updatePlayerCfgView();
        hideLiveAboutBtn();
        updateDanmuBtn();
        updateDanmuSearchUiBtn();
        rebuildPrimaryRowFocusChain();
    }

    void setLandscapePortrait() {
        if (mActivity == null) return;
        if (mActivity.getResources().getConfiguration().orientation == Configuration.ORIENTATION_PORTRAIT) {
            mLandscapePortraitBtn.setText("竖屏");
            mActivity.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        } else {
            mLandscapePortraitBtn.setText("横屏");
            mActivity.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT);
        }
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        initLandscapePortraitBtnInfo();
        post(new Runnable() {
            @Override
            public void run() {
                updateSubtitleSafeArea();
            }
        });
    }

    void initSubtitleInfo() {
        int subtitleTextSize = SubtitleHelper.getTextSize(mActivity);
        mSubtitleView.setTextSize(subtitleTextSize);
    }

    @Override
    protected int getLayoutId() {
        return R.layout.player_vod_control_view;
    }

    public void showParse(boolean userJxList) {
        showParse = userJxList;
        boolean isPortrait = getResources().getConfiguration().orientation == Configuration.ORIENTATION_PORTRAIT;
        mParseRoot.setVisibility(showParse && !isPortrait ? VISIBLE : GONE);
        mBottomRoot.post(new Runnable() {
            @Override
            public void run() {
                updateSubtitleSafeArea();
            }
        });
    }

    /** 按当前平台刷新解析器列表：真实出流测试没该平台/用户未启用的解析器不显示。 */
    public void updateParseListForFlag(String flag) {
        if (mGridParseView == null || mGridParseView.getAdapter() == null) return;
        java.util.List<ParseBean> list = ApiConfig.get().getParseBeanListForFlag(flag);
        ParseAdapter parseAdapter = (ParseAdapter) mGridParseView.getAdapter();
        parseAdapter.setNewData(list);
    }

    private JSONObject mPlayerConfig = null;

    public void setPlayerConfig(JSONObject playerCfg) {
        this.mPlayerConfig = playerCfg;
        updatePlayerCfgView();
    }

    void updatePlayerCfgView() {
        try {
            int playerType = mPlayerConfig.getInt("pl");
            mPlayerBtn.setText(getPlayerShortName(playerType));
            mPlayerScaleBtn.setText(PlayerHelper.getScaleName(mPlayerConfig.getInt("sc")));
            mPlayerIJKBtn.setText(getCodecShortName(mPlayerConfig.getString("ijk")));
            mPlayerIJKBtn.setVisibility(playerType == 1 ? VISIBLE : GONE);
            mPlayerScaleBtn.setText(PlayerHelper.getScaleName(mPlayerConfig.getInt("sc")));
            mPlayerSpeedBtn.setText("x" + mPlayerConfig.getDouble("sp"));
            mPlayerTimeStartBtn.setText("片头 " + stringForTime(mPlayerConfig.getInt("st") * 1000));
            mPlayerTimeSkipBtn.setText("片尾 " + stringForTime(mPlayerConfig.getInt("et") * 1000));
            mAudioTrackBtn.setVisibility((playerType == 1 || playerType == 2) ? VISIBLE : GONE);
        } catch (JSONException e) {
            e.printStackTrace();
        }
    }

    private String getPlayerShortName(int playerType) {
        String playerName = PlayerHelper.getPlayerName(playerType);
        return playerName;
    }

    private String getCodecShortName(String codecName) {
        if ("硬解码".equals(codecName)) {
            return "硬解";
        }
        if ("软解码".equals(codecName)) {
            return "软解";
        }
        return codecName;
    }

    public void setTitle(String playTitleInfo) {
        String title = playTitleInfo == null ? "" : playTitleInfo.trim();
        mPlayTitle.setText(title);
        mPlayTitle1.setText(title);
        mPlayTitle1.setVisibility(title.isEmpty() ? GONE : VISIBLE);
    }

    public void setUrlTitle(String playTitleInfo) {
        mPlayTitle.setText(playTitleInfo == null ? "" : playTitleInfo.trim());
    }

    public void resetSpeed() {
        skipEnd = true;
        skipOutroCountdownActive = false;
        preloadedCurrentEpisode = false;
        mHandler.removeMessages(1004);
        mHandler.sendEmptyMessageDelayed(1004, 100);
    }

    public void setHasDanmu(boolean hasDanmu) {
        this.hasDanmu = hasDanmu;
        updateDanmuBtn();
    }

    public void updateDanmuBtn() {
        if (mDanmuSettingBtn == null) return;
        mDanmuSettingBtn.setVisibility(hasDanmu ? VISIBLE : GONE);
    }

    public void updateDanmuSearchUiBtn() {
        if (mDanmuSearchUiBtn == null) return;
        boolean hasDanmuSearchUi = ApiConfig.get().hasDanmuSearchUi();
        mDanmuSearchUiBtn.setVisibility(hasDanmuSearchUi ? VISIBLE : GONE);
        updatePlayLabelVisibility();
    }

    private void updatePlayLabelVisibility() {
        if (mPlayLabel != null) {
            mPlayLabel.setVisibility(GONE);
        }
    }

    public interface VodControlListener {
        void playNext(boolean rmProgress);

        void playPre();

        default void preloadNext() {
        }

        void prepared();

        void changeParse(ParseBean pb);

        void updatePlayerCfg();

        void replay(boolean replay);

        boolean errReplay();

        void switchLine();

        void backToDetail();

        void selectSubtitle();

        void selectAudioTrack();

        void showDanmuSetting();

        void searchDanmuUi(boolean longClick);

        void startPlayUrl(String url, HashMap<String, String> headers);

        void onM3u8ProxyUrl(String proxyUrl, String sourceUrl);

        void clickCast();

        void setAllowSwitchPlayer(boolean isAllow);
    }

    public void setListener(VodControlListener listener) {
        this.listener = listener;
    }

    private VodControlListener listener;

    private boolean skipEnd = true;
    private boolean skipOutroCountdownActive = false;
    private boolean preloadedCurrentEpisode = false;

    private void keepSeekBarActive() {
        if (myHandle != null && myRunnable != null) {
            myHandle.removeCallbacks(myRunnable);
            myHandle.postDelayed(myRunnable, myHandleSeconds);
        }
        mHandler.removeMessages(1002);
        mHandler.removeMessages(1003);
        if (mBottomRoot != null && mBottomRoot.getVisibility() != VISIBLE) {
            mHandler.sendEmptyMessage(1002);
        }
    }

    private void beginSeekBarTracking() {
        keepSeekBarActive();
        if (mIsDragging) {
            return;
        }
        mIsDragging = true;
        mControlWrapper.stopProgress();
        mControlWrapper.stopFadeOut();
    }

    private void finishSeekBarTracking() {
        keepSeekBarActive();
        long newPosition = getSeekBarPosition(mSeekBar.getProgress());
        mControlWrapper.seekTo(newPosition);
        mIsDragging = false;
        mSeekBarKeyTracking = false;
        mControlWrapper.startProgress();
        mControlWrapper.startFadeOut();
    }

    private long getSeekBarPosition(int progress) {
        long duration = safeTimeMs(mControlWrapper.getDuration());
        int max = mSeekBar == null ? 0 : mSeekBar.getMax();
        if (duration <= 0 || max <= 0) {
            return 0;
        }
        return (duration * progress) / max;
    }

    private void updateSeekBarTime(int progress) {
        long newPosition = getSeekBarPosition(progress);
        if (mCurrentTime != null) {
            mCurrentTime.setText(stringForTime(safeTimeMs(newPosition)));
        }
    }

    private void moveSeekBarByKey(int dir) {
        int duration = safeTimeMs(mControlWrapper.getDuration());
        if (duration <= 0 || mSeekBar.getMax() <= 0) {
            return;
        }
        int progress = mSeekBar.getProgress() + getSeekBarKeyProgress(duration) * dir;
        if (progress < 0) {
            progress = 0;
        } else if (progress > mSeekBar.getMax()) {
            progress = mSeekBar.getMax();
        }
        mSeekBar.setProgress(progress);
        updateSeekBarTime(progress);
        updateSeekUI(safeTimeMs(mControlWrapper.getCurrentPosition()), safeTimeMs(getSeekBarPosition(progress)), duration);
    }

    private int getSeekBarKeyProgress(int duration) {
        long increment;
        if (duration > 3 * 60 * 60 * 1000) {
            increment = 5 * 60 * 1000;
        } else if (duration > 30 * 60 * 1000) {
            increment = 60 * 1000;
        } else if (duration > 15 * 60 * 1000) {
            increment = 30 * 1000;
        } else if (duration > 10 * 60 * 1000) {
            increment = 15 * 1000;
        } else {
            increment = 10 * 1000;
        }
        return Math.max(1, (int) (increment * mSeekBar.getMax() / duration));
    }

    @SuppressLint("SetTextI18n")
    @Override
    protected void setProgress(int duration, int position) {

        if (mIsDragging) {
            return;
        }
        super.setProgress(duration, position);
        if (skipEnd && !previewMode && !isBottomVisible()
                && (android.os.SystemClock.uptimeMillis() - lastOutroEditedAtMs >= 5000L)
                && position != 0 && duration != 0) {
            int et = 0;
            try {
                et = mPlayerConfig.getInt("et");
            } catch (JSONException e) {
                e.printStackTrace();
            }
            if (!preloadedCurrentEpisode && episodeHasNext && duration > 35_000) {
                int preloadTriggerMs = et > 0 ? (et + 15) * 1000 : 30_000;
                if (position + preloadTriggerMs >= duration) {
                    preloadedCurrentEpisode = true;
                    if (listener != null) {
                        listener.preloadNext();
                    }
                }
            }
            if (et > 0 && episodeHasNext) {
                if (position + ((et + 5) * 1000) < duration) {
                    skipOutroCountdownActive = false;
                } else if (!skipOutroCountdownActive && position + (et * 1000) < duration) {
                    skipOutroCountdownActive = true;
                    ToastUtil.info(getContext(), "5 秒后跳过片尾进入下一集，按返回键取消");
                }
                if (position + (et * 1000) >= duration) {
                    skipEnd = false;
                    skipOutroCountdownActive = false;
                    listener.playNext(true);
                }
            }
        }
        mCurrentTime.setText(stringForTime(position));
        mTotalTime.setText(stringForTime(duration));
        seekTime.setText((seconds2Time(position)) + " | " + (seconds2Time(duration))); //右上角进度条时间显示
        if (duration > 0) {
            mSeekBar.setEnabled(true);
            int pos = (int) (position * 1.0 / duration * mSeekBar.getMax());
            mSeekBar.setProgress(pos);
        } else {
            mSeekBar.setEnabled(false);
        }
        int percent = mControlWrapper.getBufferedPercentage();
        if (percent >= 95) {
            mSeekBar.setSecondaryProgress(mSeekBar.getMax());
        } else {
            mSeekBar.setSecondaryProgress(percent * 10);
        }

        // 检测断点续播且画面真正起播（避免缓冲或静止时误提示）
        // 回片头提示仅在全屏播放时启用：详情页左上角小预览窗（previewMode）不提示、不判定
        if (isWaitingActualPlay && !previewMode && !hasShownStartTip && mControlWrapper != null && mControlWrapper.isPlaying()) {
            boolean isBuffering = (mPlayLoadNetSpeed != null && mPlayLoadNetSpeed.getVisibility() == VISIBLE) || (mProgressRoot != null && mProgressRoot.getVisibility() == VISIBLE);
            if (!isBuffering) {
                if (position > 5000) {
                    if (initialPlayPosition >= 0 && (position - initialPlayPosition >= 300)) {
                        triggerShowStartTip();
                    }
                } else {
                    hasShownStartTip = true;
                    isWaitingActualPlay = false;
                }
            }
        }
    }

    private boolean simSlideStart = false;
    private int simSeekPosition = 0;
    private long simSlideOffset = 0;
    private long lastSlideTime = 0;

    private int simSeekRepeatCount = 0;

    public static long computeSeekDeltaMs(int repeatCount, boolean forward) {
        long step;
        if (repeatCount >= 16) {
            step = 60_000L;
        } else if (repeatCount >= 8) {
            step = 30_000L;
        } else if (repeatCount >= 3) {
            step = 15_000L;
        } else {
            step = 10_000L;
        }
        return forward ? step : -step;
    }

    public static long clampSeekTarget(long currentMs, long deltaMs, long durationMs) {
        if (durationMs <= 0) return Math.max(0L, currentMs);
        long target = currentMs + deltaMs;
        if (target < 0L) return 0L;
        if (target > durationMs) return durationMs;
        return target;
    }

    public void tvSlideStop() {
        if (!simSlideStart)
            return;
        mControlWrapper.seekTo(simSeekPosition);
        if (!mControlWrapper.isPlaying())
            mControlWrapper.start();
        simSlideStart = false;
        simSeekPosition = 0;
        simSlideOffset = 0;
        simSeekRepeatCount = 0;
    }
    public void tvSlideStart(int dir) {
        int duration = safeTimeMs(mControlWrapper.getDuration());
        if (duration <= 0)
            return;

        long currentTime = System.currentTimeMillis();
        final long threshold = 800;

        if (!simSlideStart || currentTime - lastSlideTime > threshold) {
            simSlideStart = true;
            simSeekRepeatCount = 0;
            simSlideOffset = computeSeekDeltaMs(0, dir > 0);
        } else {
            simSeekRepeatCount++;
            simSlideOffset += computeSeekDeltaMs(simSeekRepeatCount, dir > 0);
        }
        lastSlideTime = currentTime;
        int currentPosition = safeTimeMs(mControlWrapper.getCurrentPosition());
        int position = (int) clampSeekTarget(currentPosition, simSlideOffset, duration);
        updateSeekUI(currentPosition, position, duration);
        simSeekPosition = position;
    }

    @Override
    protected void updateSeekUI(int curr, int seekTo, int duration) {
        super.updateSeekUI(curr, seekTo, duration);
        if (seekTo > curr) {
            // 快进：双右箭头
            mProgressIcon.setImageResource(R.drawable.icon_fast_forward);
        } else {
            // 快退：双左箭头
            mProgressIcon.setImageResource(R.drawable.icon_fast_rewind);
        }
        long diffMs = (long) seekTo - curr;
        String sign = diffMs >= 0 ? "+" : "-";
        mProgressText.setText(
                stringForTime(seekTo) + " / " + stringForTime(duration)
                        + "\n(" + sign + stringForTime((int) Math.abs(diffMs)) + ")"
        );
        mHandler.sendEmptyMessage(1000);
        mHandler.removeMessages(1001);
        mHandler.sendEmptyMessageDelayed(1001, 1000);
    }

    @Override
    protected void onPlayStateChanged(int playState) {
        super.onPlayStateChanged(playState);
        videoPlayState = playState;
        switch (playState) {
            case VideoView.STATE_IDLE:
                break;
            case VideoView.STATE_PLAYING:
                setBufferSpeedVisible(false);
                errorActionsVisible = false;
                mPlayerRetry.setVisibility(GONE);
                mPlayrefresh.setVisibility(GONE);
                hideErrorPanel();
                initLandscapePortraitBtnInfo();
                startProgress();
                break;
            case VideoView.STATE_PAUSED:
                mTopRoot1.setVisibility(GONE);
                mPlayLoadNetSpeedRightTop.setVisibility(GONE);
                mPlayTitle.setVisibility(VISIBLE);
                setBufferSpeedVisible(false);
                break;
            case VideoView.STATE_ERROR:
                // 先询问播放层是否自动重试/换线接管：已接管则不弹错误面板，避免面板闪烁
                boolean errHandled = listener.errReplay();
                if (!errHandled) {
                    errorActionsVisible = true;
                    hideLoading();
                    setBufferSpeedVisible(false);
                    mPlayerRetry.setVisibility(VISIBLE);
                    mPlayrefresh.setVisibility(VISIBLE);
                    showErrorPanel();
                }
                break;
            case VideoView.STATE_PREPARED:
                setBufferSpeedVisible(false);
                errorActionsVisible = false;
                mPlayerRetry.setVisibility(GONE);
                mPlayrefresh.setVisibility(GONE);
                hideLiveAboutBtn();
                listener.prepared();
                break;
            case VideoView.STATE_BUFFERED:
                setBufferSpeedVisible(false);
                break;
            case VideoView.STATE_PREPARING:
            case VideoView.STATE_BUFFERING:
                if(mProgressRoot.getVisibility()==GONE)mPlayLoadNetSpeed.setVisibility(VISIBLE);
                setBufferSpeedVisible(true);
                break;
            case VideoView.STATE_PLAYBACK_COMPLETED:
                if (!previewMode) {
                    listener.playNext(true);
                }
                break;
        }
    }

    boolean isBottomVisible() {
        return mBottomRoot.getVisibility() == VISIBLE;
    }

    void showBottom() {
        mHandler.removeMessages(1003);
        hideSecondaryMenu();
        mHandler.sendEmptyMessage(1002);
        mHandler.post(new Runnable() {
            @Override
            public void run() {
                if (!isBottomVisible()) return;
                rebuildPrimaryRowFocusChain();
                // 优先聚焦进度条，避免刚唤出底栏误按确认直接跳过本集
                View target = (mSeekBar != null && mSeekBar.getVisibility() == VISIBLE && mSeekBar.isEnabled())
                        ? mSeekBar
                        : firstPrimaryRowFocus();
                if (target != null) {
                    target.setFocusableInTouchMode(true);
                    target.requestFocus();
                }
            }
        });
    }

    void showUpBottom() {
        mHandler.removeMessages(1003);
        hideSecondaryMenu();
        mHandler.sendEmptyMessage(1002);
        mHandler.post(new Runnable() {
            @Override
            public void run() {
                if (!isBottomVisible()) return;
                rebuildPrimaryRowFocusChain();
                // 优先聚焦进度条，避免刚唤出底栏误按确认直接跳过本集
                View target = (mSeekBar != null && mSeekBar.getVisibility() == VISIBLE && mSeekBar.isEnabled())
                        ? mSeekBar
                        : firstPrimaryRowFocus();
                if (target != null) {
                    target.setFocusableInTouchMode(true);
                    target.requestFocus();
                }
            }
        });
    }

    void hideBottom() {
        mHandler.removeMessages(1002);
        hideSecondaryMenu();
        mHandler.sendEmptyMessage(1003);
    }

    private boolean hasFocusedBottomControl() {
        return mBottomRoot != null && mBottomRoot.findFocus() != null;
    }

    private boolean isMoreButtonFocused() {
        return mPlayBtnGroup != null && mPlayBtnGroup.findFocus() == mMoreBtn;
    }

    private boolean handleMoreButtonConfirm(KeyEvent event) {
        if (event == null || !isBottomVisible()) return false;
        int keyCode = event.getKeyCode();
        if (keyCode != KeyEvent.KEYCODE_DPAD_CENTER && keyCode != KeyEvent.KEYCODE_ENTER) return false;
        if (event.getAction() == KeyEvent.ACTION_DOWN && isMoreButtonFocused()) {
            moreButtonConfirmPressed = true;
            setSecondaryMenuExpanded(!secondaryMenuExpanded);
            return true;
        }
        if (event.getAction() == KeyEvent.ACTION_UP && moreButtonConfirmPressed) {
            moreButtonConfirmPressed = false;
            return true;
        }
        return false;
    }

    @Override
    public boolean onKeyEvent(KeyEvent event) {
        myHandle.removeCallbacks(myRunnable);
        if (handleMoreButtonConfirm(event)) {
            return true;
        }
        if (handlePrimaryRowDpad(event)) {
            return true;
        }
        if (super.onKeyEvent(event)) {
            return true;
        }
        int keyCode = event.getKeyCode();
        int action = event.getAction();
        if (keyCode == KeyEvent.KEYCODE_BACK && (secondaryMenuExpanded || isBottomVisible())) {
            if (action == KeyEvent.ACTION_UP) {
                if (secondaryMenuExpanded) {
                    setSecondaryMenuExpanded(false);
                    if (mMoreBtn != null) mMoreBtn.requestFocus();
                } else {
                    hideBottom();
                }
            }
            return true;
        }
        if (isBottomVisible()) {
            mHandler.removeMessages(1002);
            mHandler.removeMessages(1003);
            myHandle.postDelayed(myRunnable, myHandleSeconds);
            return super.dispatchKeyEvent(event);
        }
        boolean isInPlayback = isInPlaybackState();
        if (action == KeyEvent.ACTION_DOWN) {
            if ((keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN)
                    && mErrorPanel != null && mErrorPanel.getVisibility() == VISIBLE) {
                return super.dispatchKeyEvent(event);
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                if (isInPlayback) {
                    if (isLongPressSeekHandled) {
                        return true;
                    }
                    // 提示显示期间：长按左键回到片头，短按正常快退避免误丢观看进度
                    if (isSeekStartTipShowing() && event.getRepeatCount() >= 4) {
                        isLongPressSeekHandled = true;
                        seekToBeginning();
                        return true;
                    }
                    // 提示已消失或短按：左键为连续快退
                    tvSlideStart(-1);
                    return true;
                }
            } else if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT || keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD) {
                if (isInPlayback) {
                    tvSlideStart(1);
                    return true;
                }
            } else if (keyCode == KeyEvent.KEYCODE_MEDIA_REWIND) {
                if (isInPlayback) {
                    tvSlideStart(-1);
                    return true;
                }
            } else if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY) {
                if (isInPlayback && mControlWrapper != null && !mControlWrapper.isPlaying()) {
                    mControlWrapper.start();
                    return true;
                }
            } else if (keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE || keyCode == KeyEvent.KEYCODE_MEDIA_STOP) {
                if (isInPlayback && mControlWrapper != null && mControlWrapper.isPlaying()) {
                    mControlWrapper.pause();
                    return true;
                }
            } else if (keyCode == KeyEvent.KEYCODE_MEDIA_NEXT) {
                if (isInPlayback && listener != null) {
                    listener.playNext(false);
                    return true;
                }
            } else if (keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS) {
                if (isInPlayback && listener != null) {
                    listener.playPre();
                    return true;
                }
            } else if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
                // When a controller action owns focus, let Android deliver confirm to that action.
                if (isInPlayback && (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || !hasFocusedBottomControl())) {
                    togglePlay();
                    return true;
                }
            } else if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN || keyCode== KeyEvent.KEYCODE_MENU) {
                if (!isBottomVisible()) {
                    showBottom();
                    myHandle.postDelayed(myRunnable, myHandleSeconds);
                    return true;
                }
            }
        } else if (action == KeyEvent.ACTION_UP) {
            if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_MEDIA_REWIND) {
                if (isLongPressSeekHandled) {
                    // 长按已触发回片头，直接收尾，不再走快退 stop
                    isLongPressSeekHandled = false;
                    return true;
                }
                if (isInPlayback) {
                    // 短按已启动快退(simSlideStart==true)时必须执行 tvSlideStop()，不能被提示分支吞掉
                    if (simSlideStart) {
                        tvSlideStop();
                        return true;
                    }
                    if (isSeekStartTipShowing()) return true;
                    tvSlideStop();
                    return true;
                }
            } else if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT || keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD) {
                if (isInPlayback) {
                    tvSlideStop();
                    return true;
                }
            }
        }
        return super.dispatchKeyEvent(event);
    }


    private boolean handlePrimaryRowDpad(KeyEvent event) {
        if (!isBottomVisible() || event == null) return false;
        int keyCode = event.getKeyCode();
        if (keyCode != KeyEvent.KEYCODE_DPAD_LEFT && keyCode != KeyEvent.KEYCODE_DPAD_RIGHT
                && keyCode != KeyEvent.KEYCODE_DPAD_DOWN) return false;
        View focused = mPlayBtnGroup == null ? null : mPlayBtnGroup.findFocus();
        if (focused == null) return false;
        View next;
        if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
            View secondaryFirst = firstSecondaryMenuFocus();
            if (secondaryFirst != null) {
                next = secondaryFirst;
            } else if (hasVisibleParseRow()) {
                next = mGridParseView;
            } else {
                next = mSeekBar;
            }
        } else {
            next = nextPrimaryRowFocus(focused, keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : -1);
        }
        // 行首/行尾没有下一个可见按钮时也消费按键，防止焦点跳到 INVISIBLE 的返回/锁定键
        if (event.getAction() != KeyEvent.ACTION_DOWN) return true;
        if (next != null && isRowFocusable(next)) {
            next.setFocusableInTouchMode(true);
            next.requestFocus();
        }
        return true;
    }

    private boolean fromLongPress;
    private float speed_old = 1.0f;

    private void speedPlayStart(){
        if (!isInPlaybackState() || videoPlayState == VideoView.STATE_PAUSED) {
            return;
        }
        fromLongPress = true;
        try {
            speed_old = (float) mPlayerConfig.optDouble("sp", 1.0);
            mControlWrapper.setSpeed(3.0f);
            View speedView = findViewById(R.id.play_speed_3_container);
            if (speedView != null) speedView.setVisibility(View.VISIBLE);
        } catch (Throwable f) {
            f.printStackTrace();
        }
    }
    private void speedPlayEnd(){
        if (fromLongPress) {
            fromLongPress = false;
            try {
                if (mControlWrapper != null) {
                    mControlWrapper.setSpeed(speed_old > 0f ? speed_old : 1.0f);
                }
            } catch (Throwable f) {
                f.printStackTrace();
            }
            View speedView = findViewById(R.id.play_speed_3_container);
            if (speedView != null) speedView.setVisibility(View.GONE);
        }
    }
    @Override
    public void onLongPress(MotionEvent e) {
        if (videoPlayState!=VideoView.STATE_PAUSED) {
            speedPlayStart();
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (e.getAction() == MotionEvent.ACTION_UP) {
            speedPlayEnd();
        }
        return super.onTouchEvent(e);
    }


    private final Handler mmHandler = new Handler();
    private Runnable mLongPressRunnable;
    private static final long LONG_PRESS_DELAY = 800;
    private boolean isLongPressTriggered = false;

    private boolean setMinPlayTimeChange(String typeEt,boolean increase){
        myHandle.removeCallbacks(myRunnable);
        myHandle.postDelayed(myRunnable, myHandleSeconds);
        try {
            int currentValue = mPlayerConfig.optInt(typeEt, 0);
            if(currentValue!=0){
                int newValue = increase ? currentValue + 1 : currentValue - 1;
                if(newValue < 0) {
                    newValue = 0;
                }
                mPlayerConfig.put(typeEt,newValue);
                updatePlayerCfgView();
                listener.updatePlayerCfg();
                return true;
            }
        } catch (JSONException e) {
            e.printStackTrace();
        }
        return false;
    }
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (isBottomVisible()) {
            if (keyCode == KeyEvent.KEYCODE_DPAD_UP ) {
                View focusedView = mPlayBtnGroup == null ? null : mPlayBtnGroup.findFocus();
                if (focusedView != null && mSeekBar != null && mSeekBar.getVisibility() == VISIBLE && mSeekBar.isEnabled()) {
                    mSeekBar.requestFocus();
                    return true;
                }
            }
            return super.onKeyDown(keyCode, event);
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_UP && event.getRepeatCount() == 0) {
            isLongPressTriggered = false;
            mLongPressRunnable = new Runnable() {
                @Override
                public void run() {
                    speedPlayStart();
                    isLongPressTriggered = true;
                }
            };
            mmHandler.postDelayed(mLongPressRunnable, LONG_PRESS_DELAY);
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_DPAD_UP) {
            // 移除长按回调
            if (mLongPressRunnable != null) {
                mmHandler.removeCallbacks(mLongPressRunnable);
                mLongPressRunnable = null;
            }
            if (isLongPressTriggered) {
                speedPlayEnd();
            } else {
                if (mErrorPanel != null && mErrorPanel.getVisibility() == VISIBLE) {
                    return true;
                }
                if (!isBottomVisible()) {
                    showUpBottom();
                    myHandle.postDelayed(myRunnable, myHandleSeconds);
                }else {
                    return super.onKeyUp(keyCode, event);
                }
            }
            return true;
        }
        return super.onKeyUp(keyCode, event);
    }

    @Override
    public boolean onSingleTapConfirmed(MotionEvent e) {
        myHandle.removeCallbacks(myRunnable);
        if (!isBottomVisible()) {
            showBottom();
            // 闲置计时关闭
            myHandle.postDelayed(myRunnable, myHandleSeconds);
        } else {
            hideBottom();
        }
        return true;
    }
    
    private class LockRunnable implements Runnable {
        @Override
        public void run() {
            mLockView.setVisibility(INVISIBLE);
        }
    }
    
    public static boolean shouldConsumeBackToCancelOutro(boolean countdownActive) {
        return countdownActive;
    }

    @Override
    public boolean onBackPressed() {
        if (shouldConsumeBackToCancelOutro(skipOutroCountdownActive)) {
            skipOutroCountdownActive = false;
            skipEnd = false;
            ToastUtil.info(getContext(), "已取消跳过片尾");
            return true;
        }
        if (secondaryMenuExpanded) {
            setSecondaryMenuExpanded(false);
            mMoreBtn.requestFocus();
            return true;
        }
        if (isClickBackBtn) {
            isClickBackBtn = false;
            if (isBottomVisible()) {
                hideBottom();
            }
            return false;
        }
        if (super.onBackPressed()) {
            return true;
        }
        if (isBottomVisible()) {
            hideBottom();
            return true;
        }
        return false;
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (mHandler != null && myRunnable2 != null && !previewMode) {
            mHandler.removeCallbacks(myRunnable2);
            mHandler.post(myRunnable2);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        if (!hasWindowFocus) {
            speedPlayEnd();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        speedPlayEnd();
        OkGo.getInstance().cancelTag("m3u8-1");
        OkGo.getInstance().cancelTag("m3u8-2");
        super.onDetachedFromWindow();
        mHandler.removeCallbacksAndMessages(null);
        if (myHandle != null) myHandle.removeCallbacksAndMessages(null);
        if (mmHandler != null) mmHandler.removeCallbacksAndMessages(null);
    }


    //尝试去bom
    public String getWebPlayUrlIfNeeded(String webPlayUrl) {
        if (webPlayUrl != null && !webPlayUrl.contains("127.0.0.1:9978") &&  webPlayUrl.contains(".m3u8")) {
            try {
                String urlEncode = URLEncoder.encode(webPlayUrl, "UTF-8");
                LOG.i("echo-BOM-------");
                return ControlManager.get().getAddress(true) + "proxy?go=bom&url=" + urlEncode;
            } catch (UnsupportedEncodingException e) {
                e.printStackTrace();
            }
        }
        return webPlayUrl;
    }

    public String encodeUrl(String url) {
        try {
            return URLEncoder.encode(url, "UTF-8");
        } catch (Exception e) {
            return url;
        }
    }

    public boolean switchPlayer(){
        try {
            int playerType= mPlayerConfig.getInt("pl");
            int p_type = (playerType == 1) ? playerType + 1 : (playerType == 2) ? playerType - 1 : playerType;
            if (p_type != playerType) {
                LOG.i("echo-switchPlayer: " + playerType + " -> " + p_type);
//                ToastUtil.info(getContext(), "切换到"+(p_type==1?"IJK":"EXO"));
                mPlayerConfig.put("pl", p_type);
                updatePlayerCfgView();
                listener.updatePlayerCfg();
            }else {
                LOG.i("echo-switchPlayer: skip unsupported playerType=" + playerType);
                return true;
            }
        }catch (Exception e){
            LOG.i("echo-switchPlayer error: " + e.getMessage());
            return true;
        }
        return false;
    }

    private final java.util.concurrent.atomic.AtomicInteger mM3u8SessionId = new java.util.concurrent.atomic.AtomicInteger(0);

    public void cancelM3u8Requests() {
        mM3u8SessionId.incrementAndGet();
        OkGo.getInstance().cancelTag("m3u8-1");
        OkGo.getInstance().cancelTag("m3u8-2");
    }

    public void playM3u8(final String url, final HashMap<String, String> headers) {
        if(url.contains("url=")){
            listener.startPlayUrl(url, headers);
            return;
        }
        final int sessionId = mM3u8SessionId.incrementAndGet();
        OkGo.getInstance().cancelTag("m3u8-1");
        OkGo.getInstance().cancelTag("m3u8-2");
        final HttpHeaders okGoHeaders = new HttpHeaders();
        if (headers != null) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                okGoHeaders.put(entry.getKey(), entry.getValue());
            }
        }
        OkGo.<String>get(url)
                .tag("m3u8-1")
                .headers(okGoHeaders)
                .execute(new AbsCallback<String>() {
                    @Override
                    public void onSuccess(Response<String> response) {
                        if (sessionId != mM3u8SessionId.get()) return;
                        String content = response.body();
                        if (content == null || !content.startsWith("#EXTM3U")) {
                            listener.startPlayUrl(url, headers);
                            return;
                        }
                        String forwardUrl = extractForwardUrl(url, content);
                        if (forwardUrl.isEmpty()) {
                            LOG.i("echo-m3u81-to-play");
                            processM3u8Content(url, content, headers);
                        } else {
                            fetchAndProcessForwardUrl(forwardUrl, headers, okGoHeaders, url, sessionId);
                        }
                    }

                    @Override
                    public String convertResponse(okhttp3.Response response) throws Throwable {
                        return response.body().string();
                    }

                    @Override
                    public void onError(Response<String> response) {
                        super.onError(response);
                        if (sessionId != mM3u8SessionId.get()) return;
                        LOG.e("echo-m3u8请求错误1: " + response.getException());
                        listener.startPlayUrl(url, headers);
                    }
                });
    }

    private String extractForwardUrl(String baseUrl, String content) {
        String[] lines = content.split("\\r?\\n",50);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.startsWith("#EXT-X-STREAM-INF")) {
                // 只需要找接下来的几行
                for (int j = i + 1; j < lines.length; j++) {
                    String targetLine = lines[j].trim();
                    if (targetLine.isEmpty()) continue;
                    if (isValidM3u8Line(targetLine)) {
                        return resolveForwardUrl(baseUrl, targetLine);
                    }
                }
            }
        }
        return "";
    }

    private boolean isValidM3u8Line(String line) {
        return !line.startsWith("#") && (line.endsWith(".m3u8") || line.contains(".m3u8?"));
    }

    private void processM3u8Content(String url, String content, HashMap<String, String> headers) {
        String basePath = getBasePath(url);
        RemoteServer.m3u8Content = M3u8.purify(basePath, content);
        if (RemoteServer.m3u8Content == null || M3u8.currentAdCount==0) {
            LOG.i("echo-m3u8内容解析：未检测到广告");
            listener.startPlayUrl(url, headers);
        } else {
            String proxyUrl = ControlManager.get().getAddress(true) + "proxyM3u8";
            listener.onM3u8ProxyUrl(proxyUrl, url);
            listener.startPlayUrl(proxyUrl, headers);
            ToastUtil.info(getContext(), "已移除视频广告 "+M3u8.currentAdCount+" 条");
        }
    }

    private void fetchAndProcessForwardUrl(final String forwardUrl, final HashMap<String, String> headers,
                                           HttpHeaders okGoHeaders, final String fallbackUrl, final int sessionId) {
        OkGo.<String>get(forwardUrl)
                .tag("m3u8-2")
                .headers(okGoHeaders)
                .execute(new AbsCallback<String>() {
                    @Override
                    public void onSuccess(Response<String> response) {
                        if (sessionId != mM3u8SessionId.get()) return;
                        String content = response.body();
                        LOG.i("echo-m3u82-to-play");
                        processM3u8Content(forwardUrl, content, headers);
                    }
                    @Override
                    public String convertResponse(okhttp3.Response response) throws Throwable {
                        return response.body().string();
                    }
                    @Override
                    public void onError(Response<String> response) {
                        super.onError(response);
                        if (sessionId != mM3u8SessionId.get()) return;
                        LOG.e("echo-重定向 m3u8 请求错误: " + response.getException());
                        listener.startPlayUrl(fallbackUrl, headers);
                    }
                });
    }

    private String getBasePath(String url) {
        if (url == null) return "";
        String clean = url;
        int fragIdx = clean.indexOf('#');
        if (fragIdx >= 0) clean = clean.substring(0, fragIdx);
        int queryIdx = clean.indexOf('?');
        if (queryIdx >= 0) clean = clean.substring(0, queryIdx);
        int ilast = clean.lastIndexOf('/');
        return ilast >= 0 ? clean.substring(0, ilast + 1) : clean;
    }

    private String resolveForwardUrl(String baseUrl, String line) {
        try {
            // 使用 URL 构造器自动解析相对路径
            URL base = new URL(baseUrl);
            URL resolved = new URL(base, line);
            return resolved.toString();
        } catch (MalformedURLException e) {
            // 出现异常时可以记录日志，并返回原始 line
            LOG.e("echo-resolveForwardUrl异常: " + e.getMessage());
            return line;
        }
    }

    public String firstUrlByArray(String url)
    {
        try {
            JSONArray urlArray = new JSONArray(url);
            for (int i = 0; i < urlArray.length(); i++) {
                String item = urlArray.getString(i);
                if (item.contains("http")) {
                    url = item;
                    break; // 找到第一个立即终止循环
                }
            }
        } catch (JSONException e) {
        }
        return url;
    }

    public void evaluateScript(SourceBean sourceBean,String url, WebView web_view, XWalkView xWalk_view){
        if (sourceBean == null || sourceBean.getClickSelector() == null) return;
        String clickSelector = sourceBean.getClickSelector().trim();
        clickSelector=clickSelector.isEmpty()?VideoParseRuler.getHostScript(url):clickSelector;
        if (!clickSelector.isEmpty()) {
            String selector;
            if (clickSelector.contains(";") && !clickSelector.endsWith(";")) {
                String[] parts = clickSelector.split(";", 2);
                if (!url.contains(parts[0])) {
                    return;
                }
                selector = parts[1].trim();
            } else {
                selector = clickSelector.trim();
            }
            // 构造点击的 JS 代码
            String js = selector;
//            if(!selector.contains("click()"))js+=".click();";
            LOG.i("echo-javascript:" + js);
            if(web_view!=null){
                //4.4以上才支持这种写法
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
                    web_view.evaluateJavascript(js, null);
                } else {
                    web_view.loadUrl("javascript:" + js);
                }
            }
            if(xWalk_view!=null){
                //4.0+开始全部支持这种写法
                xWalk_view.evaluateJavascript(js, null);
            }
        }
    }

    public void stopOther()
    {
        cancelM3u8Requests();
        if (mSubtitleView != null) {
            mSubtitleView.reset();
        }
        Thunder.stop(false);//停止磁力下载
        Jianpian.finish();//停止p2p下载
        App.getInstance().setDashData(null);
    }

    private static class CircleThumbDrawable extends Drawable {
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int normalSize;
        private final int activeSize;
        private final float strokeWidth;
        private boolean active;

        CircleThumbDrawable(Context context) {
            normalSize = dp(context, 12);
            activeSize = dp(context, 16);
            strokeWidth = dp(context, 2);
            fillPaint.setStyle(Paint.Style.FILL);
            fillPaint.setColor(context.getResources().getColor(R.color.md3_primary));
            strokePaint.setStyle(Paint.Style.STROKE);
            strokePaint.setStrokeWidth(strokeWidth);
            strokePaint.setColor(0x660A0A0C);
        }

        @Override
        public void draw(@NonNull Canvas canvas) {
            Rect bounds = getBounds();
            float cx = bounds.exactCenterX();
            float cy = bounds.exactCenterY();
            int size = active ? activeSize : normalSize;
            float radius = Math.max(0, size / 2f - strokeWidth / 2f);
            canvas.drawCircle(cx, cy, radius, fillPaint);
            canvas.drawCircle(cx, cy, radius, strokePaint);
        }

        @Override
        public boolean isStateful() {
            return true;
        }

        @Override
        protected boolean onStateChange(int[] stateSet) {
            boolean newActive = false;
            if (stateSet != null) {
                for (int state : stateSet) {
                    if (state == android.R.attr.state_pressed
                            || state == android.R.attr.state_focused
                            || state == android.R.attr.state_selected) {
                        newActive = true;
                        break;
                    }
                }
            }
            if (active == newActive) {
                return false;
            }
            active = newActive;
            invalidateSelf();
            return true;
        }

        @Override
        public void setAlpha(int alpha) {
            fillPaint.setAlpha(alpha);
            strokePaint.setAlpha(alpha);
            invalidateSelf();
        }

        @Override
        public void setColorFilter(ColorFilter colorFilter) {
            fillPaint.setColorFilter(colorFilter);
            strokePaint.setColorFilter(colorFilter);
            invalidateSelf();
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }

        @Override
        public int getIntrinsicWidth() {
            return activeSize;
        }

        @Override
        public int getIntrinsicHeight() {
            return activeSize;
        }

        private static int dp(Context context, float value) {
            return (int) (value * context.getResources().getDisplayMetrics().density + 0.5f);
        }
    }
}
