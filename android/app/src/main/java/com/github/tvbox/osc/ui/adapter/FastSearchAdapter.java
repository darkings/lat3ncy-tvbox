package com.github.tvbox.osc.ui.adapter;

import android.text.TextUtils;
import android.util.Log;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;

import com.chad.library.adapter.base.BaseQuickAdapter;
import com.chad.library.adapter.base.BaseViewHolder;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.bean.Movie;
import com.github.tvbox.osc.bean.SourceBean;
import com.github.tvbox.osc.util.ImgUtil;
import com.github.tvbox.osc.util.PosterCardLayout;
import com.github.tvbox.osc.util.PosterMetaFormatter;
import com.github.tvbox.osc.util.QualityBadge;

import java.util.ArrayList;

import me.jessyan.autosize.utils.AutoSizeUtils;

/** 聚合搜索 5 列海报卡：底部黑渐变遮罩内嵌片名 + 来源名，左上角显示清晰度轻角标。 */
public class FastSearchAdapter extends BaseQuickAdapter<Movie.Video, BaseViewHolder> {
    private static final String TAG = "FastSearchAdapter";
    private static final int POSTER_WIDTH = 224;
    private static final int POSTER_HEIGHT = 336;

    public FastSearchAdapter() {
        super(R.layout.item_search, new ArrayList<>());
    }

    @Override
    protected void convert(BaseViewHolder helper, Movie.Video item) {
        com.github.tvbox.osc.util.MotionHelper.resetFocusScale(helper.itemView);
        PosterMetaFormatter.Meta meta = PosterMetaFormatter.forVideo(item);
        SourceBean source = item == null ? null : ApiConfig.get().getSource(item.sourceKey);
        String sourceName = source == null ? "来源" : source.getName();

        // 来源名下移至底部遮罩副标行，避免左上角与底部重复
        TextView siteBadge = helper.getView(R.id.tvSite);
        if (siteBadge != null) {
            siteBadge.setText("");
            siteBadge.setVisibility(View.GONE);
        }

        PosterCardLayout.apply(helper.itemView, meta);
        TextView noteView = helper.getView(R.id.tvNote);
        if (noteView != null) {
            noteView.setText(sourceName);
            noteView.setVisibility(View.VISIBLE);
        }
        helper.itemView.setSelected(false);
        helper.itemView.setContentDescription(meta.contentDescription + "，来源 " + sourceName);

        // 左上角清晰度角标：优先显示实测清晰度（异步查询，命中才显示）
        TextView qualityView = helper.getView(R.id.tvQuality);
        if (qualityView != null) {
            QualityBadge.bind(qualityView,
                    item == null ? "" : item.sourceKey,
                    item == null ? "" : item.name);
        }

        ImageView imageView = helper.getView(R.id.ivThumb);
        int width = AutoSizeUtils.mm2px(mContext, POSTER_WIDTH);
        int height = AutoSizeUtils.mm2px(mContext, POSTER_HEIGHT);
        int radius = AutoSizeUtils.dp2px(mContext, 14);
        String pic = item == null || item.pic == null ? "" : item.pic.trim();
        if (!TextUtils.isEmpty(pic)) {
            ImgUtil.load(pic, imageView, radius, width, height, meta.title);
        } else {
            Log.d(TAG, "empty image for item: " + meta.title);
            imageView.setImageDrawable(ImgUtil.createImagePlaceholderDrawable(width, height, radius));
        }
    }
}
