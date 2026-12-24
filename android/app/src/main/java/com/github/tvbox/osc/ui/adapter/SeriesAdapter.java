package com.github.tvbox.osc.ui.adapter;

import android.view.View;
import android.widget.TextView;

import androidx.recyclerview.widget.RecyclerView;

import com.chad.library.adapter.base.BaseQuickAdapter;
import com.chad.library.adapter.base.BaseViewHolder;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.bean.VodInfo;
import com.owen.tvrecyclerview.widget.V7GridLayoutManager;

import java.util.ArrayList;

/** 详情页选集轨道适配器（同时兼容横向单行 LinearLayoutManager 与旧网格布局）。 */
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
        TextView tvSeries = helper.getView(R.id.tvSeries);
        View stateRail = helper.getView(R.id.stateRail);
        helper.itemView.setSelected(item.selected);
        helper.itemView.setActivated(false);
        if (stateRail != null) {
            stateRail.setVisibility(item.selected && !helper.itemView.hasFocus() ? View.VISIBLE : View.INVISIBLE);
            helper.itemView.setOnFocusChangeListener((v, hasFocus) ->
                    stateRail.setVisibility(v.isSelected() && !hasFocus ? View.VISIBLE : View.INVISIBLE));
        }
        helper.setText(R.id.tvSeries, item.name);

        if (mLayoutManager instanceof V7GridLayoutManager) {
            int spanCount = Math.max(1, ((V7GridLayoutManager) mLayoutManager).getSpanCount());
            int position = helper.getLayoutPosition();
            if (position >= 0 && position < spanCount) {
                helper.itemView.setNextFocusUpId(firstRowNextFocusUpId);
            } else {
                helper.itemView.setNextFocusUpId(View.NO_ID);
            }
        } else {
            // Horizontal single-row episode rail: every item is in the first row.
            helper.itemView.setNextFocusUpId(firstRowNextFocusUpId);
        }
    }
}
