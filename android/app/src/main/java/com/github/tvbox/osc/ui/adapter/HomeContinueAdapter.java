package com.github.tvbox.osc.ui.adapter;

import android.text.TextUtils;
import android.view.View;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.chad.library.adapter.base.BaseQuickAdapter;
import com.chad.library.adapter.base.BaseViewHolder;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.bean.Movie;
import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.util.ImgUtil;
import com.github.tvbox.osc.util.MotionHelper;

import java.util.ArrayList;

import me.jessyan.autosize.utils.AutoSizeUtils;

/** 首页「继续观看」横向左图右文卡片（保留完整 2:3 竖海报 + 珊瑚进度条）。 */
public class HomeContinueAdapter extends BaseQuickAdapter<Movie.Video, BaseViewHolder> {
    public HomeContinueAdapter() {
        super(R.layout.item_home_continue, new ArrayList<>());
    }

    @Override
    protected void convert(BaseViewHolder helper, Movie.Video item) {
        MotionHelper.resetFocusScale(helper.itemView);
        String name = item != null && item.name != null ? item.name : "";
        String note = item != null && item.note != null ? item.note : "上次观看";
        helper.setText(R.id.tvContinueTitle, name);
        helper.setText(R.id.tvContinueNote, note);

        View delLayer = helper.getView(R.id.delFrameLayout);
        if (delLayer != null) {
            boolean showDel = HawkConfig.hotVodDelete && item != null && !TextUtils.isEmpty(item.id);
            delLayer.setVisibility(showDel ? View.VISIBLE : View.GONE);
        }

        ProgressBar pb = helper.getView(R.id.pbContinueProgress);
        if (pb != null) {
            int progress = 42;
            if (item != null && !TextUtils.isEmpty(item.tag)) {
                try {
                    progress = Math.max(8, Math.min(100, Integer.parseInt(item.tag)));
                } catch (NumberFormatException ignored) {
                }
            }
            pb.setProgress(progress);
            final ProgressBar pbRef = pb;
            pbRef.setProgressDrawable(androidx.core.content.ContextCompat.getDrawable(
                    mContext, helper.itemView.hasFocus()
                            ? R.drawable.bg_cinema_coral_bar_focus
                            : R.drawable.bg_cinema_coral_bar));
            helper.itemView.setOnFocusChangeListener((v, hasFocus) ->
                    pbRef.setProgressDrawable(androidx.core.content.ContextCompat.getDrawable(
                            mContext, hasFocus
                                    ? R.drawable.bg_cinema_coral_bar_focus
                                    : R.drawable.bg_cinema_coral_bar)));
        }

        ImageView thumb = helper.getView(R.id.ivContinueThumb);
        int w = AutoSizeUtils.mm2px(mContext, 48);
        int h = AutoSizeUtils.mm2px(mContext, 72);
        int r = AutoSizeUtils.dp2px(mContext, 10);
        String pic = item == null || item.pic == null ? "" : item.pic.trim();
        if (TextUtils.isEmpty(pic)) {
            thumb.setImageDrawable(ImgUtil.createImagePlaceholderDrawable(w, h, r));
        } else {
            ImgUtil.load(pic, thumb, r, w, h, name);
        }
    }
}
