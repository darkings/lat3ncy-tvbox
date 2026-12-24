package com.github.tvbox.osc.util;

import android.text.TextUtils;
import android.view.View;
import android.widget.TextView;

import com.github.tvbox.osc.R;

/** Shared layout behavior for clean below-poster cards (zero dark scrim covering artwork). */
public final class PosterCardLayout {
    private PosterCardLayout() {
    }

    /** Bind the shared title and subtitle hierarchy cleanly below the poster. */
    public static void apply(View card, PosterMetaFormatter.Meta meta) {
        if (card == null || meta == null) return;

        TextView title = card.findViewById(R.id.tvName);
        TextView subtitle = card.findViewById(R.id.tvNote);
        if (title != null) title.setText(meta.title);
        if (subtitle != null) {
            subtitle.setText(meta.subtitle);
            subtitle.setVisibility(TextUtils.isEmpty(meta.subtitle) ? View.GONE : View.VISIBLE);
        }
    }
}
