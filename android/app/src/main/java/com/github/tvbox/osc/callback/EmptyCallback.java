package com.github.tvbox.osc.callback;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.TextView;

import com.github.tvbox.osc.R;
import com.kingja.loadsir.callback.Callback;

import java.util.WeakHashMap;

/**
 * 统一空状态组件：title / body / primaryAction / secondaryAction，
 * 页面通过 bind() 传入文案与动作；未绑定页面保持默认“暂无内容 / 返回”。
 */
public class EmptyCallback extends Callback {

    public interface EmptyActionListener {
        void onPrimary();

        void onSecondary();
    }

    private static final WeakHashMap<Context, EmptyState> STATES = new WeakHashMap<>();
    private static final WeakHashMap<Context, EmptyActionListener> ACTIONS = new WeakHashMap<>();

    private static class EmptyState {
        String title;
        String body;
        String primaryAction;
        String secondaryAction;
    }

    public static void bind(Context context, String title, String body, String primaryAction,
                            String secondaryAction, EmptyActionListener listener) {
        Context owner = unwrapOwner(context);
        EmptyState state = new EmptyState();
        state.title = title;
        state.body = body;
        state.primaryAction = primaryAction;
        state.secondaryAction = secondaryAction;
        STATES.put(owner, state);
        if (listener != null) {
            ACTIONS.put(owner, listener);
        }
    }

    public static void unbind(Context context) {
        if (context == null) {
            return;
        }
        Context owner = unwrapOwner(context);
        STATES.remove(owner);
        STATES.remove(context);
        ACTIONS.remove(owner);
        ACTIONS.remove(context);
    }

    @Override
    protected int onCreateView() {
        return R.layout.loadsir_empty_layout;
    }

    private static Context unwrapOwner(Context context) {
        Context current = context;
        while (current instanceof ContextWrapper) {
            if (current instanceof Activity) {
                return current;
            }
            Context base = ((ContextWrapper) current).getBaseContext();
            if (base == current) {
                break;
            }
            current = base;
        }
        return context;
    }

    @Override
    protected void onViewCreate(Context context, View view) {
        super.onViewCreate(context, view);

        // LoadSir's full-screen wrapper must not consume DPAD focus before
        // the empty-state actions become reachable.
        view.setFocusable(false);
        view.setFocusableInTouchMode(false);
        view.setClickable(false);
        if (view instanceof ViewGroup) {
            ((ViewGroup) view).setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
        }
        ViewParent parent = view.getParent();
        if (parent instanceof View) {
            View parentView = (View) parent;
            parentView.setFocusable(false);
            parentView.setFocusableInTouchMode(false);
            parentView.setClickable(false);
            if (parentView instanceof ViewGroup) {
                ((ViewGroup) parentView).setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
            }
        }

        Context owner = unwrapOwner(context);
        final EmptyState state = STATES.get(owner) != null ? STATES.get(owner) : STATES.get(context);
        final EmptyActionListener listener = ACTIONS.get(owner) != null ? ACTIONS.get(owner) : ACTIONS.get(context);

        TextView tvTitle = view.findViewById(R.id.tvEmptyTitle);
        TextView tvBody = view.findViewById(R.id.tvEmptyBody);
        TextView btnPrimary = view.findViewById(R.id.btnEmptyPrimary);
        TextView btnSecondary = view.findViewById(R.id.btnEmptySecondary);

        if (state != null) {
            tvTitle.setText(state.title);
            tvBody.setText(state.body);
            btnPrimary.setText(state.primaryAction);
            if (state.secondaryAction != null && !state.secondaryAction.trim().isEmpty()) {
                btnSecondary.setVisibility(View.VISIBLE);
                btnSecondary.setText(state.secondaryAction);
            } else {
                btnSecondary.setVisibility(View.GONE);
            }
        }

        btnPrimary.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (listener != null) {
                    listener.onPrimary();
                } else if (v.getContext() instanceof Activity) {
                    ((Activity) v.getContext()).onBackPressed();
                }
            }
        });
        btnSecondary.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (listener != null) {
                    listener.onSecondary();
                }
            }
        });

        btnPrimary.setNextFocusRightId(R.id.btnEmptySecondary);
        btnSecondary.setNextFocusLeftId(R.id.btnEmptyPrimary);
        btnPrimary.post(new Runnable() {
            @Override
            public void run() {
                if (btnPrimary.getVisibility() == View.VISIBLE) {
                    btnPrimary.requestFocus();
                }
            }
        });
    }
}
