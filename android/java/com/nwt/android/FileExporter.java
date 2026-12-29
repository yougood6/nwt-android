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
    private FileExporter() {
    }

    static String readDisplayName(ContentResolver resolver, Uri uri, String fallback) {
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

    /** Renames a MediaStore document, keeping its extension (used on re-export). */
    static boolean renameMedia(ContentResolver resolver, Uri uri, String displayName) {
        try {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, displayName);
            return resolver.update(uri, values, null, null) > 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Size the media provider reports for a document, or -1 when unreadable. */
    static long sizeOf(ContentResolver resolver, Uri uri) {
        try (android.database.Cursor cursor = resolver.query(uri,
                new String[]{MediaStore.MediaColumns.SIZE}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) {
                return cursor.getLong(0);
            }
        } catch (Throwable ignored) {
        }
        return -1L;
    }

    static File uniqueFile(File dir, String name) {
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

    static String mimeFor(String name) {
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

    /** Copies exactly {@code source.length()} bytes; the output is closed, the source is not. */
    static boolean copy(File source, OutputStream rawOut) throws IOException {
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
        return true;
    }
}
