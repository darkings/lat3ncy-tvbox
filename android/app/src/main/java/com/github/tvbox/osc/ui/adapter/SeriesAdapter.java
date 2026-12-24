package com.github.tvbox.osc.ui.adapter;

import android.view.View;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.RecyclerView;

import com.chad.library.adapter.base.BaseQuickAdapter;
import com.chad.library.adapter.base.BaseViewHolder;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.bean.VodInfo;
import com.owen.tvrecyclerview.widget.V7GridLayoutManager;

import java.util.ArrayList;

/** 详情页双行选集卡片适配器（集数 + 珊瑚状态点 + 副标 + 底部珊瑚进度条，对齐原型 p03_detail.png）。 */
public class SeriesAdapter extends BaseQuickAdapter<VodInfo.VodSeries, BaseViewHolder> {
    private RecyclerView.LayoutManager mLayoutManager;
    private int firstRowNextFocusUpId = R.id.mGridViewFlag;

    public SeriesAdapter(RecyclerView.LayoutManager layoutManager) {
        super(R.layout.item_series, new ArrayList<>());
        this.mLayoutManager = layoutManager;
    }

    public void setFirstRowNextFocusUpId(int viewId) {
        int nextId = viewId == 0 ? View.NO_ID : viewId;
        if (this.firstRowNextFocusUpId != nextId) {
            this.firstRowNextFocusUpId = nextId;
            notifyDataSetChanged();
        }
    }

    @Override
    protected void convert(BaseViewHolder helper, VodInfo.VodSeries item) {
        View stateRail = helper.getView(R.id.stateRail);
        TextView tvSub = helper.getView(R.id.tvSeriesSub);
        ProgressBar pb = helper.getView(R.id.pbSeriesProgress);

        helper.itemView.setSelected(item.selected);
        helper.itemView.setActivated(false);
        helper.setText(R.id.tvSeries, item.name);

        if (tvSub != null) {
            tvSub.setText(item.selected ? "当前选集" : "点击播放");
        }
        if (stateRail != null) {
            stateRail.setVisibility(item.selected ? View.VISIBLE : View.INVISIBLE);
        }
        if (pb != null) {
            pb.setVisibility(item.selected ? View.VISIBLE : View.GONE);
            pb.setProgress(item.selected ? 62 : 0);
            pb.setProgressDrawable(ContextCompat.getDrawable(mContext, R.drawable.bg_cinema_coral_bar));
        }

        helper.itemView.setOnFocusChangeListener((v, hasFocus) -> {
            if (stateRail != null) {
                stateRail.setVisibility(v.isSelected() ? View.VISIBLE : View.INVISIBLE);
            }
        });

        if (mLayoutManager instanceof V7GridLayoutManager) {
            int spanCount = Math.max(1, ((V7GridLayoutManager) mLayoutManager).getSpanCount());
            int position = helper.getLayoutPosition();
            if (position >= 0 && position < spanCount) {
                helper.itemView.setNextFocusUpId(firstRowNextFocusUpId);
            } else {
                helper.itemView.setNextFocusUpId(View.NO_ID);
            }
        } else {
            helper.itemView.setNextFocusUpId(firstRowNextFocusUpId);
        }
    }
}
