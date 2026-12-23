package com.github.tvbox.osc.ui.adapter;

import com.chad.library.adapter.base.BaseQuickAdapter;
import com.chad.library.adapter.base.BaseViewHolder;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.bean.Movie;
import com.github.tvbox.osc.util.VodPlayData;

import java.util.ArrayList;

/**
 * @author pj567
 * @date :2020/12/23
 * @description:
 */
public class QuickSearchAdapter extends BaseQuickAdapter<Movie.Video, BaseViewHolder> {
    public QuickSearchAdapter() {
        super(R.layout.item_quick_search_lite, new ArrayList<>());
    }

    @Override
    protected void convert(BaseViewHolder helper, Movie.Video item) {
        // lite
        String sourceName = VodPlayData.getSourceName(item == null ? null : item.sourceKey);
        String name = item == null || item.name == null ? "" : item.name.trim();
        String type = item == null || item.type == null ? "" : item.type.trim();
        String note = item == null || item.note == null ? "" : item.note.trim();
        StringBuilder label = new StringBuilder();
        for (String part : new String[]{sourceName, name, type, note}) {
            if (part != null && !part.trim().isEmpty()) {
                if (label.length() > 0) label.append(" · ");
                label.append(part.trim());
            }
        }
        helper.setText(R.id.tvName, label.toString());
        boolean valid = VodPlayData.isValidSearchVideo(item);
        helper.itemView.setAlpha(valid ? 1f : 0.45f);
        helper.itemView.setEnabled(valid);
    }
}