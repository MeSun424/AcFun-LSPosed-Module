package com.acfan.purify;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.widget.Toast;

/**
 * Exported translucent command gateway from the injected UI / other packages into the
 * unexported {@link DownloadService}. Accepts only {@link DownloadContract} actions,
 * requests {@code POST_NOTIFICATIONS} once for enqueues, then forwards the explicit
 * service intent regardless of grant/denial. After a successful enqueue it opens the
 * module download manager so the injected button leads straight to the module popup.
 */
public final class DownloadGatewayActivity extends Activity {
    private static final String TAG = "AcFanDownload";
    private static final int REQUEST_NOTIFICATIONS = 1001;

    private Intent pendingServiceIntent;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent incoming = getIntent();
        String action = incoming == null ? null : incoming.getAction();
        if (!isContractAction(action)) {
            finish();
            return;
        }
        if (DownloadContract.ACTION_ENQUEUE.equals(action)) {
            String url = incoming.getStringExtra(DownloadContract.EXTRA_URL);
            String title = incoming.getStringExtra(DownloadContract.EXTRA_TITLE);
            if (!isValidUrl(url) || title == null || title.trim().isEmpty()) {
                toast("下载参数无效");
                finish();
                return;
            }
            Intent service = DownloadContract.serviceIntent(DownloadContract.ACTION_ENQUEUE);
            service.putExtra(DownloadContract.EXTRA_URL, url);
            service.putExtra(DownloadContract.EXTRA_TITLE, title.trim());
            if (Build.VERSION.SDK_INT >= 33
                    && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                pendingServiceIntent = service;
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},
                        REQUEST_NOTIFICATIONS);
                return;
            }
            startServiceSafely(service);
            openManager();
            return;
        }
        if (DownloadContract.ACTION_OPEN_MANAGER.equals(action)) {
            openManager();
            finish();
            return;
        }
        Intent service = DownloadContract.serviceIntent(action);
        long taskId = incoming.getLongExtra(DownloadContract.EXTRA_TASK_ID, -1L);
        if (taskId > 0) service.putExtra(DownloadContract.EXTRA_TASK_ID, taskId);
        startServiceSafely(service);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_NOTIFICATIONS && pendingServiceIntent != null) {
            Intent service = pendingServiceIntent;
            pendingServiceIntent = null;
            // Continue regardless of grant/denial.
            startServiceSafely(service);
            openManager();
        } else {
            finish();
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (pendingServiceIntent != null) {
            outState.putParcelable("pending_service", pendingServiceIntent);
        }
    }

    @Override
    protected void onRestoreInstanceState(Bundle savedInstanceState) {
        super.onRestoreInstanceState(savedInstanceState);
        if (pendingServiceIntent == null && savedInstanceState != null) {
            pendingServiceIntent = savedInstanceState.getParcelable("pending_service");
        }
    }

    private void startServiceSafely(Intent service) {
        try {
            startForegroundService(service);
        } catch (RuntimeException t) {
            // ForegroundServiceStartNotAllowedException / SecurityException / runtime failures
            Log.w(TAG, "start foreground service failed: " + t);
            toast("无法启动下载服务: " + message(t));
        } finally {
            finish();
        }
    }

    /** Opens the module manager Activity without starting the service. */
    private void openManager() {
        try {
            Intent manager = DownloadContract.managerIntent();
            startActivity(manager);
        } catch (Throwable t) {
            Log.w(TAG, "open manager failed: " + t);
        }
    }

    private static boolean isContractAction(String action) {
        return DownloadContract.ACTION_ENQUEUE.equals(action)
                || DownloadContract.ACTION_OPEN_MANAGER.equals(action)
                || DownloadContract.ACTION_QUERY.equals(action)
                || DownloadContract.ACTION_PAUSE.equals(action)
                || DownloadContract.ACTION_RESUME.equals(action)
                || DownloadContract.ACTION_CANCEL.equals(action)
                || DownloadContract.ACTION_DISMISS.equals(action);
    }

    private static boolean isValidUrl(String url) {
        if (url == null) return false;
        String lower = url.toLowerCase(java.util.Locale.US);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false;
        try {
            java.net.URL parsed = new java.net.URL(url);
            return parsed.getHost() != null && !parsed.getHost().isEmpty();
        } catch (Throwable t) {
            return false;
        }
    }

    private void toast(String text) {
        try {
            Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
        }
    }

    private static String message(Throwable t) {
        String value = t.getMessage();
        return value == null || value.isEmpty() ? t.getClass().getSimpleName() : value;
    }
}
