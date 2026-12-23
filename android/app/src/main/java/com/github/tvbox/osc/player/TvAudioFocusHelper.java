package com.github.tvbox.osc.player;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;

/** API 19+ compatible AudioFocus wrapper for TV VOD & Live playback. */
public final class TvAudioFocusHelper {

    public interface Listener {
        void onPauseForAudioFocus();

        void onResumeForAudioFocus();

        void onDuckVolume(boolean duck);
    }

    private final AudioManager audioManager;
    private final Listener listener;
    private AudioFocusRequest focusRequest;
    private boolean hasFocus;
    private boolean pausedByFocusLoss;

    private final AudioManager.OnAudioFocusChangeListener changeListener =
            new AudioManager.OnAudioFocusChangeListener() {
                @Override
                public void onAudioFocusChange(int focusChange) {
                    if (listener == null) return;
                    switch (focusChange) {
                        case AudioManager.AUDIOFOCUS_LOSS:
                            hasFocus = false;
                            pausedByFocusLoss = false;
                            listener.onPauseForAudioFocus();
                            break;
                        case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
                            pausedByFocusLoss = true;
                            listener.onPauseForAudioFocus();
                            break;
                        case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                            listener.onDuckVolume(true);
                            break;
                        case AudioManager.AUDIOFOCUS_GAIN:
                            hasFocus = true;
                            listener.onDuckVolume(false);
                            if (pausedByFocusLoss) {
                                pausedByFocusLoss = false;
                                listener.onResumeForAudioFocus();
                            }
                            break;
                        default:
                            break;
                    }
                }
            };

    public TvAudioFocusHelper(Context context, Listener listener) {
        Context appCtx = context == null ? null : context.getApplicationContext();
        this.audioManager = appCtx == null ? null : (AudioManager) appCtx.getSystemService(Context.AUDIO_SERVICE);
        this.listener = listener;
    }

    public boolean requestFocus() {
        if (audioManager == null) return false;
        if (hasFocus) return true;
        int result;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (focusRequest == null) {
                AudioAttributes attrs = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build();
                focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(attrs)
                        .setOnAudioFocusChangeListener(changeListener)
                        .build();
            }
            result = audioManager.requestAudioFocus(focusRequest);
        } else {
            result = audioManager.requestAudioFocus(
                    changeListener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN);
        }
        hasFocus = (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED);
        return hasFocus;
    }

    public void abandonFocus() {
        if (audioManager == null) return;
        pausedByFocusLoss = false;
        if (!hasFocus && focusRequest == null) return;
        hasFocus = false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && focusRequest != null) {
            audioManager.abandonAudioFocusRequest(focusRequest);
        } else {
            audioManager.abandonAudioFocus(changeListener);
        }
    }
}
