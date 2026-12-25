package com.github.tvbox.osc.ui.adapter;

import android.text.TextUtils;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import com.chad.library.adapter.base.BaseQuickAdapter;
import com.chad.library.adapter.base.BaseViewHolder;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.bean.SourceBean;
import com.github.tvbox.osc.bean.VodInfo;
import com.github.tvbox.osc.util.ImgUtil;
import com.github.tvbox.osc.util.PosterCardLayout;
import com.github.tvbox.osc.util.PosterMetaFormatter;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import me.jessyan.autosize.utils.AutoSizeUtils;

/** History cards use the shared poster hierarchy and a primary selected outline in edit mode. */
public class HistoryAdapter extends BaseQuickAdapter<VodInfo, BaseViewHolder> {
    private static final int POSTER_WIDTH = 90;
    private static final int POSTER_HEIGHT = 132;
    private final Set<String> selectedKeys = new HashSet<>();
    private boolean editMode;

    public HistoryAdapter() {
        super(R.layout.item_history_card, new ArrayList<VodInfo>());
    }

    public void setEditMode(boolean editMode) {
        this.editMode = editMode;
        if (!editMode) selectedKeys.clear();
        notifyDataSetChanged();
    }

    public boolean isEditMode() {
        return editMode;
    }

    public void toggleSelected(int position) {
        if (position < 0 || position >= getData().size()) return;
        String key = keyOf(getData().get(position));
        if (!selectedKeys.add(key)) selectedKeys.remove(key);
        notifyItemChanged(position);
    }

    public int getSelectedCount() {
        return selectedKeys.size();
    }

    public List<VodInfo> getSelectedItems() {
        List<VodInfo> result = new ArrayList<>();
        for (VodInfo item : getData()) {
            if (selectedKeys.contains(keyOf(item))) result.add(item);
        }
        return result;
    }

    public void clearSelection() {
        selectedKeys.clear();
        notifyDataSetChanged();
    }

    public String getItemKey(int position) {
        return position < 0 || position >= getData().size() ? null : keyOf(getData().get(position));
    }

    public int findPosition(String key) {
        if (key == null) return -1;
        for (int i = 0; i < getData().size(); i++) {
            if (key.equals(keyOf(getData().get(i)))) return i;
        }
        return -1;
    }

    private String keyOf(VodInfo item) {
        if (item == null) return "";
        return String.valueOf(item.sourceKey) + "\n" + String.valueOf(item.id);
    }

    @Override
    protected void convert(BaseViewHolder helper, VodInfo item) {
        com.github.tvbox.osc.util.MotionHelper.resetFocusScale(helper.itemView);
        boolean selected = editMode && selectedKeys.contains(keyOf(item));
        PosterMetaFormatter.Meta meta = PosterMetaFormatter.forVodInfo(item);

        helper.itemView.setContentDescription(selected
                ? meta.contentDescription + "，已选"
                : meta.contentDescription);
        View delOverlay = helper.getView(R.id.delFrameLayout);
        TextView selectionMark = helper.getView(R.id.selectionMark);
        if (editMode) {
            delOverlay.setVisibility(View.VISIBLE);
            delOverlay.setAlpha(selected ? 1.0f : 0.42f);
            selectionMark.setText(selected ? "✓ 已选" : "☐ 选择");
        } else {
            delOverlay.setVisibility(View.GONE);
            delOverlay.setAlpha(1.0f);
            selectionMark.setText("已选");
        }
        helper.getView(R.id.imageView).setVisibility(View.GONE);

        SourceBean source = item == null ? null : ApiConfig.get().getSource(item.sourceKey);
        TextView sourceView = helper.getView(R.id.tvYear);
        if (sourceView != null) {
            sourceView.setText("");
            sourceView.setVisibility(View.GONE);
        }
        helper.setVisible(R.id.tvLang, false);
        helper.setVisible(R.id.tvArea, false);
        helper.setVisible(R.id.tvActor, false);
        PosterCardLayout.apply(helper.itemView, meta);
        if (source != null && !TextUtils.isEmpty(source.getName())) {
            TextView noteView = helper.getView(R.id.tvNote);
            if (noteView != null) {
                CharSequence existing = noteView.getText();
                if (existing != null && existing.length() > 0) {
                    noteView.setText(existing + " · " + source.getName());
                } else {
                    noteView.setText(source.getName());
                }
                noteView.setVisibility(View.VISIBLE);
            }
        }

        final android.widget.ProgressBar pb = helper.getView(R.id.pbHistoryProgress);
        if (pb != null) {
            pb.setVisibility(View.VISIBLE);
            pb.setProgress(48);
            pb.setProgressDrawable(androidx.core.content.ContextCompat.getDrawable(
                    mContext, R.drawable.bg_cinema_coral_bar));
        }

        bindImage(helper.getView(R.id.ivThumb), item == null ? "" : item.pic, meta.title);
    }

    private void bindImage(ImageView imageView, String rawPic, String label) {
        int width = AutoSizeUtils.mm2px(mContext, POSTER_WIDTH);
        int height = AutoSizeUtils.mm2px(mContext, POSTER_HEIGHT);
        int radius = AutoSizeUtils.dp2px(mContext, 10);
        String pic = rawPic == null ? "" : rawPic.trim();
        imageView.setImageDrawable(ImgUtil.createImagePlaceholderDrawable(width, height, radius));
        if (!TextUtils.isEmpty(pic)) ImgUtil.load(pic, imageView, radius, width, height, label);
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
