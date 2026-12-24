package com.github.tvbox.osc.ui.adapter;

import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import com.chad.library.adapter.base.BaseQuickAdapter;
import com.chad.library.adapter.base.BaseViewHolder;
import com.github.tvbox.osc.R;

import java.util.ArrayList;

/** 顶部横向源筛选胶囊适配器（对齐原型 p05_search_results.png）。 */
public class FastListAdapter extends BaseQuickAdapter<String, BaseViewHolder> {
    private String selectedName = "\u5168\u90e8";

    public FastListAdapter() {
        super(R.layout.item_fast_source_pill, new ArrayList<>());
    }

    @Override
    protected void convert(BaseViewHolder helper, String item) {
        helper.setText(R.id.tvName, item);
        updateSelection(helper.itemView, item);
    }

    public void setSelectedName(String selectedName) {
        this.selectedName = TextUtils.isEmpty(selectedName) ? "\u5168\u90e8" : selectedName;
    }

    public void refreshVisibleSelection(ViewGroup parent) {
        if (parent == null) return;
        for (int i = 0; i < parent.getChildCount(); i++) {
            View child = parent.getChildAt(i);
            TextView textView = child.findViewById(R.id.tvName);
            if (textView != null) {
                updateSelection(child, textView.getText().toString());
            }
        }
    }

    private void updateSelection(View itemView, String item) {
        if (itemView == null) return;
        boolean selected = TextUtils.equals(item, selectedName);
        itemView.setActivated(selected);
        itemView.setSelected(selected);
    }
}
