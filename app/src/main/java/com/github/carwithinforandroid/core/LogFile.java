package com.github.carwithinforandroid.core;

import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** 把运行日志追加到应用私有文件，并导出到系统「下载/NWT150」。 */
public final class LogFile {

    private static final long MAX_BYTES = 1_500_000;
    private static final Object LOCK = new Object();
    private static final SimpleDateFormat DAY = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
    private static final SimpleDateFormat STAMP = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US);
    private static final SimpleDateFormat FILE_STAMP = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US);

    private static File current;

    private LogFile() {
    }

    public static void install(Context context) {
        Context app = context.getApplicationContext();
        File dir = new File(app.getFilesDir(), "logs");
        if (!dir.exists() && !dir.mkdirs()) return;
        synchronized (LOCK) {
            current = new File(dir, "carwithin.log");
        }
        append("===== 启动 " + Build.MANUFACTURER + " " + Build.MODEL
                + " sdk=" + Build.VERSION.SDK_INT + " =====");
    }

    public static void append(String line) {
        if (line == null || line.isEmpty()) return;
        File file = current;
        if (file == null) return;
        String text = DAY.format(new Date()) + " " + line + "\n";
        synchronized (LOCK) {
            rotate(file);
            try (FileOutputStream out = new FileOutputStream(file, true)) {
                out.write(text.getBytes(StandardCharsets.UTF_8));
            } catch (IOException ignored) {
                // 写文件失败不能影响投屏
            }
        }
    }

    /** 导出当前日志和上一份滚动日志。返回可分享的下载区 Uri。 */
    public static Uri export(Context context) throws IOException {
        String name = "nwt150-log-" + FILE_STAMP.format(new Date()) + ".txt";
        File snapshot = snapshot(context, name);
        ContentValues values = new ContentValues();
        values.put(MediaStore.Downloads.DISPLAY_NAME, name);
        values.put(MediaStore.Downloads.MIME_TYPE, "text/plain");
        values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/NWT150");
        Uri uri = context.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IOException("系统没有给出下载文件位置");
        try (OutputStream out = context.getContentResolver().openOutputStream(uri);
             FileInputStream in = new FileInputStream(snapshot)) {
            if (out == null) throw new IOException("无法写入下载文件");
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
        }
        return uri;
    }

    private static File snapshot(Context context, String name) throws IOException {
        File out = new File(context.getCacheDir(), name);
        synchronized (LOCK) {
            try (FileOutputStream dest = new FileOutputStream(out)) {
                dest.write(("# NWT150 运行日志 " + STAMP.format(new Date()) + "\n").getBytes(StandardCharsets.UTF_8));
                File previous = current == null ? null : new File(current.getParentFile(), "carwithin.log.1");
                copy(previous, dest);
                copy(current, dest);
            }
        }
        return out;
    }

    private static void copy(File source, OutputStream dest) throws IOException {
        if (source == null || !source.exists() || source.length() == 0) return;
        try (FileInputStream in = new FileInputStream(source)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) >= 0) dest.write(buf, 0, n);
            if (source.length() > 0) dest.write('\n');
        }
    }

    private static void rotate(File file) {
        if (!file.exists() || file.length() < MAX_BYTES) return;
        File previous = new File(file.getParentFile(), "carwithin.log.1");
        if (previous.exists() && !previous.delete()) return;
        if (!file.renameTo(previous)) return;
        // rename 后 current 路径仍指向新的空文件，下一次 append 会创建它
    }
}
