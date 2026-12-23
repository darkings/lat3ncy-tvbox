package xyz.doikki.videoplayer.exo;

import androidx.annotation.NonNull;

import com.google.android.exoplayer2.C;
import com.google.android.exoplayer2.upstream.DefaultLoadErrorHandlingPolicy;
import com.google.android.exoplayer2.upstream.LoadErrorHandlingPolicy;

import java.io.IOException;

/**
 * 自定义HLS错误处理策略，跳过坏的切片继续播放
 */
public class HlsErrorHandlingPolicy extends DefaultLoadErrorHandlingPolicy {

    private static final int MAX_RETRIES = 5;
    private static final long BASE_RETRY_DELAY_MS = 1000L;
    private static final long MAX_RETRY_DELAY_MS = 4000L;

    public HlsErrorHandlingPolicy() {
        super();
    }

    public static long computeRetryDelayMs(int errorCount) {
        int shift = Math.max(0, Math.min(errorCount - 1, 3));
        return Math.min(BASE_RETRY_DELAY_MS * (1L << shift), MAX_RETRY_DELAY_MS);
    }

    @Override
    public long getRetryDelayMsFor(@NonNull LoadErrorHandlingPolicy.LoadErrorInfo loadErrorInfo) {
        if (isChunkError(loadErrorInfo)) {
            return computeRetryDelayMs(loadErrorInfo.errorCount);
        }
        return super.getRetryDelayMsFor(loadErrorInfo);
    }

    @Override
    public int getMinimumLoadableRetryCount(int dataType) {
        if (dataType == C.DATA_TYPE_MEDIA) {
            return MAX_RETRIES;
        }
        return super.getMinimumLoadableRetryCount(dataType);
    }

    @Override
    public LoadErrorHandlingPolicy.FallbackSelection getFallbackSelectionFor(
            @NonNull FallbackOptions fallbackOptions,
            @NonNull LoadErrorInfo loadErrorInfo) {
        // 交由默认策略执行 track/location 降级，返回 null 会直接触发 onPlayerError 中断播放
        return super.getFallbackSelectionFor(fallbackOptions, loadErrorInfo);
    }

    /**
     * 判断是否是切片错误
     */
    private boolean isChunkError(@NonNull LoadErrorInfo loadErrorInfo) {
        // 检查是否是IO异常（网络错误、404等）
        Throwable error = loadErrorInfo.exception;
        return error instanceof IOException;
    }
}
