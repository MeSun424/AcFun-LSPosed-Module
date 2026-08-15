package com.acfan.purify;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.Interpolator;
import android.view.animation.TranslateAnimation;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Module-owned download management surface.
 *
 * <p>A quiet, dismissible bottom-sheet Activity rendered entirely in code (the module has no
 * XML resources). It subscribes to the package-targeted {@link DownloadContract#ACTION_STATUS}
 * broadcasts, queries the service on start so a missed initial broadcast is harmless, and
 * forwards pause/resume/cancel/dismiss commands to the unexported foreground service. The
 * sheet never performs network or download work itself and closes without disturbing the
 * ongoing downloads.
 */
public final class DownloadManagerActivity extends Activity {
    private static final String TAG = "AcFanDownload";

    private static final int SCRIM_COLOR = 0x8A000000;
    private static final int SHEET_COLOR = Color.rgb(247, 248, 250);
    private static final int ROW_COLOR = Color.WHITE;
    private static final int TITLE_COLOR = Color.rgb(28, 31, 35);
    private static final int SUBTITLE_COLOR = Color.rgb(99, 105, 112);
    private static final int DIVIDER_COLOR = Color.rgb(226, 229, 233);

    private static final int COLOR_RUNNING = Color.rgb(20, 112, 156);
    private static final int COLOR_QUEUED = Color.rgb(103, 111, 121);
    private static final int COLOR_PAUSED = Color.rgb(190, 111, 18);
    private static final int COLOR_COMPLETED = Color.rgb(29, 137, 83);
    private static final int COLOR_FAILED = Color.rgb(190, 55, 49);
    private static final int COLOR_CANCELLED = Color.rgb(117, 121, 126);
    private static final int COLOR_PRIMARY = Color.rgb(20, 112, 156);
    private static final int COLOR_DANGER = Color.rgb(190, 55, 49);
    private static final int COLOR_NEUTRAL = Color.rgb(91, 98, 107);
    private static final int MESSAGE_COLOR = Color.rgb(235, 243, 247);

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private final BroadcastReceiver statusReceiver = new StatusReceiver();
    private final Map<Long, TaskInfo> tasks = new LinkedHashMap<>();

    private LinearLayout sheet;
    private LinearLayout tasksContainer;
    private LinearLayout messageBar;
    private TextView summaryLine;
    private TextView statusLine;
    private TextView emptyView;
    private View scrim;
    private boolean registered;
    private boolean notificationsEnabled = true;
    private boolean dismissing;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        configureWindow();
        if (Build.VERSION.SDK_INT >= 23) {
            getWindow().setStatusBarColor(Color.TRANSPARENT);
            getWindow().setNavigationBarColor(Color.TRANSPARENT);
        }
        if (Build.VERSION.SDK_INT >= 29) {
            getWindow().setNavigationBarDividerColor(Color.TRANSPARENT);
        }
        View content = buildContent();
        setContentView(content);
        sheet.startAnimation(enterAnimation());
        // onStart registers the receiver before querying, so the initial
        // snapshot cannot race this Activity's subscription.
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        queryService();
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (!registered) {
            try {
                IntentFilter filter = new IntentFilter(DownloadContract.ACTION_STATUS);
                if (Build.VERSION.SDK_INT >= 33) {
                    registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
                } else {
                    registerReceiver(statusReceiver, filter);
                }
                registered = true;
                // Re-query now that the receiver is live so a broadcast that raced the
                // registration (or was missed entirely) is recovered.
                queryService();
            } catch (Throwable t) {
                Log.w(TAG, "status receiver registration failed: " + t);
            }
        }
    }

    @Override
    protected void onStop() {
        if (registered) {
            try {
                unregisterReceiver(statusReceiver);
            } catch (Throwable ignored) {
            }
            registered = false;
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        MAIN.removeCallbacks(hideMessageRunnable);
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        dismissSheet();
    }

    // ------------------------------------------------------------ window / layout

    private void configureWindow() {
        Window window = getWindow();
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.setDimAmount(0f);
        window.addFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS);
        window.addFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false);
        }
    }

    private View buildContent() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.TRANSPARENT);

        // Scrim: clickable dim that also dismisses the sheet.
        scrim = new View(this);
        scrim.setBackgroundColor(SCRIM_COLOR);
        scrim.setOnClickListener(v -> dismissSheet());
        root.addView(scrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setBackground(roundedTop());
        sheet.setElevation(dp(this, 16));
        sheet.setClickable(true);

        View handle = new View(this);
        GradientDrawable handleBackground = new GradientDrawable();
        handleBackground.setColor(Color.rgb(198, 202, 207));
        handleBackground.setCornerRadius(dp(this, 2));
        handle.setBackground(handleBackground);
        LinearLayout.LayoutParams handleLp = new LinearLayout.LayoutParams(
                dp(this, 36), dp(this, 4));
        handleLp.gravity = Gravity.CENTER_HORIZONTAL;
        handleLp.topMargin = dp(this, 8);
        handleLp.bottomMargin = dp(this, 2);
        sheet.addView(handle, handleLp);

        // ---- header
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(this, 18), dp(this, 8), dp(this, 8), dp(this, 10));

        LinearLayout titleBlock = new LinearLayout(this);
        titleBlock.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText("视频下载");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19);
        title.setTextColor(TITLE_COLOR);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        titleBlock.addView(title, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        summaryLine = new TextView(this);
        summaryLine.setText("正在读取任务");
        summaryLine.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        summaryLine.setTextColor(SUBTITLE_COLOR);
        summaryLine.setPadding(0, dp(this, 2), 0, 0);
        titleBlock.addView(summaryLine, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        header.addView(titleBlock, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        ImageButton close = new ImageButton(this);
        close.setImageDrawable(new CloseIconDrawable(Color.rgb(90, 90, 90), this));
        close.setBackgroundColor(Color.TRANSPARENT);
        close.setPadding(dp(this, 8), dp(this, 8), dp(this, 8), dp(this, 8));
        close.setContentDescription("关闭");
        close.setOnClickListener(v -> dismissSheet());
        int closeSize = dp(this, 44);
        header.addView(close, new LinearLayout.LayoutParams(closeSize, closeSize));
        sheet.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        messageBar = new LinearLayout(this);
        messageBar.setOrientation(LinearLayout.HORIZONTAL);
        messageBar.setGravity(Gravity.CENTER_VERTICAL);
        messageBar.setPadding(dp(this, 12), dp(this, 8), dp(this, 6), dp(this, 8));
        GradientDrawable messageBackground = new GradientDrawable();
        messageBackground.setColor(MESSAGE_COLOR);
        messageBackground.setCornerRadius(dp(this, 6));
        messageBar.setBackground(messageBackground);

        statusLine = new TextView(this);
        statusLine.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        statusLine.setTextColor(Color.rgb(50, 78, 91));
        statusLine.setMaxLines(2);
        messageBar.addView(statusLine, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        ImageButton dismissMessage = iconButton(ControlIcon.CLOSE, "关闭提示",
                COLOR_NEUTRAL, v -> hideMessage());
        messageBar.addView(dismissMessage, new LinearLayout.LayoutParams(
                dp(this, 34), dp(this, 34)));
        LinearLayout.LayoutParams messageLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        messageLp.leftMargin = dp(this, 16);
        messageLp.rightMargin = dp(this, 16);
        messageLp.bottomMargin = dp(this, 8);
        messageBar.setVisibility(View.GONE);
        sheet.addView(messageBar, messageLp);

        // ---- scrollable task list
        int displayHeight = getResources().getDisplayMetrics().heightPixels;
        MaxHeightScrollView scroll = new MaxHeightScrollView(this,
                Math.min(dp(this, 560), Math.round(displayHeight * 0.60f)));
        scroll.setFillViewport(false);
        scroll.setBackgroundColor(SHEET_COLOR);

        LinearLayout scrollContent = new LinearLayout(this);
        scrollContent.setOrientation(LinearLayout.VERTICAL);
        scrollContent.setBackgroundColor(SHEET_COLOR);
        scrollContent.setGravity(Gravity.TOP);

        tasksContainer = new LinearLayout(this);
        tasksContainer.setOrientation(LinearLayout.VERTICAL);
        tasksContainer.setPadding(dp(this, 16), dp(this, 2), dp(this, 16), dp(this, 14));
        tasksContainer.setBackgroundColor(SHEET_COLOR);
        scrollContent.addView(tasksContainer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        emptyView = new TextView(this);
        emptyView.setText("还没有下载任务\n进入视频详情页即可开始下载");
        emptyView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        emptyView.setTextColor(SUBTITLE_COLOR);
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setLineSpacing(dp(this, 4), 1f);
        emptyView.setPadding(dp(this, 24), dp(this, 42), dp(this, 24), dp(this, 48));
        scrollContent.addView(emptyView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        scroll.addView(scrollContent, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        sheet.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Wrapper: stable max width, anchored to the bottom.
        FrameLayout wrapper = new FrameLayout(this);
        int margin = dp(this, 12);
        int displayWidth = getResources().getDisplayMetrics().widthPixels;
        int panelWidth = Math.min(dp(this, 520), Math.max(dp(this, 280),
                displayWidth - margin * 2));
        FrameLayout.LayoutParams panelLp = new FrameLayout.LayoutParams(
                panelWidth, ViewGroup.LayoutParams.WRAP_CONTENT);
        panelLp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        wrapper.addView(sheet, panelLp);

        sheet.setMinimumHeight(dp(this, 176));
        FrameLayout.LayoutParams wrapperLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        root.addView(wrapper, wrapperLp);

        applyBottomInset(wrapper);
        return root;
    }

    private void applyBottomInset(View wrapper) {
        if (Build.VERSION.SDK_INT >= 29) {
            wrapper.setOnApplyWindowInsetsListener((v, insets) -> {
                int bottom = insets.getSystemWindowInsetBottom();
                ViewGroup.MarginLayoutParams lp =
                        (ViewGroup.MarginLayoutParams) sheet.getLayoutParams();
                lp.bottomMargin = bottom > 0 ? bottom : dp(this, 8);
                sheet.setLayoutParams(lp);
                return insets;
            });
        }
    }

    private GradientDrawable roundedTop() {
        float radius = dp(this, 8);
        GradientDrawable d = new GradientDrawable();
        d.setColor(SHEET_COLOR);
        d.setCornerRadius(radius);
        return d;
    }

    private GradientDrawable roundedRow() {
        float radius = dp(this, 6);
        GradientDrawable d = new GradientDrawable();
        d.setColor(ROW_COLOR);
        d.setCornerRadius(radius);
        d.setStroke(dp(this, 1), DIVIDER_COLOR);
        return d;
    }

    private android.view.animation.Animation enterAnimation() {
        TranslateAnimation anim = new TranslateAnimation(
                android.view.animation.Animation.RELATIVE_TO_SELF, 0f,
                android.view.animation.Animation.RELATIVE_TO_SELF, 0f,
                android.view.animation.Animation.RELATIVE_TO_SELF, 1f,
                android.view.animation.Animation.RELATIVE_TO_SELF, 0f);
        anim.setDuration(240L);
        Interpolator dec = new DecelerateInterpolator(1.2f);
        anim.setInterpolator(dec);
        return anim;
    }

    private android.view.animation.Animation exitAnimation() {
        TranslateAnimation anim = new TranslateAnimation(
                android.view.animation.Animation.RELATIVE_TO_SELF, 0f,
                android.view.animation.Animation.RELATIVE_TO_SELF, 0f,
                android.view.animation.Animation.RELATIVE_TO_SELF, 0f,
                android.view.animation.Animation.RELATIVE_TO_SELF, 1f);
        anim.setDuration(200L);
        Interpolator dec = new DecelerateInterpolator(1.4f);
        anim.setInterpolator(dec);
        return anim;
    }

    /** Close the sheet only; downloads continue in the service and notification. */
    private void dismissSheet() {
        if (dismissing) return;
        dismissing = true;
        try {
            if (sheet != null && sheet.getHeight() > 0) {
                sheet.animate()
                        .translationY(sheet.getHeight() + dp(this, 24))
                        .setDuration(180L)
                        .withEndAction(this::finishWithoutTransition)
                        .start();
                if (scrim != null) scrim.animate().alpha(0f).setDuration(180L).start();
                return;
            }
        } catch (Throwable ignored) {
        }
        finishWithoutTransition();
    }

    private void finishWithoutTransition() {
        finish();
        overridePendingTransition(0, 0);
    }

    private static int dp(Context context, float value) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, context.getResources().getDisplayMetrics());
    }

    // ------------------------------------------------------------ service commands

    private void queryService() {
        sendToService(DownloadContract.ACTION_QUERY, -1L);
    }

    private void sendToService(String action, long taskId) {
        try {
            Intent intent = DownloadContract.serviceIntent(action);
            if (taskId > 0) intent.putExtra(DownloadContract.EXTRA_TASK_ID, taskId);
            startForegroundService(intent);
        } catch (Throwable t) {
            Log.w(TAG, "start foreground service failed for " + action + ": " + t);
            toast("无法连接下载服务: " + message(t));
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

    // ------------------------------------------------------------ snapshot

    private final class StatusReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null
                    || !DownloadContract.ACTION_STATUS.equals(intent.getAction())) {
                return;
            }
            String raw = intent.getStringExtra(DownloadContract.EXTRA_SNAPSHOT);
            if (raw == null) return;
            applySnapshot(raw);
        }
    }

    private void applySnapshot(String raw) {
        try {
            JSONObject root = new JSONObject(raw);
            List<TaskInfo> parsed = new ArrayList<>();
            JSONArray arr = root.optJSONArray("tasks");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject item = arr.optJSONObject(i);
                    if (item != null) parsed.add(TaskInfo.parse(item));
                }
            }
            tasks.clear();
            for (TaskInfo info : parsed) {
                tasks.put(info.id, info);
            }
            notificationsEnabled = root.optBoolean("notificationsEnabled", true);
            String message = root.optString("message", null);
            render(message);
        } catch (Throwable t) {
            Log.w(TAG, "malformed manager snapshot ignored: " + t);
        }
    }

    private void render(String message) {
        updateSummary();
        if (tasks.isEmpty()) {
            tasksContainer.removeAllViews();
            tasksContainer.setVisibility(View.GONE);
            emptyView.setVisibility(View.VISIBLE);
        } else {
            tasksContainer.setVisibility(View.VISIBLE);
            emptyView.setVisibility(View.GONE);
            // Rebuild the whole list; rows are lightweight and stateless.
            tasksContainer.removeAllViews();
            for (TaskInfo info : tasks.values()) {
                LinearLayout row = buildRow(info);
                LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                rowLp.bottomMargin = dp(this, 8);
                tasksContainer.addView(row, rowLp);
            }
        }
        if (message != null && !message.isEmpty() && !"已刷新".equals(message)) {
            showMessage(message);
        } else if (!notificationsEnabled) {
            showMessage("通知权限未开启，后台下载仍会继续，但通知栏不会显示进度");
        }
    }

    private void updateSummary() {
        int running = 0;
        int queued = 0;
        int retrying = 0;
        int paused = 0;
        int completed = 0;
        for (TaskInfo info : tasks.values()) {
            if (DownloadContract.STATE_RUNNING.equals(info.state)) running++;
            else if (isRetryWaiting(info)) retrying++;
            else if (DownloadContract.STATE_QUEUED.equals(info.state)) queued++;
            else if (DownloadContract.STATE_PAUSED.equals(info.state)) paused++;
            else if (DownloadContract.STATE_COMPLETED.equals(info.state)) completed++;
        }
        List<String> parts = new ArrayList<>();
        if (running > 0) parts.add(running + " 个下载中");
        if (queued > 0) parts.add(queued + " 个等待");
        if (retrying > 0) parts.add(retrying + " 个待重试");
        if (paused > 0) parts.add(paused + " 个暂停");
        if (running == 0 && queued == 0 && paused == 0 && completed > 0) {
            parts.add(completed + " 个已完成");
        }
        if (parts.isEmpty()) {
            summaryLine.setText(tasks.isEmpty() ? "任务会在后台继续" : "共 " + tasks.size() + " 个任务");
        } else {
            summaryLine.setText(TextUtils.join("  ·  ", parts));
        }
    }

    private void showMessage(String message) {
        if (messageBar == null || statusLine == null) return;
        statusLine.setText(message);
        messageBar.setVisibility(View.VISIBLE);
        messageBar.setAlpha(1f);
        MAIN.removeCallbacks(hideMessageRunnable);
        MAIN.postDelayed(hideMessageRunnable, 3200L);
    }

    private final Runnable hideMessageRunnable = this::hideMessage;

    private void hideMessage() {
        MAIN.removeCallbacks(hideMessageRunnable);
        if (messageBar != null) messageBar.setVisibility(View.GONE);
    }

    // ------------------------------------------------------------ row UI

    private LinearLayout buildRow(final TaskInfo info) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(this, 14), dp(this, 13), dp(this, 12), dp(this, 10));
        row.setBackground(roundedRow());

        // title + state badge
        LinearLayout titleLine = new LinearLayout(this);
        titleLine.setOrientation(LinearLayout.HORIZONTAL);
        titleLine.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(this);
        title.setText(info.title == null || info.title.isEmpty() ? "(无标题)" : info.title);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        title.setTextColor(TITLE_COLOR);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        titleLine.addView(title, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView state = new TextView(this);
        state.setText(isRetryWaiting(info) ? "待重试" : stateLabel(info.state));
        state.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        state.setTextColor(stateColor(info.state));
        state.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        state.setPadding(dp(this, 8), dp(this, 2), dp(this, 8), dp(this, 2));
        state.setBackground(stateBadge(info.state));
        titleLine.addView(state, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        row.addView(titleLine, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView detail = new TextView(this);
        String counts = countsText(info);
        String detailValue = detailText(info);
        detail.setText(counts == null ? detailValue : detailValue + "  ·  " + counts);
        detail.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        detail.setTextColor(SUBTITLE_COLOR);
        detail.setPadding(0, dp(this, 5), 0, 0);
        detail.setMaxLines(2);
        detail.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(detail, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        boolean running = DownloadContract.STATE_RUNNING.equals(info.state);
        if (running || DownloadContract.STATE_PAUSED.equals(info.state)
                || DownloadContract.STATE_QUEUED.equals(info.state)) {
            ProgressBar progress = new ProgressBar(this, null,
                    android.R.attr.progressBarStyleHorizontal);
            progress.setMax(100);
            if (info.percent >= 0) {
                progress.setIndeterminate(false);
                progress.setProgress(Math.min(100, info.percent));
            } else {
                progress.setIndeterminate(true);
            }
            progress.setProgressTintList(android.content.res.ColorStateList.valueOf(
                    stateColor(info.state)));
            progress.setProgressBackgroundTintList(
                    android.content.res.ColorStateList.valueOf(Color.rgb(0xE6, 0xE6, 0xE6)));
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(this, 4));
            plp.topMargin = dp(this, 10);
            row.addView(progress, plp);
        }

        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        controls.setGravity(Gravity.RIGHT);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.topMargin = dp(this, 6);
        row.addView(controls, clp);
        addControls(controls, info);

        return row;
    }

    private void addControls(LinearLayout controls, final TaskInfo info) {
        final String state = info.state;
        if (DownloadContract.STATE_RUNNING.equals(state)) {
            addAction(controls, ControlIcon.PAUSE, "暂停下载", COLOR_PRIMARY,
                    v -> sendToService(DownloadContract.ACTION_PAUSE, info.id));
            addAction(controls, ControlIcon.CLOSE, "取消下载", COLOR_DANGER,
                    v -> sendToService(DownloadContract.ACTION_CANCEL, info.id));
        } else if (DownloadContract.STATE_PAUSED.equals(state)
                || DownloadContract.STATE_FAILED.equals(state)) {
            addAction(controls, ControlIcon.PLAY, "继续下载", COLOR_PRIMARY,
                    v -> sendToService(DownloadContract.ACTION_RESUME, info.id));
            addAction(controls, ControlIcon.CLOSE, "取消下载", COLOR_DANGER,
                    v -> sendToService(DownloadContract.ACTION_CANCEL, info.id));
        } else if (DownloadContract.STATE_QUEUED.equals(state)) {
            if (isRetryWaiting(info)) {
                addAction(controls, ControlIcon.PLAY, "立即重试", COLOR_PRIMARY,
                        v -> sendToService(DownloadContract.ACTION_RESUME, info.id));
            }
            addAction(controls, ControlIcon.CLOSE, "取消下载", COLOR_DANGER,
                    v -> sendToService(DownloadContract.ACTION_CANCEL, info.id));
        } else if (DownloadContract.STATE_COMPLETED.equals(state)
                || DownloadContract.STATE_CANCELLED.equals(state)) {
            addAction(controls, ControlIcon.DELETE, "从列表移除", COLOR_NEUTRAL,
                    v -> sendToService(DownloadContract.ACTION_DISMISS, info.id));
        }
    }

    private void addAction(LinearLayout controls, ControlIcon icon, String description,
                           int color, View.OnClickListener listener) {
        ImageButton button = iconButton(icon, description, color, listener);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(this, 40), dp(this, 40));
        lp.leftMargin = dp(this, 6);
        controls.addView(button, lp);
    }

    private ImageButton iconButton(ControlIcon icon, String description, int color,
                                   View.OnClickListener listener) {
        ImageButton button = new ImageButton(this);
        button.setImageDrawable(new ControlIconDrawable(icon, color, this));
        button.setPadding(dp(this, 10), dp(this, 10), dp(this, 10), dp(this, 10));
        GradientDrawable d = new GradientDrawable();
        d.setColor(withAlpha(color, 18));
        d.setCornerRadius(dp(this, 6));
        button.setBackground(d);
        button.setContentDescription(description);
        if (Build.VERSION.SDK_INT >= 26) button.setTooltipText(description);
        button.setOnClickListener(listener);
        return button;
    }

    private GradientDrawable stateBadge(String state) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(withAlpha(stateColor(state), 24));
        d.setCornerRadius(dp(this, 6));
        return d;
    }

    private static int withAlpha(int color, int alpha) {
        return Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color));
    }

    // ------------------------------------------------------------ text helpers

    private static String stateLabel(String state) {
        if (DownloadContract.STATE_RUNNING.equals(state)) return "下载中";
        if (DownloadContract.STATE_QUEUED.equals(state)) return "排队中";
        if (DownloadContract.STATE_PAUSED.equals(state)) return "已暂停";
        if (DownloadContract.STATE_COMPLETED.equals(state)) return "已完成";
        if (DownloadContract.STATE_FAILED.equals(state)) return "失败";
        if (DownloadContract.STATE_CANCELLED.equals(state)) return "已取消";
        return state == null ? "" : state;
    }

    private static int stateColor(String state) {
        if (DownloadContract.STATE_RUNNING.equals(state)) return COLOR_RUNNING;
        if (DownloadContract.STATE_QUEUED.equals(state)) return COLOR_QUEUED;
        if (DownloadContract.STATE_PAUSED.equals(state)) return COLOR_PAUSED;
        if (DownloadContract.STATE_COMPLETED.equals(state)) return COLOR_COMPLETED;
        if (DownloadContract.STATE_FAILED.equals(state)) return COLOR_FAILED;
        return COLOR_CANCELLED;
    }

    private static String detailText(TaskInfo info) {
        String detail = info.detail == null ? "" : info.detail.trim();
        if (!detail.isEmpty()) return detail;
        return stateLabel(info.state);
    }

    /** Byte counts for direct downloads; segment counts for HLS when known. */
    private static String countsText(TaskInfo info) {
        if (DownloadContract.STATE_CANCELLED.equals(info.state)) return null;
        if ("hls".equals(info.kind)) {
            if (info.segmentCount > 0 && info.total > 0) {
                return "分片 " + Math.min(info.completed, info.total) + " / " + info.total;
            }
            if (info.segmentCount > 0) {
                return "分片 " + info.segmentCount;
            }
        }
        if (info.total > 0) {
            return formatBytes(info.completed) + " / " + formatBytes(info.total);
        }
        if (info.completed > 0) {
            return formatBytes(info.completed);
        }
        return null;
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024L) return bytes + " B";
        double value = bytes;
        String[] units = {"KB", "MB", "GB", "TB"};
        int unit = -1;
        while (value >= 1024d && unit < units.length - 1) {
            value /= 1024d;
            unit++;
        }
        return String.format(Locale.US, "%.1f %s", value, units[unit]);
    }

    // ------------------------------------------------------------ model

    private static final class TaskInfo {
        long id;
        String title;
        String state;
        String detail;
        int percent;
        long completed;
        long total;
        String kind;
        int segmentCount;
        int retryCount;
        long nextRetryAt;

        static TaskInfo parse(JSONObject o) {
            TaskInfo info = new TaskInfo();
            info.id = o.optLong("id");
            info.title = o.optString("title");
            info.state = o.optString("state", DownloadContract.STATE_QUEUED);
            info.detail = o.optString("detail");
            info.percent = o.optInt("percent", -1);
            info.completed = o.optLong("completed");
            info.total = o.optLong("total");
            info.kind = o.optString("kind", "direct");
            info.segmentCount = o.optInt("segmentCount", 0);
            info.retryCount = o.optInt("retryCount", 0);
            info.nextRetryAt = o.optLong("nextRetryAt", 0L);
            return info;
        }
    }

    private static boolean isRetryWaiting(TaskInfo info) {
        return info != null
                && DownloadContract.STATE_QUEUED.equals(info.state)
                && info.nextRetryAt > 0L;
    }

    /** Keeps a short task list compact while allowing longer queues to scroll. */
    private static final class MaxHeightScrollView extends ScrollView {
        private final int maxHeight;

        MaxHeightScrollView(Context context, int maxHeight) {
            super(context);
            this.maxHeight = maxHeight;
            setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
            setVerticalScrollBarEnabled(true);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int cappedHeight = MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.AT_MOST);
            super.onMeasure(widthMeasureSpec, cappedHeight);
        }
    }

    private enum ControlIcon { PLAY, PAUSE, CLOSE, DELETE }

    /** Small familiar action glyphs without adding a resource or UI dependency. */
    private static final class ControlIconDrawable extends Drawable {
        private final ControlIcon icon;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        ControlIconDrawable(ControlIcon icon, int color, Context context) {
            this.icon = icon;
            paint.setColor(color);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(context, 2));
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
        }

        @Override
        public void draw(Canvas canvas) {
            android.graphics.Rect b = getBounds();
            float cx = b.exactCenterX();
            float cy = b.exactCenterY();
            float size = Math.min(b.width(), b.height());
            float r = size * 0.27f;
            switch (icon) {
                case PLAY: {
                    paint.setStyle(Paint.Style.FILL);
                    android.graphics.Path path = new android.graphics.Path();
                    path.moveTo(cx - r * 0.65f, cy - r);
                    path.lineTo(cx + r, cy);
                    path.lineTo(cx - r * 0.65f, cy + r);
                    path.close();
                    canvas.drawPath(path, paint);
                    break;
                }
                case PAUSE:
                    paint.setStyle(Paint.Style.STROKE);
                    canvas.drawLine(cx - r * 0.48f, cy - r, cx - r * 0.48f, cy + r, paint);
                    canvas.drawLine(cx + r * 0.48f, cy - r, cx + r * 0.48f, cy + r, paint);
                    break;
                case CLOSE:
                    paint.setStyle(Paint.Style.STROKE);
                    canvas.drawLine(cx - r, cy - r, cx + r, cy + r, paint);
                    canvas.drawLine(cx + r, cy - r, cx - r, cy + r, paint);
                    break;
                case DELETE:
                    paint.setStyle(Paint.Style.STROKE);
                    float left = cx - r * 0.72f;
                    float right = cx + r * 0.72f;
                    float top = cy - r * 0.48f;
                    float bottom = cy + r;
                    canvas.drawRect(left, top, right, bottom, paint);
                    canvas.drawLine(cx - r, cy - r * 0.72f, cx + r, cy - r * 0.72f, paint);
                    canvas.drawLine(cx - r * 0.32f, cy - r, cx + r * 0.32f, cy - r, paint);
                    break;
            }
        }

        @Override
        public void setAlpha(int alpha) {
            paint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(android.graphics.ColorFilter colorFilter) {
            paint.setColorFilter(colorFilter);
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    /** Simple programmatic X close icon; avoids vector/resource dependencies. */
    private static final class CloseIconDrawable extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        CloseIconDrawable(int color, Context context) {
            paint.setColor(color);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(context, 2));
            paint.setStrokeCap(Paint.Cap.ROUND);
        }

        @Override
        public void draw(Canvas canvas) {
            android.graphics.Rect bounds = getBounds();
            float pad = Math.min(bounds.width(), bounds.height()) * 0.28f;
            float left = bounds.left + pad;
            float top = bounds.top + pad;
            float right = bounds.right - pad;
            float bottom = bounds.bottom - pad;
            canvas.drawLine(left, top, right, bottom, paint);
            canvas.drawLine(right, top, left, bottom, paint);
        }

        @Override
        public void setAlpha(int alpha) {
            paint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(android.graphics.ColorFilter cf) {
            paint.setColorFilter(cf);
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }
}
