package com.github.tvbox.osc.ui.adapter;

import android.view.View;
import android.widget.TextView;

import com.chad.library.adapter.base.BaseQuickAdapter;
import com.chad.library.adapter.base.BaseViewHolder;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.bean.MovieSort;

import java.util.ArrayList;

/** 首页导航适配器：遵循唯一焦点法则（聚焦=暖白胶囊黑字；已选未聚焦=纯白字+珊瑚细线）。 */
public class SortAdapter extends BaseQuickAdapter<MovieSort.SortData, BaseViewHolder> {
    public SortAdapter() {
        super(R.layout.item_home_sort, new ArrayList<>());
    }

    @Override
    protected void convert(BaseViewHolder helper, MovieSort.SortData item) {
        TextView title = helper.getView(R.id.tvTitle);
        boolean focused = helper.itemView.isFocused();
        boolean selected = item.select;
        boolean active = selected || focused;
        title.setText(item.name);
        title.getPaint().setFakeBoldText(selected);
        title.setTextColor(active
                ? mContext.getResources().getColor(R.color.md3_on_surface)
                : 0x9EFFFFFF);
        View bar = helper.getView(R.id.sortSelectedBar);
        if (bar != null) {
            bar.setVisibility(active ? View.VISIBLE : View.INVISIBLE);
        }
        helper.itemView.setSelected(selected);
    }

    /** 更新当前分类的已选态，不抢占 RecyclerView 焦点。 */
    public void setSelectedPosition(int position) {
        for (int i = 0; i < getData().size(); i++) {
            MovieSort.SortData item = getData().get(i);
            boolean selected = i == position;
            if (item.select != selected) {
                item.select = selected;
                notifyItemChanged(i);
            }
        }
    }
}
