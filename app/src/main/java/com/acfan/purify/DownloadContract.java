package com.acfan.purify;

import android.content.ComponentName;
import android.content.Intent;

/** Shared cross-process contract between the injected UI and the module downloader. */
public final class DownloadContract {
    public static final String MODULE_PACKAGE = "com.acfan.purify";
    public static final String TARGET_PACKAGE = "com.ouzwwb.ryftvrrc";

    public static final ComponentName GATEWAY_COMPONENT = new ComponentName(
            MODULE_PACKAGE, MODULE_PACKAGE + ".DownloadGatewayActivity");
    public static final ComponentName SERVICE_COMPONENT = new ComponentName(
            MODULE_PACKAGE, MODULE_PACKAGE + ".DownloadService");
    public static final ComponentName MANAGER_COMPONENT = new ComponentName(
            MODULE_PACKAGE, MODULE_PACKAGE + ".DownloadManagerActivity");

    public static final String ACTION_ENQUEUE = MODULE_PACKAGE + ".action.ENQUEUE";
    public static final String ACTION_OPEN_MANAGER = MODULE_PACKAGE + ".action.OPEN_MANAGER";
    public static final String ACTION_QUERY = MODULE_PACKAGE + ".action.QUERY";
    public static final String ACTION_PAUSE = MODULE_PACKAGE + ".action.PAUSE";
    public static final String ACTION_RESUME = MODULE_PACKAGE + ".action.RESUME";
    public static final String ACTION_CANCEL = MODULE_PACKAGE + ".action.CANCEL";
    public static final String ACTION_DISMISS = MODULE_PACKAGE + ".action.DISMISS";
    public static final String ACTION_STATUS = MODULE_PACKAGE + ".action.STATUS";

    public static final String EXTRA_URL = "url";
    public static final String EXTRA_TITLE = "title";
    public static final String EXTRA_TASK_ID = "task_id";
    public static final String EXTRA_SNAPSHOT = "snapshot";
    public static final String EXTRA_MESSAGE = "message";
    public static final String EXTRA_NOTIFICATIONS_ENABLED = "notifications_enabled";

    public static final String STATE_QUEUED = "queued";
    public static final String STATE_RUNNING = "running";
    public static final String STATE_PAUSED = "paused";
    public static final String STATE_COMPLETED = "completed";
    public static final String STATE_FAILED = "failed";
    public static final String STATE_CANCELLED = "cancelled";

    private DownloadContract() {
    }

    public static Intent gatewayIntent(String action) {
        return new Intent(action).setComponent(GATEWAY_COMPONENT);
    }

    public static Intent serviceIntent(String action) {
        return new Intent(action).setComponent(SERVICE_COMPONENT);
    }

    /** Explicit module Activity intent that opens the download manager surface. */
    public static Intent managerIntent() {
        return new Intent(ACTION_OPEN_MANAGER)
                .setComponent(MANAGER_COMPONENT)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
    }

    public static boolean isTerminal(String state) {
        return STATE_COMPLETED.equals(state)
                || STATE_FAILED.equals(state)
                || STATE_CANCELLED.equals(state);
    }
}
