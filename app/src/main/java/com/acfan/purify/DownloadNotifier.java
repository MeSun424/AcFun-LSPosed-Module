package com.acfan.purify;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Download progress notifications: one ongoing foreground summary plus per-task progress
 * with pause/resume/cancel actions. Finished/failed progress notifications are replaced
 * immediately by a concise auto-cancel result notification.
 */
final class DownloadNotifier {
    static final int NOTIF_FOREGROUND = 1000;
    static final String CHANNEL_ID = "downloads";

    private final Context context;
    private final NotificationManager nm;
    private final Map<Long, Integer> progressIds = new HashMap<>();
    private final Set<Long> postedFinal = new HashSet<>();
    private boolean suppressFinals;
    private int nextId = 2000;

    DownloadNotifier(Context context) {
        this.context = context.getApplicationContext();
        this.nm = (NotificationManager) this.context.getSystemService(Context.NOTIFICATION_SERVICE);
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "下载进度", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("AcFan 视频下载进度");
        nm.createNotificationChannel(channel);
        // Drop stale progress notifications from a previous service incarnation.
        nm.cancelAll();
    }

    boolean enabled() {
        return nm.areNotificationsEnabled();
    }

    void setSuppressFinals(boolean value) {
        suppressFinals = value;
    }

    Notification foregroundNotification(List<DownloadTask> tasks) {
        int running = 0;
        int queued = 0;
        int retrying = 0;
        int paused = 0;
        String firstTitle = null;
        for (DownloadTask t : tasks) {
            String s = t.state;
            if (DownloadContract.STATE_RUNNING.equals(s)) {
                running++;
                if (firstTitle == null) firstTitle = t.title;
            } else if (DownloadContract.STATE_QUEUED.equals(s)) {
                if (t.nextRetryAt != 0) {
                    retrying++;
                } else {
                    queued++;
                }
            } else if (DownloadContract.STATE_PAUSED.equals(s)) {
                paused++;
            }
        }
        String text;
        if (running > 0 && (queued > 0 || retrying > 0)) {
            text = "正在下载 " + running + " 个任务 · 排队 " + (queued + retrying);
        } else if (running > 0) {
            text = "正在下载 " + running + " 个任务";
        } else if (paused > 0) {
            text = "已暂停 " + paused + " 个任务";
        } else if (retrying > 0) {
            text = "等待自动重试 " + retrying + " 个任务";
        } else if (queued > 0) {
            text = "排队 " + queued + " 个任务";
        } else {
            text = "下载服务运行中";
        }
        if (firstTitle != null) text = text + " · " + firstTitle;
        return new Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("AcFan 下载")
                .setContentText(text)
                .setContentIntent(managerIntent())
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_PROGRESS)
                .build();
    }

    void update(List<DownloadTask> tasks) {
        if (!enabled()) return;
        for (DownloadTask t : tasks) {
            String s = t.state;
            boolean retryWaiting = DownloadContract.STATE_QUEUED.equals(s)
                    && t.nextRetryAt != 0;
            if (DownloadContract.STATE_RUNNING.equals(s)
                    || DownloadContract.STATE_PAUSED.equals(s)
                    || retryWaiting) {
                Integer id = progressIds.get(t.id);
                if (id == null) {
                    id = nextId++;
                    progressIds.put(t.id, id);
                }
                nm.notify(id, progressNotification(t));
            } else if (DownloadContract.isTerminal(s)) {
                Integer id = progressIds.remove(t.id);
                if (id != null) nm.cancel(id);
                if (!suppressFinals && !postedFinal.contains(t.id)) {
                    postedFinal.add(t.id);
                    nm.notify(nextId++, finalNotification(t));
                }
            }
        }
    }

    private Notification progressNotification(DownloadTask t) {
        Notification.Builder b = new Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(t.title)
                .setContentText(t.detail)
                .setContentIntent(managerIntent())
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_PROGRESS);
        if (t.percent >= 0) {
            b.setProgress(100, Math.min(100, t.percent), false);
        } else {
            b.setProgress(0, 0, true);
        }
        if (DownloadContract.STATE_RUNNING.equals(t.state)) {
            b.addAction(0, "暂停", serviceAction(DownloadContract.ACTION_PAUSE, t.id, 1));
            b.addAction(0, "取消", serviceAction(DownloadContract.ACTION_CANCEL, t.id, 2));
        } else if (DownloadContract.STATE_PAUSED.equals(t.state)) {
            b.addAction(0, "继续", serviceAction(DownloadContract.ACTION_RESUME, t.id, 3));
            b.addAction(0, "取消", serviceAction(DownloadContract.ACTION_CANCEL, t.id, 4));
        } else if (DownloadContract.STATE_QUEUED.equals(t.state) && t.nextRetryAt != 0) {
            b.addAction(0, "立即重试", serviceAction(DownloadContract.ACTION_RESUME, t.id, 5));
            b.addAction(0, "取消", serviceAction(DownloadContract.ACTION_CANCEL, t.id, 6));
        }
        return b.build();
    }

    private Notification finalNotification(DownloadTask t) {
        boolean success = DownloadContract.STATE_COMPLETED.equals(t.state);
        int icon = success
                ? android.R.drawable.stat_sys_download_done
                : android.R.drawable.stat_notify_error;
        String text = success ? "下载完成 · Download/AcFan" : t.detail;
        return new Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(icon)
                .setContentTitle(t.title)
                .setContentText(text)
                .setContentIntent(managerIntent())
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setCategory(success
                        ? Notification.CATEGORY_STATUS : Notification.CATEGORY_ERROR)
                .build();
    }

    /** Immutable content intent that opens the module download manager. */
    private PendingIntent managerIntent() {
        Intent intent = DownloadContract.managerIntent();
        // requestCode is shared across notifications: every open-target is the manager and
        // the extras are identical, so FLAG_UPDATE_CURRENT keeps a single stable intent.
        return PendingIntent.getActivity(context, 9000, intent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private PendingIntent serviceAction(String action, long taskId, int slot) {
        Intent intent = DownloadContract.serviceIntent(action);
        intent.putExtra(DownloadContract.EXTRA_TASK_ID, taskId);
        // requestCode must be unique per (task, action) because extras are not part of
        // PendingIntent identity.
        int requestCode = (int) (taskId * 4L + slot);
        return PendingIntent.getForegroundService(context, requestCode, intent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }
}
