package com.nwt.android;

import android.Manifest;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.text.TextUtils;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

final class ImageExporter {
    interface Callback {
        void onDone(boolean success, String result);
    }

    private static final Object NAME_LOCK = new Object();
    private static long lastStamp = 0;

    private ImageExporter() {
    }

    static void saveAsync(Context context, String path, String displayName, Callback callback) {
        final Context app = context.getApplicationContext();
        new Thread(() -> {
            try {
                String location = saveSync(app, path, displayName);
                if (callback != null) {
                    callback.onDone(true, location);
                }
            } catch (Throwable t) {
                if (callback != null) {
                    callback.onDone(false, String.valueOf(t.getMessage()));
                }
            }
        }, "nwt-save-gallery").start();
    }

    static String saveSync(Context context, String path, String displayName) throws IOException {
        if (TextUtils.isEmpty(path)) {
            throw new IOException("图片文件为空");
        }
        File source = new File(path);
        if (!source.isFile() || source.length() <= 0) {
            throw new IOException("图片文件不存在或为空");
        }
        String name = uniqueName(context, TextUtils.isEmpty(displayName) ? source.getName() : displayName, source);
        String mime = Util.imageMimeFor("", name);
        if (mime.isEmpty()) {
            mime = "image/png";
        }
        if (Build.VERSION.SDK_INT >= 29) {
            ContentResolver resolver = context.getContentResolver();
            ContentValues values = new ContentValues();
            values.put(MediaStore.Images.Media.DISPLAY_NAME, name);
            values.put(MediaStore.Images.Media.MIME_TYPE, mime);
            values.put(MediaStore.Images.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_PICTURES + "/Nwt");
            values.put(MediaStore.Images.Media.IS_PENDING, 1);
            Uri uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
            if (uri == null) {
                throw new IOException("系统相册拒绝创建图片");
            }
            try {
                copyExact(source, resolver.openOutputStream(uri));
                values.clear();
                values.put(MediaStore.Images.Media.IS_PENDING, 0);
                resolver.update(uri, values, null, null);
            } catch (Throwable t) {
                try {
                    resolver.delete(uri, null, null);
                } catch (Throwable ignored) {
                }
                if (t instanceof IOException) {
                    throw (IOException) t;
                }
                throw new IOException("保存到相册失败：" + t.getMessage(), t);
            }
            return "Pictures/Nwt/" + name;
        }
        requireLegacyWrite(context);
        File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "Nwt");
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("无法创建相册目录");
        }
        File dest = uniqueFile(dir, name);
        try {
            copyExact(source, new FileOutputStream(dest));
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            dest.delete();
            throw e;
        }
        MediaScannerConnection.scanFile(context, new String[]{dest.getAbsolutePath()},
                new String[]{mime}, null);
        return "Pictures/Nwt/" + dest.getName();
    }

    static boolean hasLegacyPermission(Context context) {
        return Build.VERSION.SDK_INT >= 29
                || context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    private static void requireLegacyWrite(Context context) throws IOException {
        if (!hasLegacyPermission(context)) {
            throw new IOException("需要存储权限才能保存到相册");
        }
    }

    static String uniqueName(Context context, String original, File source) {
        String name = Util.sanitizeFileName(original);
        String ext = extension(name);
        if (ext.isEmpty() && source != null) {
            ext = extension(source.getName());
        }
        if (ext.isEmpty()) {
            ext = ".png";
        }
        String stem = name.substring(0, name.length() - extension(name).length());
        if (stem.isEmpty()) {
            stem = "nwt_image";
        }
        if (stem.length() > 80) {
            stem = stem.substring(0, 80);
        }
        String stamp;
        synchronized (NAME_LOCK) {
            long now = System.currentTimeMillis();
            if (now <= lastStamp) {
                now = lastStamp + 1;
            }
            lastStamp = now;
            stamp = new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(new Date(now));
        }
        return stem + "_" + stamp + ext;
    }

    private static String extension(String name) {
        if (name == null) {
            return "";
        }
        int dot = name.lastIndexOf('.');
        if (dot <= 0 || dot == name.length() - 1) {
            return "";
        }
        String ext = name.substring(dot + 1).toLowerCase(Locale.US);
        if ("png".equals(ext) || "jpg".equals(ext) || "jpeg".equals(ext) || "gif".equals(ext)) {
            return name.substring(dot);
        }
        return "";
    }

    private static File uniqueFile(File dir, String name) {
        File candidate = new File(dir, name);
        if (!candidate.exists()) {
            return candidate;
        }
        String ext = extension(name);
        String stem = name.substring(0, name.length() - ext.length());
        for (int i = 1; i < 10000; i++) {
            candidate = new File(dir, stem + " (" + i + ")" + ext);
            if (!candidate.exists()) {
                return candidate;
            }
        }
        return new File(dir, System.currentTimeMillis() + "_" + name);
    }

    static void copyExact(File source, OutputStream rawOut) throws IOException {
        if (rawOut == null) {
            throw new IOException("无法打开输出文件");
        }
        long copied = 0;
        byte[] buffer = new byte[128 * 1024];
        try (InputStream in = new FileInputStream(source); OutputStream out = rawOut) {
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
                copied += read;
            }
            out.flush();
        }
        if (copied != source.length()) {
            throw new IOException("写入不完整：" + copied + "/" + source.length() + " 字节");
        }
    }
}
