package com.github.tvbox.osc.ui.adapter;

import android.view.View;
import android.widget.TextView;

import com.chad.library.adapter.base.BaseQuickAdapter;
import com.chad.library.adapter.base.BaseViewHolder;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.bean.MovieSort;

import java.util.ArrayList;

/** 首页真实来源分类的 TV 横向导航适配器（底珊瑚下划线 + 暖白唯一焦点）。 */
public class SortAdapter extends BaseQuickAdapter<MovieSort.SortData, BaseViewHolder> {
    public SortAdapter() {
        super(R.layout.item_home_sort, new ArrayList<>());
    }

    @Override
    protected void convert(BaseViewHolder helper, MovieSort.SortData item) {
        TextView title = helper.getView(R.id.tvTitle);
        title.setText(item.name);
        title.getPaint().setFakeBoldText(item.select);
        View bar = helper.getView(R.id.sortSelectedBar);
        if (bar != null) {
            bar.setVisibility(item.select && !helper.itemView.isFocused() ? View.VISIBLE : View.INVISIBLE);
        }
        helper.itemView.setSelected(item.select);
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
