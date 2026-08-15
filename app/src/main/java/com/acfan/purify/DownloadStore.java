package com.acfan.purify;

import android.content.Context;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * Durable JSON task store under the module internal files directory.
 *
 * <p>Writes use temp-file + {@link FileDescriptor#sync()} + atomic rename so a crash can never
 * leave a torn task record. Directory fsync is best-effort (Android does not guarantee it).
 */
final class DownloadStore {
    private static final String TAG = "AcFanDownload";
    private final File dir;

    DownloadStore(Context context) {
        this.dir = new File(context.getFilesDir(), "download_tasks");
    }

    List<DownloadTask> loadAll() {
        List<DownloadTask> result = new ArrayList<>();
        File[] files = dir.listFiles((d, name) -> name.endsWith(".json"));
        if (files == null) return result;
        Arrays.sort(files, Comparator.comparing(File::getName));
        for (File file : files) {
            try (FileInputStream in = new FileInputStream(file)) {
                byte[] data = readAll(in);
                JSONObject json = new JSONObject(new String(data, StandardCharsets.UTF_8));
                DownloadTask task = DownloadTask.fromStoreJson(json);
                if (task != null) result.add(task);
            } catch (Throwable t) {
                Log.w(TAG, "skip corrupt task file " + file.getName() + ": " + t);
            }
        }
        return result;
    }

    void save(DownloadTask task) throws IOException {
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("无法创建任务目录");
        File target = new File(dir, task.id + ".json");
        File tmp = new File(dir, target.getName() + ".tmp");
        byte[] data;
        try {
            data = task.toStoreJson().toString().getBytes(StandardCharsets.UTF_8);
        } catch (JSONException e) {
            throw new IOException("任务序列化失败", e);
        }
        FileOutputStream out = new FileOutputStream(tmp);
        try {
            out.write(data);
            out.flush();
            out.getFD().sync();
        } finally {
            out.close();
        }
        if (!tmp.renameTo(target)) {
            if (target.exists() && !target.delete()) {
                tmp.delete();
                throw new IOException("无法替换任务文件 " + target.getName());
            }
            if (!tmp.renameTo(target)) {
                tmp.delete();
                throw new IOException("无法写入任务文件 " + target.getName());
            }
        }
        fsyncDirBestEffort();
    }

    void delete(long id) {
        File target = new File(dir, id + ".json");
        if (target.exists()) target.delete();
        File tmp = new File(dir, id + ".json.tmp");
        if (tmp.exists()) tmp.delete();
        fsyncDirBestEffort();
    }

    private static byte[] readAll(FileInputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        return out.toByteArray();
    }

    private void fsyncDirBestEffort() {
        try {
            FileChannel.open(dir.toPath(), StandardOpenOption.READ).force(true);
        } catch (Throwable ignored) {
            // best effort only
        }
    }
}
