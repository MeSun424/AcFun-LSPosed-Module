package com.acfan.purify;

import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.util.Log;
import android.widget.Toast;

/**
 * Thin cross-process client for the module-owned download service.
 *
 * <p>This class lives in the target app process and never performs network,
 * crypto, MediaStore, remux or executor work. It only forwards user commands
 * to the exported module {@code DownloadGatewayActivity} through
 * {@link DownloadContract#gatewayIntent(String)}; the gateway then starts the
 * unexported module service and opens the module download manager. All
 * persistent status/management UI lives in the module process, not here.</p>
 */
public final class VideoDownloader {
    private static final String TAG = "PurifyDownload";

    private static final VideoDownloader INSTANCE = new VideoDownloader();

    private Application app;

    private VideoDownloader() {
    }

    /**
     * Initialize with the injected target {@link Application} context. Must be
     * called once before {@link #enqueue} / {@link #openManager} can launch the
     * module gateway.
     */
    public static void init(Application application) {
        INSTANCE.doInit(application);
    }

    private synchronized void doInit(Application application) {
        if (application == null) return;
        if (app != null) return;
        app = application;
    }

    /**
     * Enqueue a new download of the current URL/title. The gateway forwards the
     * enqueue to the module service and then opens the module download manager.
     */
    public static void enqueue(String url, String title) {
        INSTANCE.send(DownloadContract.ACTION_ENQUEUE, intent -> {
            intent.putExtra(DownloadContract.EXTRA_URL, url == null ? "" : url);
            intent.putExtra(DownloadContract.EXTRA_TITLE,
                    title == null ? "" : title);
        });
    }

    /** Open the module download manager without enqueuing a new task. */
    public static void openManager() {
        INSTANCE.send(DownloadContract.ACTION_OPEN_MANAGER, null);
    }

    private interface ExtraFiller {
        void fill(Intent intent);
    }

    private void send(String action, ExtraFiller filler) {
        final Application context = app;
        if (context == null) return;
        try {
            Intent intent = DownloadContract.gatewayIntent(action)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                            | Intent.FLAG_ACTIVITY_NO_ANIMATION);
            if (filler != null) filler.fill(intent);
            context.startActivity(intent);
        } catch (Throwable t) {
            Log.e(TAG, "command " + action + " failed: " + t);
            toast(context, "下载操作失败: " + message(t));
        }
    }

    private static void toast(Context context, String text) {
        try {
            Toast.makeText(context, text, Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
        }
    }

    private static String message(Throwable t) {
        String value = t.getMessage();
        return value == null || value.isEmpty()
                ? t.getClass().getSimpleName() : value;
    }
}
