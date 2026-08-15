package com.acfan.purify;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import javax.crypto.Cipher;
import javax.crypto.CipherInputStream;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Module-owned persistent download backend.
 *
 * <p>Exactly two worker slots plus an unbounded durable FIFO queue. Every task is persisted
 * before scheduling. HLS and direct downloads write into a visible {@code Download/AcFan}
 * MediaStore row and keep a durable byte/segment checkpoint so interrupted runs resume.
 */
final class DownloadEngine {
    interface Listener {
        /** Called when task state or progress changed. {@code message} is an optional UI message. */
        void onEngineChanged(String message, boolean force);

        /** Called when no queued/running worker remains; paused tasks stay durable. */
        void onEngineIdle();

        /** Whether the host may surface notifications (POST_NOTIFICATIONS granted). */
        boolean isNotificationsEnabled();
    }

    private static final String TAG = "AcFanDownload";
    private static final int MAX_WORKERS = 2;
    private static final long DIRECT_SYNC_BYTES = 2L * 1024L * 1024L; // checkpoint every ~2 MiB
    private static final long DIRECT_SYNC_MS = 3000L;
    private static final int MAX_PLAYLIST_BYTES = 4 * 1024 * 1024;
    private static final int MAX_SEGMENTS = 20_000;
    private static final int MAX_KEY_BYTES = 64 * 1024;
    private static final String USER_AGENT =
            "Mozilla/5.0 (Linux; Android 16) AppleWebKit/537.36";
    private static final String REFERER = "https://acapp.sexbar.site/";
    private static final String PARTIAL_MIME = "application/octet-stream";
    private static final long SHUTDOWN_DRAIN_MS = 6000L;

    private static volatile DownloadEngine current;

    private final Context context;
    private final ContentResolver resolver;
    private final DownloadStore store;
    private final Object lock = new Object();
    private final LinkedHashMap<Long, DownloadTask> tasks = new LinkedHashMap<>();
    private final ArrayDeque<Long> queue = new ArrayDeque<>();
    private final ExecutorService pool;
    private final ScheduledExecutorService scheduler;
    private final PowerManager.WakeLock wakeLock;

    private volatile Listener listener;
    private boolean started;
    private int activeWorkers;
    private boolean wakeLockHeld;
    private boolean shuttingDown;
    private File cacheDir;

    DownloadEngine(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.resolver = this.context.getContentResolver();
        this.store = new DownloadStore(context);
        this.listener = listener;
        this.pool = Executors.newFixedThreadPool(MAX_WORKERS, r -> {
            Thread t = new Thread(r, "acfan-download");
            t.setDaemon(true);
            return t;
        });
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "acfan-retry");
            t.setDaemon(true);
            return t;
        });
        PowerManager pm = (PowerManager) this.context.getSystemService(Context.POWER_SERVICE);
        this.wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "acfan:download");
        this.wakeLock.setReferenceCounted(false);
        DownloadEngine old = current;
        current = this;
        if (old != null) old.awaitDrained();
    }

    // ---------------------------------------------------------------- lifecycle

    /** Loads the durable task set once; converts stale running tasks back to queued. */
    void restore() {
        synchronized (lock) {
            if (started) return;
            started = true;
            List<DownloadTask> loaded = store.loadAll();
            loaded.sort((a, b) -> {
                int c = Long.compare(a.createdAt, b.createdAt);
                return c != 0 ? c : Long.compare(a.id, b.id);
            });
            long now = System.currentTimeMillis();
            for (DownloadTask t : loaded) {
                t.stopRequested = DownloadTask.STOP_NONE;
                if (DownloadContract.STATE_RUNNING.equals(t.state)) {
                    t.state = DownloadContract.STATE_QUEUED;
                    t.detail = "等待下载";
                    t.updatedAt = now;
                    saveLocked(t);
                }
                if (DownloadContract.STATE_QUEUED.equals(t.state)
                        || DownloadContract.STATE_PAUSED.equals(t.state)) {
                    validatePartial(t);
                }
                tasks.put(t.id, t);
            }
            queue.clear();
            for (DownloadTask t : loaded) {
                if (DownloadContract.STATE_QUEUED.equals(t.state)) {
                    if (t.nextRetryAt != 0) {
                        if (t.nextRetryAt > now) {
                            long remaining = t.nextRetryAt - now;
                            t.detail = "下载失败，约 "
                                    + RetryPolicy.formatDelay(remaining) + "后自动重试";
                            t.updatedAt = now;
                            saveLocked(t);
                            scheduleRetryLocked(t.id, remaining);
                        } else {
                            // Retry already due: requeue immediately.
                            t.nextRetryAt = 0;
                            t.detail = "正在重试下载";
                            t.updatedAt = now;
                            saveLocked(t);
                            queue.addLast(t.id);
                        }
                    } else {
                        queue.addLast(t.id);
                    }
                }
            }
            cleanCacheDir();
            publishLocked(null, true);
            pumpLocked();
        }
    }

    void shutdown() {
        synchronized (lock) {
            shuttingDown = true;
            lock.notifyAll();
        }
        pool.shutdownNow();
        scheduler.shutdownNow();
        synchronized (lock) {
            long deadline = SystemClock.elapsedRealtime() + SHUTDOWN_DRAIN_MS;
            while (activeWorkers > 0 && SystemClock.elapsedRealtime() < deadline) {
                try {
                    lock.wait(100L);
                } catch (InterruptedException ignored) {
                    break;
                }
            }
        }
        releaseWakeLockLocked();
        listener = null;
        if (current == this) current = null;
    }

    private void awaitDrained() {
        synchronized (lock) {
            shuttingDown = true;
            long deadline = SystemClock.elapsedRealtime() + SHUTDOWN_DRAIN_MS;
            while (activeWorkers > 0 && SystemClock.elapsedRealtime() < deadline) {
                try {
                    lock.wait(100L);
                } catch (InterruptedException ignored) {
                    break;
                }
            }
        }
        scheduler.shutdownNow();
    }

    // ---------------------------------------------------------------- commands

    void enqueue(String url, String title) {
        synchronized (lock) {
            if (shuttingDown) return;
            String canon = canonicalUrl(url);
            for (DownloadTask t : tasks.values()) {
                if (!DownloadContract.isTerminal(t.state)
                        && canon.equals(canonicalUrl(t.url))) {
                    publishLocked("该视频已在下载队列中", true);
                    return;
                }
            }
            long maxId = 0;
            for (DownloadTask t : tasks.values()) maxId = Math.max(maxId, t.id);
            long now = System.currentTimeMillis();
            DownloadTask task = new DownloadTask();
            task.id = maxId + 1;
            task.url = url;
            task.title = title;
            task.fileBase = fileBase(title, task.id);
            task.kind = looksLikeHls(url) ? "hls" : "direct";
            task.state = DownloadContract.STATE_QUEUED;
            task.detail = "等待下载";
            task.percent = -1;
            task.createdAt = now;
            task.updatedAt = now;
            tasks.put(task.id, task);
            try {
                store.save(task);
            } catch (IOException e) {
                tasks.remove(task.id);
                Log.w(TAG, "enqueue persist failed: " + e);
                publishLocked("无法保存下载任务: " + message(e), true);
                return;
            }
            queue.addLast(task.id);
            publishLocked("已加入下载队列", true);
            pumpLocked();
        }
    }

    void pause(long id) {
        synchronized (lock) {
            DownloadTask t = tasks.get(id);
            if (t == null || DownloadContract.isTerminal(t.state)) return;
            if (DownloadContract.STATE_QUEUED.equals(t.state)) queue.remove(id);
            t.stopRequested = DownloadTask.STOP_PAUSE;
            t.nextRetryAt = 0; // pause cancels any pending automatic retry
            t.state = DownloadContract.STATE_PAUSED;
            t.detail = "已暂停";
            t.updatedAt = System.currentTimeMillis();
            saveLocked(t);
            publishLocked("已暂停", true);
            if (!hasPendingWorkLocked()) listenerIdle();
        }
    }

    void resume(long id) {
        synchronized (lock) {
            if (shuttingDown) return;
            DownloadTask t = tasks.get(id);
            if (t == null) return;
            String s = t.state;
            boolean retryWaiting = DownloadContract.STATE_QUEUED.equals(s)
                    && t.nextRetryAt != 0;
            if (!DownloadContract.STATE_PAUSED.equals(s)
                    && !DownloadContract.STATE_FAILED.equals(s)
                    && !retryWaiting) return;
            t.state = DownloadContract.STATE_QUEUED;
            t.detail = "等待下载";
            t.stopRequested = DownloadTask.STOP_NONE;
            t.retryCount = 0; // manual resume resets retry exhaustion
            t.nextRetryAt = 0;
            t.updatedAt = System.currentTimeMillis();
            saveLocked(t);
            queue.addLast(id);
            publishLocked(null, true);
            pumpLocked();
        }
    }

    void cancel(long id) {
        synchronized (lock) {
            DownloadTask t = tasks.get(id);
            if (t == null
                    || DownloadContract.STATE_COMPLETED.equals(t.state)
                    || DownloadContract.STATE_CANCELLED.equals(t.state)) return;
            String previous = t.state;
            t.stopRequested = DownloadTask.STOP_CANCEL;
            if (DownloadContract.STATE_QUEUED.equals(previous)) queue.remove(id);
            t.nextRetryAt = 0; // cancel cancels any pending automatic retry
            t.state = DownloadContract.STATE_CANCELLED;
            t.detail = "已取消";
            t.updatedAt = System.currentTimeMillis();
            boolean hadPartial = t.partialUri != null && !t.partialUri.isEmpty();
            if (DownloadContract.STATE_PAUSED.equals(previous)
                    || DownloadContract.STATE_FAILED.equals(previous)
                    || (DownloadContract.STATE_QUEUED.equals(previous) && hadPartial)) {
                // These states have no worker. A running task must keep its row until
                // the worker observes STOP_CANCEL and closes its descriptor in finish().
                deletePartialRow(t);
                t.completed = 0;
                t.checkpoint = 0;
                t.total = 0;
                t.playlistFingerprint = null;
            }
            saveLocked(t);
            publishLocked("已取消", true);
            if (!hasPendingWorkLocked()) listenerIdle();
        }
    }

    void dismiss(long id) {
        synchronized (lock) {
            DownloadTask t = tasks.get(id);
            if (t == null || !DownloadContract.isTerminal(t.state)) return;
            tasks.remove(id);
            queue.remove(id);
            store.delete(id);
            publishLocked(null, true);
        }
    }

    void forceStatus(String message) {
        synchronized (lock) {
            publishLocked(message, true);
        }
    }

    boolean hasPendingWork() {
        synchronized (lock) {
            return hasPendingWorkLocked();
        }
    }

    List<DownloadTask> snapshotTasks() {
        synchronized (lock) {
            return new ArrayList<>(tasks.values());
        }
    }

    String snapshotJson(String message) {
        synchronized (lock) {
            try {
                JSONObject root = new JSONObject();
                Listener l = listener;
                root.put("notificationsEnabled", l != null && l.isNotificationsEnabled());
                if (message != null && !message.isEmpty()) root.put("message", message);
                JSONArray arr = new JSONArray();
                for (DownloadTask t : tasks.values()) arr.put(t.toSnapshotJson());
                root.put("tasks", arr);
                return root.toString();
            } catch (JSONException e) {
                Log.w(TAG, "snapshot json failed: " + e);
                return null;
            }
        }
    }

    // ---------------------------------------------------------------- scheduling

    private void pumpLocked() {
        if (shuttingDown) return;
        boolean startedAny = false;
        while (activeWorkers < MAX_WORKERS && !queue.isEmpty()) {
            long id = queue.poll();
            DownloadTask t = tasks.get(id);
            if (t == null || !DownloadContract.STATE_QUEUED.equals(t.state)) continue;
            t.state = DownloadContract.STATE_RUNNING;
            t.stopRequested = DownloadTask.STOP_NONE;
            t.updatedAt = System.currentTimeMillis();
            saveLocked(t);
            activeWorkers++;
            lock.notifyAll();
            final DownloadTask task = t;
            pool.execute(() -> runWorker(task));
            startedAny = true;
        }
        updateWakeLockLocked();
        if (startedAny) publishLocked(null, true);
    }

    /**
     * Schedules a delayed requeue for a retry-waiting task. Runs on a dedicated scheduler
     * thread so neither of the two worker slots is occupied while waiting.
     */
    private void scheduleRetryLocked(long id, long delayMs) {
        if (shuttingDown) return;
        try {
            scheduler.schedule(() -> retryWakeup(id), delayMs, TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            Log.w(TAG, "schedule retry failed: " + t);
        }
    }

    /** Delayed wake-up: requeues the task when its backoff deadline has passed. */
    private void retryWakeup(long id) {
        synchronized (lock) {
            if (shuttingDown) return;
            DownloadTask t = tasks.get(id);
            if (!isRetryWaiting(t)) return;
            long now = System.currentTimeMillis();
            if (t.nextRetryAt > now) {
                // Fired early (clock/restart): reschedule for the remaining window.
                scheduleRetryLocked(id, t.nextRetryAt - now);
                return;
            }
            t.nextRetryAt = 0;
            t.detail = "正在重试下载";
            t.updatedAt = now;
            saveLocked(t);
            queue.addLast(id);
            publishLocked(null, true);
            pumpLocked();
        }
    }

    /** A task is retry-waiting when it is queued with a future retry deadline. */
    private static boolean isRetryWaiting(DownloadTask t) {
        return t != null
                && DownloadContract.STATE_QUEUED.equals(t.state)
                && t.nextRetryAt != 0;
    }

    private enum WorkerResult { OK, FAILED, STOPPED_PAUSE, STOPPED_CANCEL }

    private void runWorker(DownloadTask task) {
        WorkerResult result = WorkerResult.FAILED;
        Throwable failure = null;
        try {
            checkStop(task);
            if ("hls".equals(task.kind)) {
                runHls(task);
            } else {
                runDirect(task);
            }
            result = WorkerResult.OK;
        } catch (StopRequestedException e) {
            result = shuttingDown || e.stop == DownloadTask.STOP_PAUSE
                    ? WorkerResult.STOPPED_PAUSE : WorkerResult.STOPPED_CANCEL;
        } catch (Throwable t) {
            failure = t;
            Log.w(TAG, "task " + task.id + " failed: " + message(t), t);
        } finally {
            finish(task.id, result, failure);
        }
    }

    private void finish(long id, WorkerResult result, Throwable failure) {
        synchronized (lock) {
            if (activeWorkers > 0) activeWorkers--;
            lock.notifyAll();
            DownloadTask t = tasks.get(id);
            if (t == null) {
                updateWakeLockLocked();
                return;
            }
            long now = System.currentTimeMillis();
            String message = failure == null ? null : message(failure);
            switch (result) {
                case OK:
                    t.state = DownloadContract.STATE_COMPLETED;
                    t.percent = 100;
                    t.detail = message != null ? message : "下载完成";
                    if (t.total > 0) t.completed = t.total;
                    t.stopRequested = DownloadTask.STOP_NONE;
                    break;
                case FAILED:
                    t.errorDetail = message;
                    t.retryCount++;
                    t.lastErrorAt = now;
                    t.stopRequested = DownloadTask.STOP_NONE;
                    if (!shuttingDown
                            && RetryPolicy.isRetryable(failure)
                            && t.retryCount <= RetryPolicy.maxRetryAttempts()) {
                        long delay = RetryPolicy.delayForAttempt(t.retryCount);
                        t.nextRetryAt = now + delay;
                        // Non-terminal: the task stays visible in the queue and the
                        // foreground service stays alive until the retry fires.
                        t.state = DownloadContract.STATE_QUEUED;
                        t.detail = "下载失败，约 "
                                + RetryPolicy.formatDelay(delay) + "后自动重试";
                        scheduleRetryLocked(t.id, delay);
                    } else {
                        t.nextRetryAt = 0;
                        t.state = DownloadContract.STATE_FAILED;
                        t.detail = (t.retryCount > RetryPolicy.maxRetryAttempts()
                                ? "多次重试后仍失败: " : "失败: ") + message;
                    }
                    break;
                case STOPPED_PAUSE:
                    t.state = DownloadContract.STATE_PAUSED;
                    t.detail = "已暂停";
                    t.stopRequested = DownloadTask.STOP_NONE;
                    t.nextRetryAt = 0;
                    break;
                case STOPPED_CANCEL:
                    deletePartialRow(t);
                    t.state = DownloadContract.STATE_CANCELLED;
                    t.detail = "已取消";
                    t.completed = 0;
                    t.checkpoint = 0;
                    t.total = 0;
                    t.playlistFingerprint = null;
                    t.stopRequested = DownloadTask.STOP_NONE;
                    t.nextRetryAt = 0;
                    break;
            }
            t.updatedAt = now;
            saveLocked(t);
            publishLocked(null, true);
            pumpLocked();
            if (!hasPendingWorkLocked()) listenerIdle();
        }
    }

    private boolean hasPendingWorkLocked() {
        if (activeWorkers > 0) return true;
        for (DownloadTask t : tasks.values()) {
            String s = t.state;
            if (DownloadContract.STATE_QUEUED.equals(s)
                    || DownloadContract.STATE_RUNNING.equals(s)) {
                return true;
            }
        }
        return false;
    }

    private void listenerIdle() {
        Listener l = listener;
        if (l != null) l.onEngineIdle();
    }

    // ---------------------------------------------------------------- status plumbing

    /** Worker-level progress update (cosmetic detail/percent). Persist throttled. */
    private void progress(DownloadTask task, boolean force) {
        synchronized (lock) {
            if (tasks.get(task.id) != task || shuttingDown) return;
            long now = System.currentTimeMillis();
            task.updatedAt = now;
            if (force || now - task.lastSavedAt >= 400L) {
                task.lastSavedAt = now;
                saveLocked(task);
            }
            publishLocked(null, force);
        }
    }

    /** Durability checkpoint (segment commit / direct sync window): always persisted. */
    private void checkpoint(DownloadTask task) {
        synchronized (lock) {
            if (tasks.get(task.id) != task || shuttingDown) return;
            task.updatedAt = System.currentTimeMillis();
            task.lastSavedAt = task.updatedAt;
            saveLocked(task);
            publishLocked(null, false);
        }
    }

    private void publishLocked(String message, boolean force) {
        Listener l = listener;
        if (l != null) l.onEngineChanged(message, force);
    }

    private void saveLocked(DownloadTask t) {
        try {
            store.save(t);
        } catch (IOException e) {
            Log.w(TAG, "persist task " + t.id + " failed: " + e);
        }
    }

    // ---------------------------------------------------------------- wake lock

    private void updateWakeLockLocked() {
        boolean need = activeWorkers > 0;
        if (need && !wakeLockHeld) {
            try {
                wakeLock.acquire();
                wakeLockHeld = true;
            } catch (Throwable t) {
                Log.w(TAG, "wake lock acquire failed: " + t);
            }
        } else if (!need && wakeLockHeld) {
            releaseWakeLockLocked();
        }
    }

    private void releaseWakeLockLocked() {
        if (wakeLockHeld) {
            wakeLockHeld = false;
            try {
                wakeLock.release();
            } catch (Throwable ignored) {
                // already released
            }
        }
    }

    // ---------------------------------------------------------------- HLS

    private void runHls(DownloadTask t) throws Exception {
        t.detail = "正在解析视频";
        t.percent = -1;
        progress(t, false);
        Playlist p = loadPlaylist(t.url);
        String fp = fingerprint(p);
        synchronized (lock) {
            boolean changed = t.playlistFingerprint != null
                    && !t.playlistFingerprint.equals(fp);
            if (changed) {
                t.detail = "播放清单已更新，重新下载";
                t.percent = -1;
                resetPartial(t);
                publishLocked(null, true);
            } else if (t.completed > p.segments.size()) {
                resetPartial(t);
            }
            t.mediaSequence = p.mediaSequence;
            t.segmentCount = p.segments.size();
            t.total = p.segments.size();
            saveLocked(t);
        }

        PartialHandle handle = openPartial(t);
        synchronized (lock) {
            // openPartial may have recreated the row and cleared the identity fields;
            // restore the fingerprint so it is durably persisted for the current playlist.
            t.playlistFingerprint = fp;
            saveLocked(t);
        }
        try {
            int start = (int) Math.min(t.completed, p.segments.size());
            Map<String, byte[]> keys = new HashMap<>();
            for (int i = start; i < p.segments.size(); i++) {
                checkStop(t);
                Segment seg = p.segments.get(i);
                t.detail = "下载分片 " + (i + 1) + "/" + p.segments.size();
                t.percent = (int) (i * 90L / p.segments.size());
                progress(t, false);
                byte[] key = null;
                if (seg.keyUrl != null) {
                    key = keys.get(seg.keyUrl);
                    if (key == null) {
                        key = fetchBytes(seg.keyUrl, MAX_KEY_BYTES);
                        if (key.length != 16) throw new IOException("AES-128 密钥长度不是 16 字节");
                        keys.put(seg.keyUrl, key);
                    }
                }
                File tmp = fetchSegmentTemp(t, seg, key);
                try {
                    checkStop(t);
                    long len = Os.fstat(handle.fd).st_size;
                    Os.lseek(handle.fd, len, OsConstants.SEEK_SET);
                    appendFile(handle.fd, tmp);
                    handle.fd.sync();
                    long newLen = Os.fstat(handle.fd).st_size;
                    synchronized (lock) {
                        t.completed = i + 1;
                        t.checkpoint = newLen;
                        saveLocked(t);
                    }
                    checkpoint(t);
                } finally {
                    tmp.delete();
                }
            }
            if (Os.fstat(handle.fd).st_size <= 0) throw new IOException("合并后文件为空");
        } finally {
            closePartial(t, handle);
        }
        checkStop(t);
        remuxAndPublish(t);
    }

    private void remuxAndPublish(DownloadTask t) throws Exception {
        checkStop(t);
        synchronized (lock) {
            t.detail = "正在封装 MP4";
            t.percent = 90;
            saveLocked(t);
        }
        progress(t, true);
        File dir = cacheDir();
        File ts = new File(dir, t.fileBase + ".ts");
        File mp4 = new File(dir, t.fileBase + ".mp4.part");
        try {
            copyRowToFile(t, ts);
            boolean ok = remux(ts, mp4);
            if (ok) {
                checkStop(t);
                publishMp4(t, mp4);
            } else {
                String finalName = visibleBase(t) + ".ts";
                updateRow(t, finalName, "video/mp2t");
                synchronized (lock) {
                    t.finalName = finalName;
                    t.finalMime = "video/mp2t";
                    t.detail = "下载完成";
                    t.percent = 100;
                    saveLocked(t);
                }
            }
        } finally {
            deleteQuietly(ts);
            deleteQuietly(mp4);
        }
    }

    private void publishMp4(DownloadTask t, File mp4) throws Exception {
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, visibleBase(t) + ".mp4");
        values.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
        values.put(MediaStore.MediaColumns.RELATIVE_PATH,
                Environment.DIRECTORY_DOWNLOADS + "/AcFan");
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IOException("系统下载目录创建失败");
        boolean complete = false;
        try (ParcelFileDescriptor pfd = resolver.openFileDescriptor(uri, "w")) {
            if (pfd == null) throw new IOException("系统下载目录无法写入");
            FileOutputStream out = new FileOutputStream(pfd.getFileDescriptor());
            copyWithProgress(new FileInputStream(mp4), out, mp4.length(), t,
                    95, 99, "正在写入下载目录");
            out.flush();
            pfd.getFileDescriptor().sync();
            ContentValues ready = new ContentValues();
            ready.put(MediaStore.MediaColumns.IS_PENDING, 0);
            if (resolver.update(uri, ready, null, null) != 1) {
                throw new IOException("系统下载文件发布失败");
            }
            complete = true;
            synchronized (lock) {
                deletePartialRow(t);
                t.finalName = visibleBase(t) + ".mp4";
                t.finalMime = "video/mp4";
                t.detail = "下载完成";
                t.percent = 100;
                saveLocked(t);
            }
            Log.i(TAG, "published " + visibleBase(t) + ".mp4 bytes=" + mp4.length());
        } finally {
            if (!complete) resolver.delete(uri, null, null);
        }
    }

    // ---------------------------------------------------------------- direct

    private void runDirect(DownloadTask t) throws Exception {
        PartialHandle handle = openPartial(t);
        long offset = t.checkpoint;
        HttpURLConnection conn = null;
        long written = 0;
        try {
            conn = open(t.url, offset > 0 ? offset : -1, -1);
            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_OK && offset > 0) {
                // Server ignores Range: never concatenate a full 200 onto partial bytes.
                conn.disconnect();
                conn = null;
                synchronized (lock) {
                    resetPartial(t);
                }
                closePartial(t, handle);
                handle = openPartial(t);
                offset = 0;
                conn = open(t.url, -1, -1);
                code = conn.getResponseCode();
            }
            if (code != HttpURLConnection.HTTP_OK
                    && code != HttpURLConnection.HTTP_PARTIAL) {
                throw new IOException("HTTP " + code);
            }
            long totalSize = -1;
            if (code == HttpURLConnection.HTTP_PARTIAL) {
                totalSize = contentRangeTotal(conn);
                if (totalSize <= 0) totalSize = offset + conn.getContentLengthLong();
            } else {
                totalSize = conn.getContentLengthLong();
            }
            if (totalSize > 0) {
                synchronized (lock) {
                    t.total = totalSize;
                    saveLocked(t);
                }
            }
            t.detail = "正在下载视频";
            t.percent = totalSize > 0
                    ? (int) Math.min(99, offset * 100L / totalSize) : -1;
            progress(t, false);
            try (InputStream in = new BufferedInputStream(conn.getInputStream())) {
                byte[] buf = new byte[64 * 1024];
                long sinceSync = 0;
                long lastSyncAt = 0;
                int n;
                while ((n = in.read(buf)) != -1) {
                    checkStop(t);
                    writeFd(handle.fd, buf, 0, n);
                    written += n;
                    sinceSync += n;
                    long now = System.currentTimeMillis();
                    if (sinceSync >= DIRECT_SYNC_BYTES || now - lastSyncAt >= DIRECT_SYNC_MS) {
                        handle.fd.sync();
                        sinceSync = 0;
                        lastSyncAt = now;
                        long totalBytes = offset + written;
                        synchronized (lock) {
                            t.checkpoint = totalBytes;
                            t.completed = totalBytes;
                            saveLocked(t);
                        }
                        checkpoint(t);
                        t.detail = "正在下载视频 " + formatBytes(totalBytes);
                        t.percent = totalSize > 0
                                ? (int) Math.min(99, totalBytes * 100L / totalSize) : -1;
                        progress(t, false);
                    }
                }
            } finally {
                if (conn != null) {
                    conn.disconnect();
                    conn = null;
                }
            }
            handle.fd.sync();
            synchronized (lock) {
                t.checkpoint = offset + written;
                t.completed = offset + written;
                saveLocked(t);
            }
            checkpoint(t);
            if (t.checkpoint <= 0) throw new IOException("下载文件为空");
        } finally {
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Throwable ignored) {
                }
            }
            closePartial(t, handle);
        }
        finalizeDirect(t);
    }

    private void finalizeDirect(DownloadTask t) throws Exception {
        String ext = directExtension(t.url);
        String mime = mimeFor(ext);
        String finalName = visibleBase(t) + ext;
        updateRow(t, finalName, mime);
        synchronized (lock) {
            t.partialName = finalName;
            t.finalName = finalName;
            t.finalMime = mime;
            t.detail = "下载完成";
            t.percent = 100;
            saveLocked(t);
        }
    }

    // ---------------------------------------------------------------- visible partial row

    private static final class PartialHandle {
        ParcelFileDescriptor pfd;
        FileDescriptor fd;
    }

    private PartialHandle openPartial(DownloadTask t) throws Exception {
        Uri uri = null;
        if (t.partialUri != null && !t.partialUri.isEmpty()) {
            try {
                uri = Uri.parse(t.partialUri);
            } catch (Throwable ignored) {
                uri = null;
            }
        }
        ParcelFileDescriptor pfd = null;
        if (uri != null) {
            try {
                pfd = resolver.openFileDescriptor(uri, "rw");
            } catch (IOException e) {
                pfd = null;
            }
        }
        if (pfd == null) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, visibleBase(t) + ".acdownload");
            values.put(MediaStore.MediaColumns.MIME_TYPE, PARTIAL_MIME);
            values.put(MediaStore.MediaColumns.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/AcFan");
            values.put(MediaStore.MediaColumns.IS_PENDING, 0);
            uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) throw new IOException("系统下载目录创建失败");
            synchronized (lock) {
                t.partialUri = uri.toString();
                t.partialName = visibleBase(t) + ".acdownload";
                t.completed = 0;
                t.checkpoint = 0;
                t.playlistFingerprint = null;
                saveLocked(t);
            }
            pfd = resolver.openFileDescriptor(uri, "rw");
            if (pfd == null) throw new IOException("系统下载目录无法写入");
        }
        PartialHandle handle = new PartialHandle();
        handle.pfd = pfd;
        handle.fd = pfd.getFileDescriptor();
        long len = Os.fstat(handle.fd).st_size;
        if (len < t.checkpoint) {
            // Metadata says more committed than the file holds: restart safely.
            closePartial(t, handle);
            deletePartialRow(t);
            synchronized (lock) {
                t.completed = 0;
                t.checkpoint = 0;
                t.playlistFingerprint = null;
                saveLocked(t);
            }
            return openPartial(t);
        }
        if (len > t.checkpoint) Os.ftruncate(handle.fd, t.checkpoint);
        Os.lseek(handle.fd, t.checkpoint, OsConstants.SEEK_SET);
        return handle;
    }

    private void closePartial(DownloadTask t, PartialHandle handle) {
        if (handle == null) return;
        try {
            if (handle.fd != null) {
                try {
                    long len = Os.fstat(handle.fd).st_size;
                    if (len > t.checkpoint) Os.ftruncate(handle.fd, t.checkpoint);
                    Os.lseek(handle.fd, t.checkpoint, OsConstants.SEEK_SET);
                } catch (Throwable ignored) {
                }
            }
        } finally {
            if (handle.pfd != null) {
                try {
                    handle.pfd.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private void deletePartialRow(DownloadTask t) {
        if (t.partialUri == null || t.partialUri.isEmpty()) return;
        try {
            resolver.delete(Uri.parse(t.partialUri), null, null);
        } catch (Throwable e) {
            Log.w(TAG, "delete partial row failed: " + e);
        }
        t.partialUri = null;
        t.partialName = null;
    }

    private void resetPartial(DownloadTask t) {
        deletePartialRow(t);
        t.completed = 0;
        t.checkpoint = 0;
        t.total = 0;
        t.playlistFingerprint = null;
    }

    private void updateRow(DownloadTask t, String name, String mime) throws Exception {
        if (t.partialUri == null || t.partialUri.isEmpty()) {
            throw new IOException("临时文件不存在");
        }
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
        if (resolver.update(Uri.parse(t.partialUri), values, null, null) != 1) {
            throw new IOException("文件重命名失败");
        }
    }

    private void copyRowToFile(DownloadTask t, File output) throws Exception {
        if (t.partialUri == null || t.partialUri.isEmpty()) {
            throw new IOException("临时文件不存在");
        }
        try (ParcelFileDescriptor pfd = resolver.openFileDescriptor(Uri.parse(t.partialUri), "r");
             FileOutputStream out = new FileOutputStream(output)) {
            FileDescriptor fd = pfd.getFileDescriptor();
            byte[] buf = new byte[128 * 1024];
            int n;
            while ((n = Os.read(fd, buf, 0, buf.length)) > 0) out.write(buf, 0, n);
            out.flush();
            out.getFD().sync();
        }
    }

    /** Validates the visible partial at restore: recreate if missing, truncate to checkpoint. */
    private void validatePartial(DownloadTask t) {
        if (t.partialUri == null || t.partialUri.isEmpty()) return;
        try {
            ParcelFileDescriptor pfd = resolver.openFileDescriptor(Uri.parse(t.partialUri), "rw");
            if (pfd == null) return;
            try {
                FileDescriptor fd = pfd.getFileDescriptor();
                try {
                    long len = Os.fstat(fd).st_size;
                    if (len < t.checkpoint) {
                        Os.ftruncate(fd, 0);
                        t.completed = 0;
                        t.checkpoint = 0;
                        t.playlistFingerprint = null;
                    } else if (len > t.checkpoint) {
                        Os.ftruncate(fd, t.checkpoint);
                    }
                } catch (Throwable ignored) {
                }
            } finally {
                pfd.close();
            }
        } catch (Throwable e) {
            // Row missing or broken: worker will recreate a fresh visible partial.
            deletePartialRow(t);
            t.completed = 0;
            t.checkpoint = 0;
            t.playlistFingerprint = null;
        }
    }

    // ---------------------------------------------------------------- HLS parsing

    private Playlist loadPlaylist(String url) throws Exception {
        FetchedText fetched = fetchText(url);
        String playlistUrl = fetched.url;
        String playlist = fetched.text;
        for (int depth = 0; depth < 4 && playlist.contains("#EXT-X-STREAM-INF"); depth++) {
            String variant = selectBestVariant(playlist);
            if (variant == null) throw new IOException("主清单没有可用码率");
            playlistUrl = resolve(playlistUrl, variant);
            fetched = fetchText(playlistUrl);
            playlistUrl = fetched.url;
            playlist = fetched.text;
        }
        if (!playlist.startsWith("#EXTM3U")) throw new IOException("响应不是 HLS 清单");
        if (!playlist.contains("#EXT-X-ENDLIST")) throw new IOException("暂不支持直播流下载");
        long mediaSequence = parseLongTag(playlist, "#EXT-X-MEDIA-SEQUENCE:", 0L);
        List<Segment> segments = parseSegments(playlistUrl, playlist, mediaSequence);
        if (segments.isEmpty()) throw new IOException("HLS 清单没有视频分片");
        if (segments.size() > MAX_SEGMENTS) throw new IOException("HLS 分片数量异常");
        return new Playlist(playlistUrl, mediaSequence, segments);
    }

    private static List<Segment> parseSegments(String playlistUrl, String playlist,
                                               long mediaSequence) throws Exception {
        List<Segment> result = new ArrayList<>();
        String keyUrl = null;
        byte[] explicitIv = null;
        long pendingRangeLength = -1;
        long pendingRangeOffset = -1;
        long nextImplicitOffset = 0;
        String[] lines = playlist.split("\\r?\\n");
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("#EXT-X-KEY:")) {
                Map<String, String> attrs = parseAttributes(line.substring(line.indexOf(':') + 1));
                String method = attrs.get("METHOD");
                if ("NONE".equals(method)) {
                    keyUrl = null;
                    explicitIv = null;
                } else if ("AES-128".equals(method)) {
                    String uri = attrs.get("URI");
                    if (uri == null) throw new IOException("AES-128 缺少密钥地址");
                    keyUrl = resolve(playlistUrl, uri);
                    explicitIv = parseIv(attrs.get("IV"));
                } else {
                    throw new IOException("不支持的 HLS 加密方式: " + method);
                }
            } else if (line.startsWith("#EXT-X-BYTERANGE:")) {
                String range = line.substring(line.indexOf(':') + 1);
                String[] parts = range.split("@", 2);
                pendingRangeLength = Long.parseLong(parts[0]);
                pendingRangeOffset = parts.length == 2
                        ? Long.parseLong(parts[1]) : nextImplicitOffset;
            } else if (line.startsWith("#EXT-X-MAP:")) {
                throw new IOException("暂不支持 fMP4 初始化分片");
            } else if (!line.startsWith("#")) {
                long sequence = mediaSequence + result.size();
                Segment segment = new Segment(resolve(playlistUrl, line), keyUrl,
                        explicitIv == null ? sequenceIv(sequence) : explicitIv.clone(),
                        pendingRangeOffset, pendingRangeLength);
                result.add(segment);
                if (pendingRangeLength >= 0) {
                    nextImplicitOffset = pendingRangeOffset + pendingRangeLength;
                }
                pendingRangeLength = -1;
                pendingRangeOffset = -1;
            }
        }
        return result;
    }

    /**
     * Stable identity of the media playlist: media sequence plus normalized segment/key
     * identities with volatile query/fragment values stripped.
     */
    private static String fingerprint(Playlist p) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            updateDigest(md, Long.toString(p.mediaSequence));
            for (Segment s : p.segments) {
                updateDigest(md, normalizeMediaUrl(s.url));
                updateDigest(md, s.keyUrl == null ? "" : normalizeMediaUrl(s.keyUrl));
                updateDigest(md, hex(s.iv));
                updateDigest(md, Long.toString(s.rangeOffset));
                updateDigest(md, Long.toString(s.rangeLength));
            }
            byte[] digest = md.digest();
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) sb.append(String.format(Locale.US, "%02x", b & 0xff));
            return sb.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    private static void updateDigest(MessageDigest md, String value) {
        md.update(value.getBytes(StandardCharsets.UTF_8));
        md.update((byte) '\n');
    }

    /**
     * Media identity normalization for fingerprinting: CDN hosts rotate between playlist
     * refreshes, so identity is the encoded path plus non-volatile query values. The fragment
     * and a narrow set of authentication parameters are ignored; values such as {@code path}
     * and {@code id} remain part of the fingerprint.
     */
    private static String normalizeMediaUrl(String url) {
        if (url == null) return "";
        int frag = url.indexOf('#');
        if (frag >= 0) url = url.substring(0, frag);
        String base = url;
        String query = null;
        try {
            URL parsed = new URL(url);
            base = parsed.getPath();
            query = parsed.getQuery();
        } catch (Throwable ignored) {
            int q = url.indexOf('?');
            if (q >= 0) {
                base = url.substring(0, q);
                query = url.substring(q + 1);
            }
        }
        if (query == null || query.isEmpty()) return base;
        StringBuilder kept = new StringBuilder();
        for (String part : query.split("&")) {
            if (part.isEmpty()) continue;
            String name = part;
            int eq = part.indexOf('=');
            if (eq > 0) name = part.substring(0, eq);
            if (isVolatileAuthParam(name)) continue;
            if (kept.length() > 0) kept.append('&');
            kept.append(part);
        }
        return kept.length() == 0 ? base : base + "?" + kept;
    }

    private static boolean isVolatileAuthParam(String name) {
        String n = name.toLowerCase(Locale.US);
        return "auth_key".equals(n) || "token".equals(n) || "signature".equals(n)
                || "sign".equals(n) || "expires".equals(n) || "expiry".equals(n)
                || "ts".equals(n) || "timestamp".equals(n) || "nonce".equals(n);
    }

    private static String hex(byte[] bytes) {
        if (bytes == null) return "";
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format(Locale.US, "%02x", b & 0xff));
        return sb.toString();
    }

    private File fetchSegmentTemp(DownloadTask t, Segment seg, byte[] key) throws Exception {
        File tmp = File.createTempFile("seg", ".tmp", cacheDir());
        try {
            HttpURLConnection connection = open(seg.url, seg.rangeOffset, seg.rangeLength);
            int code = connection.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK
                    && code != HttpURLConnection.HTTP_PARTIAL) {
                connection.disconnect();
                throw new IOException("视频分片 HTTP " + code);
            }
            try (InputStream network = new BufferedInputStream(connection.getInputStream())) {
                InputStream input = network;
                if (key != null) {
                    Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
                    cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
                            new IvParameterSpec(seg.iv));
                    input = new CipherInputStream(network, cipher);
                }
                try (FileOutputStream out = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[64 * 1024];
                    long total = 0;
                    int n;
                    while ((n = input.read(buf)) != -1) {
                        checkStop(t);
                        out.write(buf, 0, n);
                        total += n;
                    }
                    if (total <= 0) throw new IOException("分片内容为空");
                    out.flush();
                    out.getFD().sync();
                }
            } finally {
                connection.disconnect();
            }
            return tmp;
        } catch (Throwable e) {
            tmp.delete();
            if (e instanceof Exception) throw (Exception) e;
            throw new IOException("下载分片失败", e);
        }
    }

    private static void appendFile(FileDescriptor fd, File src) throws IOException {
        try (FileInputStream in = new FileInputStream(src)) {
            byte[] buf = new byte[64 * 1024];
            long total = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                writeFd(fd, buf, 0, n);
                total += n;
            }
            if (total <= 0) throw new IOException("分片内容为空");
        }
    }

    private static void writeFd(FileDescriptor fd, byte[] buf, int offset, int length)
            throws IOException {
        int written = 0;
        while (written < length) {
            try {
                int n = Os.write(fd, buf, offset + written, length - written);
                if (n <= 0) throw new IOException("写入下载文件失败");
                written += n;
            } catch (ErrnoException e) {
                throw new IOException("写入下载文件失败: " + e.getMessage(), e);
            }
        }
    }

    private static boolean remux(File input, File output) {
        MediaExtractor extractor = new MediaExtractor();
        MediaMuxer muxer = null;
        try {
            extractor.setDataSource(input.getAbsolutePath());
            int trackCount = extractor.getTrackCount();
            if (trackCount <= 0) return false;
            muxer = new MediaMuxer(output.getAbsolutePath(),
                    MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int[] trackMap = new int[trackCount];
            int maxInputSize = 1024 * 1024;
            for (int i = 0; i < trackCount; i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime == null || (!mime.startsWith("video/") && !mime.startsWith("audio/"))) {
                    trackMap[i] = -1;
                    continue;
                }
                trackMap[i] = muxer.addTrack(format);
                extractor.selectTrack(i);
                if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                    maxInputSize = Math.max(maxInputSize,
                            format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE));
                }
            }
            muxer.start();
            ByteBuffer buffer = ByteBuffer.allocateDirect(
                    Math.min(Math.max(maxInputSize, 64 * 1024), 8 * 1024 * 1024));
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            while (true) {
                int track = extractor.getSampleTrackIndex();
                if (track < 0) break;
                int size = extractor.readSampleData(buffer, 0);
                if (size < 0) break;
                if (trackMap[track] >= 0) {
                    info.set(0, size, extractor.getSampleTime(), extractor.getSampleFlags());
                    muxer.writeSampleData(trackMap[track], buffer, info);
                }
                extractor.advance();
                buffer.clear();
            }
            muxer.stop();
            muxer.release();
            muxer = null;
            return output.length() > 0;
        } catch (Throwable t) {
            Log.w(TAG, "MP4 remux unavailable: " + t);
            return false;
        } finally {
            extractor.release();
            if (muxer != null) {
                try {
                    muxer.release();
                } catch (Throwable ignored) {
                }
            }
            if (output.length() <= 0) deleteQuietly(output);
        }
    }

    // ---------------------------------------------------------------- HTTP helpers

    private static final class FetchedText {
        final String url;
        final String text;

        FetchedText(String url, String text) {
            this.url = url;
            this.text = text;
        }
    }

    private static final class Playlist {
        final String url;
        final long mediaSequence;
        final List<Segment> segments;

        Playlist(String url, long mediaSequence, List<Segment> segments) {
            this.url = url;
            this.mediaSequence = mediaSequence;
            this.segments = segments;
        }
    }

    private static final class Segment {
        final String url;
        final String keyUrl;
        final byte[] iv;
        final long rangeOffset;
        final long rangeLength;

        Segment(String url, String keyUrl, byte[] iv, long rangeOffset, long rangeLength) {
            this.url = url;
            this.keyUrl = keyUrl;
            this.iv = iv;
            this.rangeOffset = rangeOffset;
            this.rangeLength = rangeLength;
        }
    }

    private FetchedText fetchText(String url) throws Exception {
        HttpURLConnection connection = open(url, -1, -1);
        int code = connection.getResponseCode();
        if (code != HttpURLConnection.HTTP_OK) {
            connection.disconnect();
            throw new IOException("HTTP " + code);
        }
        try (InputStream in = new BufferedInputStream(connection.getInputStream());
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[32 * 1024];
            int total = 0;
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > MAX_PLAYLIST_BYTES) throw new IOException("响应超过大小限制");
                out.write(buffer, 0, read);
            }
            return new FetchedText(connection.getURL().toString(),
                    new String(out.toByteArray(), StandardCharsets.UTF_8));
        } finally {
            connection.disconnect();
        }
    }

    private byte[] fetchBytes(String url, int limit) throws Exception {
        HttpURLConnection connection = open(url, -1, -1);
        int code = connection.getResponseCode();
        if (code != HttpURLConnection.HTTP_OK) {
            connection.disconnect();
            throw new IOException("HTTP " + code);
        }
        try (InputStream in = new BufferedInputStream(connection.getInputStream());
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[32 * 1024];
            int total = 0;
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > limit) throw new IOException("响应超过大小限制");
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        } finally {
            connection.disconnect();
        }
    }

    private HttpURLConnection open(String url, long rangeOffset, long rangeLength)
            throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setInstanceFollowRedirects(true);
        connection.setConnectTimeout(15_000);
        connection.setReadTimeout(45_000);
        connection.setRequestProperty("User-Agent", USER_AGENT);
        connection.setRequestProperty("Referer", REFERER);
        connection.setRequestProperty("Accept", "*/*");
        if (rangeOffset >= 0) {
            String end = rangeLength > 0
                    ? Long.toString(rangeOffset + rangeLength - 1) : "";
            connection.setRequestProperty("Range", "bytes=" + rangeOffset + "-" + end);
        }
        return connection;
    }

    private static long contentRangeTotal(HttpURLConnection connection) {
        String header = connection.getHeaderField("Content-Range");
        if (header == null) return -1;
        int slash = header.lastIndexOf('/');
        if (slash < 0) return -1;
        String value = header.substring(slash + 1).trim();
        if ("*".equals(value)) return -1;
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String selectBestVariant(String playlist) {
        String[] lines = playlist.split("\\r?\\n");
        long bestBandwidth = -1;
        String best = null;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (!line.startsWith("#EXT-X-STREAM-INF:")) continue;
            Map<String, String> attrs = parseAttributes(line.substring(line.indexOf(':') + 1));
            long bandwidth = parseLong(attrs.get("BANDWIDTH"), 0L);
            for (int j = i + 1; j < lines.length; j++) {
                String candidate = lines[j].trim();
                if (candidate.isEmpty()) continue;
                if (!candidate.startsWith("#") && bandwidth >= bestBandwidth) {
                    bestBandwidth = bandwidth;
                    best = candidate;
                }
                break;
            }
        }
        return best;
    }

    private static Map<String, String> parseAttributes(String input) {
        Map<String, String> result = new HashMap<>();
        int start = 0;
        boolean quoted = false;
        for (int i = 0; i <= input.length(); i++) {
            char c = i == input.length() ? ',' : input.charAt(i);
            if (c == '"') quoted = !quoted;
            if (c == ',' && !quoted) {
                String part = input.substring(start, i).trim();
                int equal = part.indexOf('=');
                if (equal > 0) {
                    String value = part.substring(equal + 1).trim();
                    if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                        value = value.substring(1, value.length() - 1);
                    }
                    result.put(part.substring(0, equal).trim(), value);
                }
                start = i + 1;
            }
        }
        return result;
    }

    private static byte[] parseIv(String value) throws IOException {
        if (value == null || value.isEmpty()) return null;
        String hex = value.startsWith("0x") || value.startsWith("0X")
                ? value.substring(2) : value;
        if (hex.length() > 32) throw new IOException("HLS IV 过长");
        while (hex.length() < 32) hex = "0" + hex;
        byte[] iv = new byte[16];
        try {
            for (int i = 0; i < 16; i++) {
                iv[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
            }
        } catch (NumberFormatException e) {
            throw new IOException("HLS IV 格式错误", e);
        }
        return iv;
    }

    private static byte[] sequenceIv(long sequence) {
        byte[] iv = new byte[16];
        for (int i = 15; i >= 8; i--) {
            iv[i] = (byte) sequence;
            sequence >>>= 8;
        }
        return iv;
    }

    private static String resolve(String base, String child) throws Exception {
        return new URL(new URL(base), child).toString();
    }

    private static long parseLongTag(String playlist, String tag, long fallback) {
        for (String line : playlist.split("\\r?\\n")) {
            if (line.startsWith(tag)) {
                return parseLong(line.substring(tag.length()).trim(), fallback);
            }
        }
        return fallback;
    }

    private static long parseLong(String value, long fallback) {
        try {
            return value == null ? fallback : Long.parseLong(value);
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    // ---------------------------------------------------------------- utilities

    private void checkStop(DownloadTask t) throws StopRequestedException {
        if (shuttingDown) throw new StopRequestedException(DownloadTask.STOP_PAUSE);
        int s = t.stopRequested;
        if (s != DownloadTask.STOP_NONE) throw new StopRequestedException(s);
    }

    private static final class StopRequestedException extends Exception {
        final int stop;

        StopRequestedException(int stop) {
            super("stop " + stop);
            this.stop = stop;
        }
    }

    static String sanitizeTitle(String title) {
        String s = title == null ? "" : title.trim()
                .replaceAll("[\\p{Cntrl}\\\\/:*?\"<>|]", "_")
                .replaceAll("\\s+", " ").trim();
        if (s.isEmpty()) s = "视频";
        if (s.length() > 80) s = s.substring(0, 80).trim();
        return s;
    }

    private static String shortId(long id) {
        String hex = Long.toHexString(id);
        return hex.length() > 8 ? hex.substring(hex.length() - 8) : hex;
    }

    private static String fileBase(String title, long id) {
        return sanitizeTitle(title) + "_" + shortId(id);
    }

    /**
     * User-visible file base derived only from the sanitized page title. The
     * internal task ID is deliberately not appended, so normal MediaStore
     * {@code .acdownload} partial rows and final {@code .mp4}/{@code .ts} or
     * direct-extension names show the page title without a hex task ID.
     * Collision-safe internal cache/temp identity remains {@code fileBase}.
     */
    private static String visibleBase(DownloadTask t) {
        return sanitizeTitle(t.title);
    }

    static String canonicalUrl(String url) {
        try {
            URL u = new URL(url);
            String protocol = u.getProtocol() == null ? "" : u.getProtocol().toLowerCase(Locale.US);
            String host = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.US);
            int port = u.getPort();
            String authority = host + (port > 0 ? ":" + port : "");
            String path = u.getPath() == null ? "" : u.getPath();
            String query = u.getQuery();
            return protocol + "://" + authority + path + (query != null ? "?" + query : "");
        } catch (Throwable t) {
            return url;
        }
    }

    private static boolean looksLikeHls(String url) {
        String lower = url.toLowerCase(Locale.US);
        return lower.contains(".m3u8") || lower.contains("/m3u8/") || lower.contains("/m3u8?");
    }

    private static String directExtension(String url) {
        String lower = url.toLowerCase(Locale.US);
        if (lower.contains(".flv")) return ".flv";
        if (lower.contains(".ts")) return ".ts";
        return ".mp4";
    }

    private static String mimeFor(String extension) {
        if (".flv".equals(extension)) return "video/x-flv";
        if (".ts".equals(extension)) return "video/mp2t";
        return "video/mp4";
    }

    static String formatBytes(long bytes) {
        if (bytes >= 1024L * 1024L) {
            return String.format(Locale.US, "%.1f MB", bytes / (1024d * 1024d));
        }
        return String.format(Locale.US, "%.1f KB", bytes / 1024d);
    }

    private static String message(Throwable t) {
        String value = t.getMessage();
        return value == null || value.isEmpty() ? t.getClass().getSimpleName() : value;
    }

    private File cacheDir() throws IOException {
        File dir = cacheDir;
        if (dir == null) {
            dir = new File(context.getCacheDir(), "acfan_downloads");
            if (!dir.exists() && !dir.mkdirs()) throw new IOException("无法创建临时目录");
            cacheDir = dir;
        }
        return dir;
    }

    private void cleanCacheDir() {
        File dir = new File(context.getCacheDir(), "acfan_downloads");
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) deleteQuietly(f);
    }

    private static void deleteQuietly(File file) {
        if (file != null && file.exists() && !file.delete()) file.deleteOnExit();
    }

    private void copyWithProgress(InputStream in, FileOutputStream out, long total,
                                  DownloadTask t, int startPercent, int endPercent,
                                  String detail) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        long copied = 0;
        long lastUpdate = 0;
        int lastPercent = -2;
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
            copied += read;
            long now = System.currentTimeMillis();
            int percent = total > 0
                    ? startPercent + (int) Math.min(endPercent - startPercent,
                    copied * (endPercent - startPercent) / total)
                    : -1;
            if (percent != lastPercent || now - lastUpdate >= 500L) {
                t.detail = detail;
                t.percent = percent;
                progress(t, false);
                lastPercent = percent;
                lastUpdate = now;
            }
        }
    }
}
