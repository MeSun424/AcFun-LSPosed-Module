package com.acfan.purify;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.ShapeDrawable;
import android.graphics.drawable.shapes.PathShape;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeProvider;
import android.widget.FrameLayout;
import android.widget.ImageButton;

import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Minimal injected download UI for the target Flutter app.
 *
 * <p>Shows a single compact circular download button in the target Activity
 * decor while a current player URL is freshly captured and the Activity is not
 * in fullscreen/landscape or a strong non-video (tab) route. All download
 * status/management lives in the module process; this class only forwards
 * {@link VideoDownloader#enqueue} / {@link VideoDownloader#openManager}
 * commands and does no network or download work itself.</p>
 */
public final class VideoDownloadUi implements Application.ActivityLifecycleCallbacks {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final byte[] URL_BUFFER = new byte[4096];

    private static final int BUTTON_TAG = 0x5044524c;

    private static final int MAX_NODES = 400;
    /** Flutter exposes most semantics as virtual provider nodes, not View children. */
    private static final int MAX_VIRTUAL_NODE_IDS = 2048;
    private static final int MAX_DEPTH = 32;
    private static final long PAGE_POLL_MS = 500L;
    private static final long URL_POLL_MS = 250L;
    private static final long URL_FRESH_MS = 30L * 60L * 1000L;
    /** Consecutive polls showing tab labels before treating the route as a tab. */
    private static final int TAB_POLL_THRESHOLD = 2;

    private static final Pattern TAB_PATTERN = Pattern.compile(
            "(?i)^\\s*tab\\s+\\d+\\s+of\\s+\\d+\\s*$");

    /**
     * Exact-match UI control / playback / paywall labels that must never be
     * used as a video title. Includes the injected download button label.
     */
    private static final Set<String> CONTROL_LABELS = new HashSet<>(Arrays.asList(
            "首页", "发现", "我的", "关注", "消息", "设置", "tab",
            "搜索", "分享", "评论", "点赞", "收藏", "下载", "缓存",
            "返回", "取消", "确定", "更多",
            "下载当前视频",
            "播放", "暂停", "播放中", "正在播放", "继续播放", "重新播放",
            "立即播放", "自动播放", "全屏", "退出全屏", "投屏", "倍速",
            "清晰度", "画质", "选集", "重试", "加载中", "加载失败", "缓冲中",
            "网络错误",
            "会员", "开通会员", "立即开通", "会员专享", "充值", "付费",
            "付费观看", "购买", "解锁", "试看", "vip",
            "相关推荐", "热门推荐", "猜你喜欢", "为你推荐", "排行榜", "分类"));

    /**
     * Multi-word paywall / playback CTA phrases matched as substrings, because
     * the real label usually carries trailing text (e.g. "立即开通会员").
     */
    private static final String[] PAYWALL_PHRASES = {
            "开通会员", "会员专享", "付费观看", "解锁完整版", "立即解锁",
            "购买会员", "充值会员", "单点付费", "本片付费",
            "再次试看", "试看结束", "观看完整版", "金币余额", "充值金币"
    };

    private static VideoDownloadUi instance;

    private Activity activity;
    private ImageButton button;

    private String currentUrl;
    private String downloadTitle;
    private long capturedAt;
    private long captureSequence;

    private boolean tabRoute;
    private int tabPollStreak;

    private final Runnable urlPoller = new Runnable() {
        @Override
        public void run() {
            try {
                int length = NativeBridge.nativeTakeMediaUrl(URL_BUFFER);
                if (length < 0) {
                    // Genuine clear of the current player.  The native bridge
                    // already filters out teardown clears from stale Player
                    // instances (a fresh player gets the new URL, then the
                    // previous player is reset), so a negative return here
                    // means the player that owns the capture actually dropped
                    // media: drop the capture and hide the button.
                    clearCapture();
                } else if (length > 0) {
                    String url = new String(URL_BUFFER, 0, length,
                            StandardCharsets.UTF_8);
                    // nativeTakeMediaUrl only reports a positive length for a
                    // new setMedia event. Treat even an equal URL as a new video
                    // so recommended-item navigation refreshes title and state.
                    currentUrl = url;
                    capturedAt = System.currentTimeMillis();
                    downloadTitle = extractPageTitle();
                    if (downloadTitle == null
                            || downloadTitle.trim().isEmpty()) {
                        downloadTitle = defaultTitle();
                    }
                    captureSequence++;
                    tabPollStreak = 0;
                    tabRoute = false;
                    trace("[Purify][Download] capture seq="
                            + captureSequence + " len=" + url.length());
                    syncButton();
                }
                if (currentUrl != null
                        && System.currentTimeMillis() - capturedAt > URL_FRESH_MS) {
                    clearCapture();
                }
            } catch (Throwable t) {
                trace("[Purify][Download] url poll failed: " + t);
            }
            MAIN.postDelayed(this, URL_POLL_MS);
        }
    };

    private final Runnable pageChecker = new Runnable() {
        @Override
        public void run() {
            try {
                checkPageState();
            } catch (Throwable t) {
                trace("[Purify][Download] page check failed: " + t);
            }
            MAIN.postDelayed(this, PAGE_POLL_MS);
        }
    };

    private VideoDownloadUi() {
    }

    public static synchronized void install(Application app) {
        if (instance != null) return;
        instance = new VideoDownloadUi();
        VideoDownloader.init(app);
        app.registerActivityLifecycleCallbacks(instance);
        MAIN.post(instance.urlPoller);
        MAIN.post(instance.pageChecker);
        trace("[Purify][Download] UI controller installed");
    }

    // ---------------------------------------------------------------- page state

    private void checkPageState() {
        Activity target = activity;
        if (target == null) {
            tabPollStreak = 0;
            if (tabRoute) {
                tabRoute = false;
                trace("[Purify][Download] tab route=false");
            }
            syncButton();
            return;
        }
        PageSemantics semantics;
        try {
            semantics = collectSemantics(target);
        } catch (Throwable t) {
            trace("[Purify][Download] semantics collect failed: " + t);
            semantics = new PageSemantics(new ArrayList<String>(), false, null);
        }
        if (semantics.tab) {
            tabPollStreak = Math.min(tabPollStreak + 1, 3);
        } else {
            tabPollStreak = 0;
        }
        boolean nextTab = tabPollStreak >= TAB_POLL_THRESHOLD;
        if (nextTab != tabRoute) {
            tabRoute = nextTab;
            trace("[Purify][Download] tab route=" + tabRoute);
        }
        // Semantics stay optional: only used to enrich the title and to detect a
        // strong tab route. While a fresh capture is active, a later valid page
        // title may replace a capture-time old or fallback title, so fast
        // recommended-video navigation never keeps the previous video's title.
        // Tab pages and missing semantics never clear the capture or overwrite
        // a stored title.
        if (currentUrl != null && !semantics.tab && semantics.title != null) {
            downloadTitle = semantics.title;
        }
        syncButton();
    }

    private void clearCapture() {
        if (currentUrl == null && downloadTitle == null && capturedAt == 0L) {
            return;
        }
        long clearedSeq = captureSequence;
        currentUrl = null;
        downloadTitle = null;
        capturedAt = 0L;
        trace("[Purify][Download] capture cleared seq=" + clearedSeq);
        syncButton();
    }

    private boolean hasFreshCapture() {
        return currentUrl != null
                && currentUrl.length() > 0
                && capturedAt > 0L
                && System.currentTimeMillis() - capturedAt <= URL_FRESH_MS;
    }

    // ---------------------------------------------------------------- visibility

    private void syncButton() {
        Activity target = activity;
        if (target == null) {
            if (button != null) button.setVisibility(View.GONE);
            return;
        }
        boolean fullscreen = isFullscreen(target);
        boolean fresh = hasFreshCapture();
        boolean show = fresh && !fullscreen && !tabRoute;
        if (button == null || button.getParent() == null) attachButton(target);
        if (button != null) {
            button.setVisibility(show ? View.VISIBLE : View.GONE);
        }
    }

    /**
     * Fullscreen is any landscape layout, the legacy fullscreen window flag,
     * the fullscreen/hide-navigation system-UI flags, or (API 30+) hidden
     * system bars reported by the root insets. Layout-only edge-to-edge flags
     * are deliberately ignored.
     */
    private boolean isFullscreen(Activity target) {
        if (target.getResources().getConfiguration().orientation
                == Configuration.ORIENTATION_LANDSCAPE) {
            return true;
        }
        Window window = target.getWindow();
        if (window == null) return false;
        if ((window.getAttributes().flags
                & WindowManager.LayoutParams.FLAG_FULLSCREEN) != 0) {
            return true;
        }
        View decor = window.getDecorView();
        if (decor == null) return false;
        int ui = decor.getSystemUiVisibility();
        if ((ui & View.SYSTEM_UI_FLAG_FULLSCREEN) != 0) return true;
        if ((ui & View.SYSTEM_UI_FLAG_HIDE_NAVIGATION) != 0) return true;
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                WindowInsets insets = decor.getRootWindowInsets();
                boolean statusHidden = insets != null
                        && !insets.isVisible(WindowInsets.Type.statusBars());
                boolean navigationHidden = insets != null
                        && !insets.isVisible(WindowInsets.Type.navigationBars());
                if (statusHidden && navigationHidden) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    // ---------------------------------------------------------------- download button

    private void enqueueCurrent() {
        final String url = currentUrl;
        if (url == null || url.length() == 0) return;
        // Refresh from the current page semantics at click time: prefer a valid
        // current page title over the earlier capture-time title so the visible
        // filename never binds an old title merely because it was non-default.
        String title = refreshPageTitle();
        if (title == null || title.trim().isEmpty()) title = downloadTitle;
        if (title == null || title.trim().isEmpty()) title = defaultTitle();
        VideoDownloader.enqueue(url, title);
        trace("[Purify][Download] enqueue len=" + url.length());
    }

    /**
     * Current page title from the resumed Activity semantics, or {@code null}
     * when the current tree is a tab page, semantics are missing, or extraction
     * fails. Never used to clear a capture.
     */
    private String refreshPageTitle() {
        Activity target = activity;
        if (target == null) return null;
        try {
            PageSemantics semantics = collectSemantics(target);
            if (!semantics.tab && semantics.title != null) {
                return semantics.title;
            }
        } catch (Throwable t) {
            trace("[Purify][Download] title extract failed: " + t);
        }
        return null;
    }

    private void attachButton(Activity target) {
        ViewGroup container = decorContainer(target);
        if (container == null) return;
        View old = container.findViewWithTag(BUTTON_TAG);
        if (old instanceof ImageButton) {
            button = (ImageButton) old;
            return;
        }
        ImageButton action = new ImageButton(target);
        action.setTag(BUTTON_TAG);
        action.setImageDrawable(downloadIcon(target, Color.WHITE));
        action.setContentDescription("下载当前视频");
        action.setTooltipText("下载当前视频");
        action.setBackground(darkCircle(target));
        action.setElevation(dp(target, 6));
        action.setVisibility(View.GONE);
        action.setOnClickListener(v -> enqueueCurrent());
        action.setOnLongClickListener(v -> {
            VideoDownloader.openManager();
            return true;
        });
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                dp(target, 46), dp(target, 46));
        params.gravity = Gravity.END | Gravity.BOTTOM;
        params.setMargins(0, 0, dp(target, 14), dp(target, 96));
        container.addView(action, params);
        button = action;
    }

    // ---------------------------------------------------------------- semantics

    private static final class PageSemantics {
        final List<String> labels;
        final boolean tab;
        final String title;

        PageSemantics(List<String> labels, boolean tab, String title) {
            this.labels = labels;
            this.tab = tab;
            this.title = title;
        }
    }

    private PageSemantics collectSemantics(Activity target) {
        List<String> labels = new ArrayList<>();
        View root = target.getWindow().getDecorView();
        try {
            AccessibilityNodeInfo node = AccessibilityNodeInfo.obtain(root);
            if (node != null) {
                try {
                    collectNode(labels, node, 0);
                } finally {
                    node.recycle();
                }
            }
        } catch (Throwable t) {
            trace("[Purify][Download] a11y traversal failed: " + t);
        }
        // Flutter's AccessibilityBridge stores semantic children behind an
        // AccessibilityNodeProvider.  They are not reliably returned by
        // AccessibilityNodeInfo.getChild() when traversed from inside the
        // target process, so walk the provider's current virtual ids directly.
        try {
            collectProviderSemantics(root, labels, 0);
        } catch (Throwable t) {
            trace("[Purify][Download] provider traversal failed: " + t);
        }
        return new PageSemantics(labels, isTabPage(labels), extractTitle(labels));
    }

    private void collectProviderSemantics(View view, List<String> out, int depth) {
        if (view == null || depth > MAX_DEPTH || out.size() > MAX_NODES) return;
        AccessibilityNodeProvider provider = view.getAccessibilityNodeProvider();
        if (provider != null) {
            for (int virtualId = 0;
                    virtualId < MAX_VIRTUAL_NODE_IDS && out.size() <= MAX_NODES;
                    virtualId++) {
                AccessibilityNodeInfo node = null;
                try {
                    node = provider.createAccessibilityNodeInfo(virtualId);
                    if (node != null) addNodeLabels(out, node);
                } finally {
                    if (node != null) node.recycle();
                }
            }
        }
        if (!(view instanceof ViewGroup)) return;
        ViewGroup group = (ViewGroup) view;
        for (int i = 0; i < group.getChildCount() && out.size() <= MAX_NODES; i++) {
            collectProviderSemantics(group.getChildAt(i), out, depth + 1);
        }
    }

    private void addNodeLabels(List<String> out, AccessibilityNodeInfo node) {
        if (node == null || out.size() > MAX_NODES) return;
        CharSequence text = node.getText();
        if (text != null && text.length() > 0) out.add(normalize(text.toString()));
        CharSequence desc = node.getContentDescription();
        if (desc != null && desc.length() > 0) out.add(normalize(desc.toString()));
    }

    private void collectNode(List<String> out, AccessibilityNodeInfo node, int depth) {
        if (node == null || depth > MAX_DEPTH || out.size() > MAX_NODES) return;
        try {
            CharSequence text = node.getText();
            if (text != null && text.length() > 0) {
                out.add(normalize(text.toString()));
            }
            CharSequence desc = node.getContentDescription();
            if (desc != null && desc.length() > 0) {
                out.add(normalize(desc.toString()));
            }
            int childCount = node.getChildCount();
            if (childCount <= 0 || depth >= MAX_DEPTH) return;
            for (int i = 0; i < childCount && out.size() <= MAX_NODES; i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child == null) continue;
                try {
                    collectNode(out, child, depth + 1);
                } finally {
                    child.recycle();
                }
            }
        } catch (Throwable t) {
            trace("[Purify][Download] node collect failed: " + t);
        }
    }

    private String normalize(String value) {
        if (value == null) return "";
        return value.replaceAll("\\s+", " ").trim();
    }

    private boolean isTabPage(List<String> labels) {
        for (String label : labels) {
            if (label.isEmpty()) continue;
            Matcher matcher = TAB_PATTERN.matcher(label);
            if (matcher.matches()) return true;
        }
        return false;
    }

    private String extractTitle(List<String> labels) {
        String best = null;
        for (String label : labels) {
            if (label.isEmpty()) continue;
            if (isControlLabel(label)) continue;
            if (label.contains("发布") || label.contains("次播放")
                    || label.contains("站长推荐")) continue;
            if (label.startsWith("#") || label.startsWith("＃")) continue;
            if (label.length() < 2) continue;
            if (isNumericOrTimestamp(label)) continue;
            best = label;
            break;
        }
        return best;
    }

    private boolean isControlLabel(String label) {
        if (TAB_PATTERN.matcher(label).matches()) return true;
        String lower = label.toLowerCase(Locale.US);
        if (CONTROL_LABELS.contains(lower)) return true;
        for (String phrase : PAYWALL_PHRASES) {
            if (lower.contains(phrase)) return true;
        }
        return false;
    }

    private boolean isNumericOrTimestamp(String label) {
        if (label.matches("\\d+")) return true;
        if (label.matches("\\d{1,2}:\\d{2}")) return true;
        if (label.matches("\\d{4}-\\d{2}-\\d{2}.*")) return true;
        return false;
    }

    private String extractPageTitle() {
        Activity target = activity;
        if (target == null) return null;
        try {
            PageSemantics semantics = collectSemantics(target);
            if (semantics.title != null) return semantics.title;
        } catch (Throwable t) {
            trace("[Purify][Download] title extract failed: " + t);
        }
        return null;
    }

    private String defaultTitle() {
        return "视频_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                .format(new Date());
    }

    private static void trace(String ignored) {
    }

    // ---------------------------------------------------------------- view helpers

    private ViewGroup decorContainer(Activity target) {
        View root = target.getWindow().getDecorView();
        if (root instanceof ViewGroup) return (ViewGroup) root;
        return null;
    }

    private GradientDrawable darkCircle(Context context) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setShape(GradientDrawable.OVAL);
        drawable.setColor(0xB3000000);
        return drawable;
    }

    private android.graphics.drawable.Drawable downloadIcon(Context context, int color) {
        Path path = new Path();
        // Downward arrow inside a 24x24 viewport.
        path.moveTo(6f, 5f);
        path.lineTo(18f, 5f);
        path.lineTo(18f, 12f);
        path.lineTo(21f, 12f);
        path.lineTo(12f, 20f);
        path.lineTo(3f, 12f);
        path.lineTo(6f, 12f);
        path.close();
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(color);
        paint.setStyle(Paint.Style.FILL);
        ShapeDrawable drawable = new ShapeDrawable(new PathShape(path, 24f, 24f));
        drawable.getPaint().set(paint);
        drawable.setIntrinsicWidth(dp(context, 24));
        drawable.setIntrinsicHeight(dp(context, 24));
        return drawable;
    }

    private int dp(Context context, int value) {
        if (context == null) return value;
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    // ---------------------------------------------------------------- lifecycle

    @Override
    public void onActivityResumed(Activity activity) {
        this.activity = activity;
        if (button != null && button.getContext() != activity) {
            button = null;
        }
        attachButton(activity);
        syncButton();
    }

    @Override
    public void onActivityPaused(Activity activity) {
        if (this.activity == activity) {
            this.activity = null;
            if (button != null) button.setVisibility(View.GONE);
        }
    }

    @Override
    public void onActivityDestroyed(Activity activity) {
        if (this.activity == activity) this.activity = null;
        if (button != null && button.getContext() == activity) button = null;
    }

    @Override public void onActivityCreated(Activity activity, Bundle state) { }
    @Override public void onActivityStarted(Activity activity) { }
    @Override public void onActivityStopped(Activity activity) { }
    @Override public void onActivitySaveInstanceState(Activity activity, Bundle state) { }
}
