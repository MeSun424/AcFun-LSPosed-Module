package com.acfan.purify;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * Durable download task record.
 *
 * <p>All persistent fields are guarded by the engine lock; {@code stopRequested} is a
 * runtime-only flag (never persisted). JSON round-trips through the store.
 */
final class DownloadTask {
    static final int STOP_NONE = 0;
    static final int STOP_PAUSE = 1;
    static final int STOP_CANCEL = 2;

    long id;
    String url;
    String title;
    String fileBase;
    String state = DownloadContract.STATE_QUEUED;
    String detail = "等待下载";
    int percent = -1;
    long completed;
    long total;
    long createdAt;
    long updatedAt;

    String kind = "direct"; // "hls" | "direct"
    String playlistUrl;
    String playlistFingerprint;
    long mediaSequence;
    int segmentCount;
    long checkpoint;        // last fsynced byte offset inside the visible partial row
    String partialUri;      // MediaStore uri of the visible .acdownload row
    String partialName;
    String finalName;
    String finalMime;
    String errorDetail;
    int retryCount;
    long lastErrorAt;
    long nextRetryAt;       // epoch ms when an automatic retry is due; 0 = none

    transient volatile int stopRequested;
    transient long lastSavedAt;

    JSONObject toStoreJson() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("id", id);
        o.put("url", url);
        o.put("title", title);
        o.put("fileBase", fileBase);
        o.put("state", state);
        o.put("detail", detail);
        o.put("percent", percent);
        o.put("completed", completed);
        o.put("total", total);
        o.put("createdAt", createdAt);
        o.put("updatedAt", updatedAt);
        o.put("kind", kind);
        o.put("playlistUrl", playlistUrl);
        o.put("playlistFingerprint", playlistFingerprint);
        o.put("mediaSequence", mediaSequence);
        o.put("segmentCount", segmentCount);
        o.put("checkpoint", checkpoint);
        o.put("partialUri", partialUri);
        o.put("partialName", partialName);
        o.put("finalName", finalName);
        o.put("finalMime", finalMime);
        o.put("errorDetail", errorDetail);
        o.put("retryCount", retryCount);
        o.put("lastErrorAt", lastErrorAt);
        o.put("nextRetryAt", nextRetryAt);
        return o;
    }

    static DownloadTask fromStoreJson(JSONObject o) {
        DownloadTask t = new DownloadTask();
        t.id = o.optLong("id");
        t.url = o.optString("url");
        t.title = o.optString("title");
        t.fileBase = o.optString("fileBase");
        t.state = o.optString("state", DownloadContract.STATE_QUEUED);
        t.detail = o.optString("detail", "等待下载");
        t.percent = o.optInt("percent", -1);
        t.completed = o.optLong("completed");
        t.total = o.optLong("total");
        t.createdAt = o.optLong("createdAt");
        t.updatedAt = o.optLong("updatedAt");
        t.kind = o.optString("kind", "direct");
        t.playlistUrl = o.optString("playlistUrl");
        t.playlistFingerprint = o.optString("playlistFingerprint");
        t.mediaSequence = o.optLong("mediaSequence");
        t.segmentCount = o.optInt("segmentCount");
        t.checkpoint = o.optLong("checkpoint");
        t.partialUri = o.optString("partialUri");
        t.partialName = o.optString("partialName");
        t.finalName = o.optString("finalName");
        t.finalMime = o.optString("finalMime");
        t.errorDetail = o.optString("errorDetail");
        t.retryCount = o.optInt("retryCount");
        t.lastErrorAt = o.optLong("lastErrorAt");
        // Absent on pre-retry task files: defaults to 0 (no pending retry).
        t.nextRetryAt = o.optLong("nextRetryAt");
        if (t.id <= 0 || t.url == null || t.url.isEmpty()) return null;
        return t;
    }

    /** Public snapshot item required by {@link DownloadContract#EXTRA_SNAPSHOT}. */
    JSONObject toSnapshotJson() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("id", id);
        o.put("title", title);
        o.put("state", state);
        o.put("detail", detail);
        o.put("percent", percent);
        o.put("completed", completed);
        o.put("total", total);
        o.put("kind", kind);
        o.put("segmentCount", segmentCount);
        o.put("mediaSequence", mediaSequence);
        o.put("createdAt", createdAt);
        o.put("updatedAt", updatedAt);
        o.put("retryCount", retryCount);
        o.put("nextRetryAt", nextRetryAt);
        return o;
    }
}
