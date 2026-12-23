package com.github.tvbox.osc.ui.adapter;

import android.view.View;
import android.widget.TextView;

import com.chad.library.adapter.base.BaseQuickAdapter;
import com.chad.library.adapter.base.BaseViewHolder;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.bean.VodInfo;
import com.owen.tvrecyclerview.widget.V7GridLayoutManager;

import java.util.ArrayList;

/**
 * @author pj567
 * @date :2020/12/22
 * @description:
 */
public class SeriesAdapter extends BaseQuickAdapter<VodInfo.VodSeries, BaseViewHolder> {
    private V7GridLayoutManager mGridLayoutManager;
    private int firstRowNextFocusUpId = R.id.mGridViewFlag;

    public SeriesAdapter(V7GridLayoutManager gridLayoutManager) {
        super(R.layout.item_series, new ArrayList<>());
        this.mGridLayoutManager = gridLayoutManager;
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
        stateRail.setVisibility(item.selected ? View.VISIBLE : View.INVISIBLE);
        helper.setText(R.id.tvSeries, item.name);

        int spanCount = mGridLayoutManager != null ? Math.max(1, mGridLayoutManager.getSpanCount()) : 1;
        int position = helper.getLayoutPosition();
        if (position >= 0 && position < spanCount) {
            helper.itemView.setNextFocusUpId(firstRowNextFocusUpId);
        } else {
            helper.itemView.setNextFocusUpId(View.NO_ID);
        }
    }
}
