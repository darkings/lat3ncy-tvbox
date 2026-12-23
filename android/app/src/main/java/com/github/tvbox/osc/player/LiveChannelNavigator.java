package com.github.tvbox.osc.player;

/** Pure-Java helpers for numeric TV channel preview formatting and indexing. */
public final class LiveChannelNavigator {
    private LiveChannelNavigator() {
    }

    public static String formatNumericPreview(int channelNumber, String channelName) {
        String num = Integer.toString(Math.max(0, channelNumber));
        if (channelName == null || channelName.trim().isEmpty()) {
            return num;
        }
        return num + " · " + channelName.trim();
    }
}
