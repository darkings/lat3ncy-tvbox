package com.github.tvbox.osc.ui.adapter;

import android.text.TextUtils;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.chad.library.adapter.base.BaseQuickAdapter;
import com.chad.library.adapter.base.BaseViewHolder;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.bean.Movie;
import com.github.tvbox.osc.util.ImgUtil;
import com.github.tvbox.osc.util.PosterCardLayout;
import com.github.tvbox.osc.util.PosterMetaFormatter;

import java.util.ArrayList;

import me.jessyan.autosize.utils.AutoSizeUtils;

/** 首页「精选推荐」干净 2:3 竖海报卡（无底部黑条遮图，标题与副标位于海报下方）。 */
public class HomeHotVodAdapter extends BaseQuickAdapter<Movie.Video, BaseViewHolder> {
    private static final int POSTER_WIDTH = 184;
    private static final int POSTER_HEIGHT = 276;
    private static final int POSTER_RADIUS_DP = 14;
    private final int posterWidthMm;
    private final int posterHeightMm;

    public HomeHotVodAdapter(ImgUtil.Style style, String tvRate) {
        this(R.layout.item_user_hot_vod, POSTER_WIDTH, POSTER_HEIGHT);
    }

    public HomeHotVodAdapter(int layoutResId, int widthMm, int heightMm) {
        super(layoutResId, new ArrayList<>());
        this.posterWidthMm = widthMm;
        this.posterHeightMm = heightMm;
    }

    @Override
    protected void convert(BaseViewHolder helper, Movie.Video item) {
        com.github.tvbox.osc.util.MotionHelper.resetFocusScale(helper.itemView);
        View focusBar = helper.getView(R.id.posterFocusBar);
        View frame = helper.getView(R.id.mItemFrame);
        if (focusBar != null) {
            boolean focused = helper.itemView.hasFocus();
            focusBar.setVisibility(focused ? View.VISIBLE : View.INVISIBLE);
            if (frame != null) {
                frame.setAlpha(focused ? 1.0f : 0.84f);
            }
        }
        PosterMetaFormatter.Meta meta = PosterMetaFormatter.forVideo(item);

        FrameLayout deleteLayer = helper.getView(R.id.delFrameLayout);
        boolean showDelete = com.github.tvbox.osc.util.HawkConfig.hotVodDelete
                && com.orhanobut.hawk.Hawk.get(com.github.tvbox.osc.util.HawkConfig.HOME_REC,
                        com.github.tvbox.osc.util.HawkConfig.DEFAULT_HOME_REC) == 2
                && item != null && item.id != null && !item.id.isEmpty();
        if (deleteLayer != null) {
            deleteLayer.setVisibility(showDelete ? View.VISIBLE : View.GONE);
        }

        // 原型严格约定：海报画面 100% 纯净零角标，评分下移至海报下方副标行（杏金色）
        TextView rateView = helper.getView(R.id.tvRate);
        if (rateView != null) {
            rateView.setText("");
            rateView.setVisibility(View.GONE);
        }

        PosterCardLayout.apply(helper.itemView, meta);
        TextView noteView = helper.getView(R.id.tvNote);
        if (noteView != null) {
            bindBelowPosterMeta(noteView, meta.subtitle, meta.badge,
                    androidx.core.content.ContextCompat.getColor(mContext, R.color.ponyo_gold));
        }
        helper.itemView.setSelected(false);
        helper.itemView.setContentDescription(meta.contentDescription);

        ProgressBar pb = helper.getView(R.id.pbWatchProgress);
        if (pb != null) {
            if (item != null && item.note != null && item.note.startsWith("上次看到")) {
                pb.setProgress(100);
                pb.setVisibility(View.VISIBLE);
            } else {
                pb.setVisibility(View.GONE);
            }
        }

        bindImage(helper.getView(R.id.ivThumb), item == null ? "" : item.pic,
                AutoSizeUtils.mm2px(mContext, posterWidthMm),
                AutoSizeUtils.mm2px(mContext, posterHeightMm), meta.title);
    }

    private void bindImage(ImageView imageView, String rawPic, int width, int height, String label) {
        int radius = AutoSizeUtils.dp2px(mContext, POSTER_RADIUS_DP);
        String pic = rawPic == null ? "" : rawPic.trim();
        if (TextUtils.isEmpty(pic)) {
            imageView.setImageDrawable(ImgUtil.createImagePlaceholderDrawable(width, height, radius));
        } else {
            ImgUtil.load(pic, imageView, radius, width, height, label);
        }
    }

    public static void bindBelowPosterMeta(TextView noteView, String subtitle, String rawBadge, int goldColor) {
        String score = "";
        if (!TextUtils.isEmpty(rawBadge)) {
            String trimmed = rawBadge.replace("分", "").trim();
            if (trimmed.matches("^[0-9]+(\\.[0-9]+)?$")) {
                try {
                    if (Double.parseDouble(trimmed) > 0) {
                        score = "★ " + trimmed;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }
        String sub = subtitle == null ? "" : subtitle.trim();
        if (TextUtils.isEmpty(sub) && TextUtils.isEmpty(score)) {
            noteView.setText("");
            noteView.setVisibility(View.GONE);
            return;
        }
        if (TextUtils.isEmpty(score)) {
            noteView.setText(sub);
            noteView.setVisibility(View.VISIBLE);
            return;
        }
        String full = TextUtils.isEmpty(sub) ? score : (sub + "  ·  " + score);
        android.text.SpannableString ss = new android.text.SpannableString(full);
        int start = full.indexOf(score);
        if (start >= 0) {
            ss.setSpan(new android.text.style.ForegroundColorSpan(goldColor),
                    start, start + score.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        noteView.setText(ss);
        noteView.setVisibility(View.VISIBLE);
    }

    private static void setOptional(TextView view, String value) {
        if (TextUtils.isEmpty(value)) {
            view.setText("");
            view.setVisibility(View.GONE);
        } else {
            view.setText(value);
            view.setVisibility(View.VISIBLE);
        }
    }
}
