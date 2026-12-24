package com.github.tvbox.osc.ui.adapter;

import android.view.View;
import android.widget.TextView;

import androidx.core.content.ContextCompat;

import com.chad.library.adapter.base.BaseQuickAdapter;
import com.chad.library.adapter.base.BaseViewHolder;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.bean.LiveChannelItem;

import java.util.ArrayList;

/** 双行直播频道卡适配器（台号+台名 + 副标 + 3柱均衡器，对齐原型 p08_live_channels.png）。 */
public class LiveChannelItemAdapter extends BaseQuickAdapter<LiveChannelItem, BaseViewHolder> {
    private int selectedChannelIndex = -1;
    private int focusedChannelIndex = -1;

    public LiveChannelItemAdapter() {
        super(R.layout.item_live_channel, new ArrayList<>());
    }

    @Override
    protected void convert(BaseViewHolder holder, LiveChannelItem item) {
        TextView tvChannelNum = holder.getView(R.id.tvChannelNum);
        TextView tvChannel = holder.getView(R.id.tvChannelName);
        TextView tvSub = holder.getView(R.id.tvChannelSub);
        View llEq = holder.getView(R.id.llChannelEq);
        View eq1 = holder.getView(R.id.eqBar1);
        View eq2 = holder.getView(R.id.eqBar2);
        View eq3 = holder.getView(R.id.eqBar3);

        tvChannelNum.setText(String.format("%s", item.getChannelNum()));
        tvChannel.setText(item.getChannelName());
        int sourceCount = item.getChannelUrls() == null ? 0 : item.getChannelUrls().size();
        if (tvSub != null) {
            if (item.getChannelIndex() == selectedChannelIndex) {
                tvSub.setText(sourceCount > 1 ? ("正在播放 · " + sourceCount + " 条线路") : "正在播放");
            } else {
                tvSub.setText(sourceCount > 1 ? (sourceCount + " 条线路可选") : "直播频道");
            }
        }

        int channelIndex = item.getChannelIndex();
        boolean selected = channelIndex == selectedChannelIndex;
        boolean focused = channelIndex == focusedChannelIndex;
        holder.itemView.setSelected(selected);
        holder.<View>getView(R.id.stateRail).setVisibility(selected || focused ? View.VISIBLE : View.INVISIBLE);

        if (llEq != null) {
            llEq.setVisibility(selected ? View.VISIBLE : View.INVISIBLE);
            int eqColor = ContextCompat.getColor(mContext, R.color.md3_primary);
            if (eq1 != null) eq1.setBackgroundColor(eqColor);
            if (eq2 != null) eq2.setBackgroundColor(eqColor);
            if (eq3 != null) eq3.setBackgroundColor(eqColor);
        }

        if (focused) {
            tvChannelNum.setTextColor(ContextCompat.getColor(mContext, R.color.ponyo_gold));
            tvChannel.setTextColor(ContextCompat.getColor(mContext, R.color.md3_on_surface));
            if (tvSub != null) tvSub.setTextColor(ContextCompat.getColor(mContext, R.color.md3_on_surface_variant));
        } else if (selected) {
            tvChannelNum.setTextColor(ContextCompat.getColor(mContext, R.color.ponyo_gold));
            tvChannel.setTextColor(ContextCompat.getColor(mContext, R.color.md3_primary));
            if (tvSub != null) tvSub.setTextColor(ContextCompat.getColor(mContext, R.color.md3_on_surface_variant));
        } else {
            tvChannelNum.setTextColor(ContextCompat.getColor(mContext, R.color.ponyo_gold));
            tvChannel.setTextColor(ContextCompat.getColor(mContext, R.color.md3_on_surface));
            if (tvSub != null) tvSub.setTextColor(ContextCompat.getColor(mContext, R.color.md3_on_surface_variant));
        }
    }

    public void setSelectedChannelIndex(int selectedChannelIndex) {
        if (selectedChannelIndex == this.selectedChannelIndex) return;
        int preSelectedChannelIndex = this.selectedChannelIndex;
        this.selectedChannelIndex = selectedChannelIndex;
        notifyItemByChannelIndex(preSelectedChannelIndex);
        notifyItemByChannelIndex(this.selectedChannelIndex);
    }

    public void setFocusedChannelIndex(int focusedChannelIndex) {
        if (focusedChannelIndex == this.focusedChannelIndex) return;
        int preFocusedChannelIndex = this.focusedChannelIndex;
        this.focusedChannelIndex = focusedChannelIndex;
        notifyItemByChannelIndex(preFocusedChannelIndex);
        notifyItemByChannelIndex(this.focusedChannelIndex);
        if (this.focusedChannelIndex == -1) notifyItemByChannelIndex(this.selectedChannelIndex);
    }

    private void notifyItemByChannelIndex(int channelIndex) {
        for (int position = 0; position < getData().size(); position++) {
            if (getData().get(position).getChannelIndex() == channelIndex) {
                notifyItemChanged(position);
                return;
            }
        }
    }
}
