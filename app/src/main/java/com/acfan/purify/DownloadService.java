package com.acfan.purify;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.Log;

import java.util.List;

/**
 * Module-owned unexported {@code dataSync} foreground service.
 *
 * <p>Owns the persistent download engine, notification surface and package-targeted status
 * broadcasts. {@code startForeground} runs before any parsing/persistence/network work;
 * commands are forwarded by {@link DownloadGatewayActivity} or notification
 * {@code PendingIntent}s. Restartable with {@link Service#START_STICKY}; never auto-starts.
 */
public final class DownloadService extends Service implements DownloadEngine.Listener {
    private static final String TAG = "AcFanDownload";

    private DownloadEngine engine;
    private DownloadNotifier notifier;
    private boolean foregroundStarted;
    private long lastStatusAt;

    @Override
    public void onCreate() {
        super.onCreate();
        notifier = new DownloadNotifier(this);
        notifier.setSuppressFinals(true);
        engine = new DownloadEngine(this, this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        ensureForeground();
        engine.restore(); // idempotent; reloads unfinished tasks on service recreation
        if (intent != null) {
            String action = intent.getAction();
            if (DownloadContract.ACTION_ENQUEUE.equals(action)) {
                String url = intent.getStringExtra(DownloadContract.EXTRA_URL);
                String title = intent.getStringExtra(DownloadContract.EXTRA_TITLE);
                if (url != null && title != null) engine.enqueue(url, title);
            } else if (DownloadContract.ACTION_QUERY.equals(action)) {
                engine.forceStatus("已刷新");
            } else if (DownloadContract.ACTION_PAUSE.equals(action)) {
                engine.pause(intent.getLongExtra(DownloadContract.EXTRA_TASK_ID, -1L));
            } else if (DownloadContract.ACTION_RESUME.equals(action)) {
                engine.resume(intent.getLongExtra(DownloadContract.EXTRA_TASK_ID, -1L));
            } else if (DownloadContract.ACTION_CANCEL.equals(action)) {
                engine.cancel(intent.getLongExtra(DownloadContract.EXTRA_TASK_ID, -1L));
            } else if (DownloadContract.ACTION_DISMISS.equals(action)) {
                engine.dismiss(intent.getLongExtra(DownloadContract.EXTRA_TASK_ID, -1L));
            } else {
                engine.forceStatus(null);
            }
        } else {
            engine.forceStatus(null);
        }
        notifier.setSuppressFinals(false);
        // Decide idleness only after the command has been applied. Stopping from restore()
        // would race a first ENQUEUE and interrupt the worker it just created.
        if (!engine.hasPendingWork()) maybeStop();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (engine != null) engine.shutdown();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ------------------------------------------------------------ engine listener

    @Override
    public void onEngineChanged(String message, boolean force) {
        updateNotifications();
        sendStatus(message, force);
    }

    @Override
    public void onEngineIdle() {
        maybeStop();
    }

    @Override
    public boolean isNotificationsEnabled() {
        return notifier != null && notifier.enabled();
    }

    // ------------------------------------------------------------ internals

    private void ensureForeground() {
        if (foregroundStarted) return;
        foregroundStarted = true;
        List<DownloadTask> tasks = engine == null
                ? java.util.Collections.emptyList() : engine.snapshotTasks();
        Notification notification = notifier.foregroundNotification(tasks);
        startForeground(DownloadNotifier.NOTIF_FOREGROUND, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
    }

    private void updateNotifications() {
        if (notifier == null || engine == null) return;
        List<DownloadTask> tasks = engine.snapshotTasks();
        notifier.update(tasks);
        Notification summary = notifier.foregroundNotification(tasks);
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.notify(DownloadNotifier.NOTIF_FOREGROUND, summary);
    }

    private void sendStatus(String message, boolean force) {
        if (engine == null) return;
        long now = SystemClock.elapsedRealtime();
        if (!force && now - lastStatusAt < 300L) return;
        lastStatusAt = now;
        String snapshot = engine.snapshotJson(message);
        if (snapshot == null) return;
        sendStatusTo(DownloadContract.TARGET_PACKAGE, snapshot);
        sendStatusTo(DownloadContract.MODULE_PACKAGE, snapshot);
    }

    private void sendStatusTo(String targetPackage, String snapshot) {
        Intent broadcast = new Intent(DownloadContract.ACTION_STATUS);
        broadcast.setPackage(targetPackage);
        broadcast.putExtra(DownloadContract.EXTRA_SNAPSHOT, snapshot);
        try {
            sendBroadcast(broadcast);
        } catch (Throwable t) {
            Log.w(TAG, "status broadcast to " + targetPackage + " failed: " + t);
        }
    }

    private void maybeStop() {
        if (engine != null && engine.hasPendingWork()) return;
        try {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } catch (Throwable ignored) {
        }
        stopSelf();
    }
}
