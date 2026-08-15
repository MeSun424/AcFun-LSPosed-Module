package com.acfan.purify;

import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic retry classification and finite exponential backoff for transient
 * download failures.
 *
 * <p>Pure JVM (no Android dependency) so the classification and backoff math can be
 * exercised in a standalone test harness. Only clear-cut transient conditions are
 * retried: network timeouts/resets/refuses/aborts, DNS failures, HTTP 408/425/429 and
 * 5xx. Everything else is treated as permanent so malformed media, auth/permission
 * errors, 404/410, storage/MediaStore failures and invalid decryption data fail
 * immediately, matching today's behavior.
 */
final class RetryPolicy {
    /** Number of automatic retry attempts after the first failure before the task fails. */
    static final int MAX_RETRY_ATTEMPTS = 4;
    /** Base backoff for the first retry (5 s), doubling per attempt. */
    static final long BASE_DELAY_MS = 5_000L;
    /** Upper bound on a single retry delay (10 min). */
    static final long MAX_DELAY_MS = 10L * 60L * 1000L;
    /** +/- jitter window applied to the deterministic base delay. */
    static final long JITTER_MS = 1_000L;

    private static final Pattern HTTP_STATUS = Pattern.compile("HTTP\\s+(\\d{3})");

    private RetryPolicy() {
    }

    /**
     * Whether {@code failure} should be retried automatically. Walks the cause chain so
     * wrapped crypto/network errors are still classified; permanent conditions anywhere
     * in the chain win.
     */
    static boolean isRetryable(Throwable failure) {
        if (failure == null) return false;
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (isPermanentThrowable(t)) return false;
        }
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (isRetryableException(t)) return true;
        }
        String message = messageOf(failure);
        if (isPermanentMessage(message)) return false;
        int code = httpStatus(message);
        if (code > 0) return isRetryableHttpCode(code);
        return isRetryableMessage(message);
    }

    /** Message-only classification, used by tests and diagnostics. */
    static boolean isRetryable(String message) {
        if (message == null || message.isEmpty()) return false;
        if (isPermanentMessage(message)) return false;
        int code = httpStatus(message);
        if (code > 0) return isRetryableHttpCode(code);
        return isRetryableMessage(message);
    }

    /** Whether the failure message is a known permanent (non-retryable) condition. */
    static boolean isPermanent(String message) {
        if (message == null || message.isEmpty()) return false;
        if (isPermanentMessage(message)) return true;
        int code = httpStatus(message);
        return code > 0 && !isRetryableHttpCode(code);
    }

    static int maxRetryAttempts() {
        return MAX_RETRY_ATTEMPTS;
    }

    /** Deterministic (no jitter) backoff for the given 1-based attempt number. */
    static long baseDelayForAttempt(int attempt) {
        if (attempt <= 0) attempt = 1;
        long delay = BASE_DELAY_MS;
        for (int i = 1; i < attempt && delay < MAX_DELAY_MS; i++) {
            delay = Math.min(MAX_DELAY_MS, delay * 2);
        }
        return delay;
    }

    /** Backoff with +/- {@link #JITTER_MS} jitter, clamped to the policy bounds. */
    static long delayForAttempt(int attempt) {
        long base = baseDelayForAttempt(attempt);
        long jitter = ThreadLocalRandom.current().nextLong(-JITTER_MS, JITTER_MS + 1L);
        long delay = base + jitter;
        if (delay < 500L) delay = 500L;
        if (delay > MAX_DELAY_MS) delay = MAX_DELAY_MS;
        return delay;
    }

    /** Concise Chinese duration, e.g. {@code "5 秒"}, {@code "1 分钟"}, {@code "3 分 20 秒"}. */
    static String formatDelay(long ms) {
        long seconds = Math.max(1L, (ms + 999L) / 1000L);
        if (seconds < 60L) return seconds + " 秒";
        long minutes = seconds / 60L;
        long remSeconds = seconds % 60L;
        if (minutes < 60L) {
            if (remSeconds == 0L) return minutes + " 分钟";
            return minutes + " 分 " + remSeconds + " 秒";
        }
        long hours = minutes / 60L;
        long remMinutes = minutes % 60L;
        if (remMinutes == 0L) return hours + " 小时";
        return hours + " 小时 " + remMinutes + " 分";
    }

    static boolean isRetryableHttpCode(int code) {
        return code == 408 || code == 425 || code == 429
                || (code >= 500 && code <= 599);
    }

    private static boolean isRetryableException(Throwable t) {
        return t instanceof SocketTimeoutException
                || t instanceof InterruptedIOException
                || t instanceof UnknownHostException
                || t instanceof ConnectException
                || t instanceof NoRouteToHostException
                || t instanceof SocketException;
    }

    private static boolean isPermanentThrowable(Throwable t) {
        return t instanceof javax.crypto.BadPaddingException
                || t instanceof javax.crypto.IllegalBlockSizeException
                || t instanceof javax.crypto.AEADBadTagException;
    }

    private static int httpStatus(String message) {
        if (message == null) return -1;
        Matcher m = HTTP_STATUS.matcher(message);
        if (!m.find()) return -1;
        try {
            return Integer.parseInt(m.group(1));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** Chinese and storage/format conditions that retrying can never fix. */
    private static boolean isPermanentMessage(String message) {
        if (message == null) return false;
        String m = message.toLowerCase(Locale.US);
        // malformed / unsupported playlist, format, encryption or live streams
        return containsAny(m,
                "响应不是 hls 清单", "暂不支持直播流下载", "hls 清单没有视频分片",
                "hls 分片数量异常", "不支持的 hls 加密方式", "暂不支持 fmp4 初始化分片",
                "主清单没有可用码率", "响应超过大小限制",
                // invalid key / decryption data
                "aes-128 密钥长度不是 16 字节", "hls iv 过长", "hls iv 格式错误",
                "解密失败", "badpadding", "illegalblocksize",
                // storage / MediaStore / write failures
                "写入下载文件失败", "无法写入下载文件", "系统下载目录",
                "无法创建任务目录", "无法创建临时目录",
                // empty or unreadable content (not a retryable transient condition)
                "合并后文件为空", "下载文件为空", "分片内容为空");
    }

    /** Network/DNS/transient I/O conditions that are safe to retry. */
    private static boolean isRetryableMessage(String message) {
        if (message == null) return false;
        String m = message.toLowerCase(Locale.US);
        return containsAny(m,
                "timed out", "timeout",
                "connection reset", "connection refused", "connection aborted",
                "connection closed", "socket closed",
                "broken pipe", "software caused connection abort",
                "unable to resolve host", "could not resolve host", "unknownhost",
                "network is unreachable", "no route to host",
                "host is down", "failed to connect", "connect failed",
                "unexpected end of stream", "unexpected end of input",
                "unexpected end of file", "premature end", "premature eof",
                "end of stream at", "remote host closed connection");
    }

    private static boolean containsAny(String text, String... needles) {
        for (String needle : needles) {
            if (text.contains(needle)) return true;
        }
        return false;
    }

    private static String messageOf(Throwable t) {
        String value = t.getMessage();
        return value == null || value.isEmpty() ? t.getClass().getSimpleName() : value;
    }
}
