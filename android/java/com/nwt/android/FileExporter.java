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
import android.webkit.MimeTypeMap;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

final class FileExporter {
    static final class Result {
        final String uri;
        final String path;
        final String location;

        Result(String uri, String path, String location) {
            this.uri = uri;
            this.path = path;
            this.location = location;
        }
    }

    private FileExporter() {
    }

    static Result exportToDownloads(Context context, File source, String displayName) throws IOException {
        if (source == null || !source.isFile() || source.length() <= 0) {
            throw new IOException("接收文件不存在或为空");
        }
        String name = TextUtils.isEmpty(displayName) ? source.getName() : displayName;
        name = uniquePublicName(name, source);
        String mime = mimeFor(name);
        if (Build.VERSION.SDK_INT >= 29) {
            ContentResolver resolver = context.getContentResolver();
            ContentValues values = new ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, name);
            values.put(MediaStore.Downloads.MIME_TYPE, mime);
            values.put(MediaStore.Downloads.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/Nwt");
            values.put(MediaStore.Downloads.IS_PENDING, 1);
            Uri uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) {
                throw new IOException("系统下载目录拒绝创建文件");
            }
            try {
                copy(source, resolver.openOutputStream(uri));
                values.clear();
                values.put(MediaStore.Downloads.IS_PENDING, 0);
                resolver.update(uri, values, null, null);
            } catch (Throwable t) {
                try {
                    resolver.delete(uri, null, null);
                } catch (Throwable ignored) {
                }
                if (t instanceof IOException) {
                    throw (IOException) t;
                }
                throw new IOException("保存到下载目录失败：" + t.getMessage(), t);
            }
            return new Result(uri.toString(), source.getAbsolutePath(),
                    "Download/Nwt/" + readDisplayName(resolver, uri, name));
        }
        if (context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            throw new IOException("需要存储权限才能保存到下载目录");
        }
        File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Nwt");
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("无法创建下载目录");
        }
        File dest = uniqueFile(dir, name);
        try {
            copy(source, new FileOutputStream(dest));
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            dest.delete();
            throw e;
        }
        MediaScannerConnection.scanFile(context, new String[]{dest.getAbsolutePath()},
                new String[]{mime}, null);
        return new Result(null, dest.getAbsolutePath(), "Download/Nwt/" + dest.getName());
    }

    private static String readDisplayName(ContentResolver resolver, Uri uri, String fallback) {
        try (android.database.Cursor cursor = resolver.query(uri,
                new String[]{MediaStore.MediaColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                String value = cursor.getString(0);
                if (!TextUtils.isEmpty(value)) {
                    return value;
                }
            }
        } catch (Throwable ignored) {
        }
        return fallback;
    }

    private static String uniquePublicName(String original, File source) {
        String name = Util.sanitizeFileName(original);
        if (name.length() > 100) {
            int dot = name.lastIndexOf('.');
            String ext = dot > 0 && dot < name.length() - 1 ? name.substring(dot) : "";
            name = name.substring(0, Math.min(100, name.length() - ext.length())) + ext;
        }
        return name;
    }

    private static File uniqueFile(File dir, String name) {
        File candidate = new File(dir, name);
        if (!candidate.exists()) {
            return candidate;
        }
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 && dot < name.length() - 1 ? name.substring(dot) : "";
        for (int i = 1; i < 10000; i++) {
            candidate = new File(dir, stem + " (" + i + ")" + ext);
            if (!candidate.exists()) {
                return candidate;
            }
        }
        return new File(dir, System.currentTimeMillis() + "_" + name);
    }

    private static String mimeFor(String name) {
        int dot = name.lastIndexOf('.');
        if (dot > 0 && dot < name.length() - 1) {
            String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(
                    name.substring(dot + 1).toLowerCase(java.util.Locale.US));
            if (!TextUtils.isEmpty(mime)) {
                return mime;
            }
        }
        return "application/octet-stream";
    }

    private static void copy(File source, OutputStream rawOut) throws IOException {
        if (rawOut == null) {
            throw new IOException("无法打开输出文件");
        }
        long copied = 0;
        byte[] buffer = new byte[256 * 1024];
        try (InputStream in = new FileInputStream(source); OutputStream out = rawOut) {
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
                copied += read;
            }
            out.flush();
        }
        if (copied != source.length()) {
            throw new IOException("文件写入不完整：" + copied + "/" + source.length() + " 字节");
        }
    }
}
