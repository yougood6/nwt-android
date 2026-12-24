package com.nwt.android;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.LruCache;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

final class ImageLoader {
    private static final int CACHE_KB = (int) Math.min(48 * 1024L, Runtime.getRuntime().maxMemory() / 1024L / 10L);
    private static final LruCache<String, Bitmap> CACHE = new LruCache<String, Bitmap>(CACHE_KB) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return Math.max(1, value.getByteCount() / 1024);
        }
    };
    private static final ExecutorService POOL = Executors.newFixedThreadPool(2, new ThreadFactory() {
        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, "nwt-image");
            thread.setDaemon(true);
            return thread;
        }
    });
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private ImageLoader() {
    }

    static void load(String path, ImageView view, int targetPx) {
        if (view == null) {
            return;
        }
        if (TextUtils.isEmpty(path)) {
            view.setTag(null);
            view.setImageDrawable(null);
            return;
        }
        final String key = cacheKey(path, targetPx);
        view.setTag(key);
        Bitmap cached = CACHE.get(key);
        if (cached != null) {
            view.setImageBitmap(cached);
            return;
        }
        view.setImageDrawable(null);
        POOL.execute(() -> {
            final Bitmap bitmap = decode(path, targetPx);
            if (bitmap == null) {
                return;
            }
            CACHE.put(key, bitmap);
            MAIN.post(() -> {
                Object tag = view.getTag();
                if (key.equals(tag)) {
                    view.setImageBitmap(bitmap);
                }
            });
        });
    }

    static void loadSized(String path, ImageView view, View frame, int targetPx,
                          int maxWidthPx, int maxHeightPx, int defaultWidthPx, int defaultHeightPx) {
        if (view == null) {
            return;
        }
        if (TextUtils.isEmpty(path)) {
            view.setTag(null);
            view.setImageDrawable(null);
            setFrameSize(frame, defaultWidthPx, defaultHeightPx);
            return;
        }
        final String key = cacheKey(path, targetPx);
        view.setTag(key);
        Bitmap cached = CACHE.get(key);
        if (cached != null) {
            applyFrameSize(frame, cached, maxWidthPx, maxHeightPx);
            view.setImageBitmap(cached);
            return;
        }
        view.setImageDrawable(null);
        setFrameSize(frame, defaultWidthPx, defaultHeightPx);
        POOL.execute(() -> {
            final Bitmap bitmap = decode(path, targetPx);
            if (bitmap == null) {
                return;
            }
            CACHE.put(key, bitmap);
            MAIN.post(() -> {
                Object tag = view.getTag();
                if (key.equals(tag)) {
                    applyFrameSize(frame, bitmap, maxWidthPx, maxHeightPx);
                    view.setImageBitmap(bitmap);
                }
            });
        });
    }

    private static void setFrameSize(View frame, int width, int height) {
        if (frame == null) {
            return;
        }
        ViewGroup.LayoutParams params = frame.getLayoutParams();
        if (params != null && (params.width != width || params.height != height)) {
            params.width = width;
            params.height = height;
            frame.setLayoutParams(params);
        }
    }

    private static String cacheKey(String path, int targetPx) {
        java.io.File file = new java.io.File(path);
        return path + "#" + targetPx + "#" + file.lastModified() + "#" + file.length();
    }

    private static void applyFrameSize(View frame, Bitmap bitmap, int maxWidth, int maxHeight) {
        if (frame == null || bitmap == null || bitmap.getHeight() <= 0) {
            return;
        }
        float aspect = (float) bitmap.getWidth() / (float) bitmap.getHeight();
        int width = maxWidth;
        int height = Math.round(maxWidth / aspect);
        if (height > maxHeight) {
            height = maxHeight;
            width = Math.round(maxHeight * aspect);
        }
        int minHeight = Math.round(maxWidth * 0.55f);
        if (height < minHeight) {
            height = minHeight;
        }
        if (width < 1) {
            width = 1;
        }
        setFrameSize(frame, width, height);
    }

    static Bitmap decode(String path, int maxEdge) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return null;
            }
            int sample = 1;
            while (bounds.outWidth / sample > maxEdge || bounds.outHeight / sample > maxEdge) {
                sample *= 2;
            }
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sample;
            options.inPreferredConfig = Bitmap.Config.ARGB_8888;
            Bitmap bitmap = BitmapFactory.decodeFile(path, options);
            if (bitmap == null) {
                return null;
            }
            int orientation = readOrientation(path);
            if (orientation != ExifInterface.ORIENTATION_NORMAL) {
                bitmap = transform(bitmap, orientation);
            }
            return bitmap;
        } catch (Throwable t) {
            return null;
        }
    }

    private static int readOrientation(String path) {
        try {
            ExifInterface exif = new ExifInterface(path);
            return exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
        } catch (Throwable t) {
            return ExifInterface.ORIENTATION_NORMAL;
        }
    }

    private static Bitmap transform(Bitmap bitmap, int orientation) {
        Matrix matrix = new Matrix();
        switch (orientation) {
            case ExifInterface.ORIENTATION_FLIP_HORIZONTAL:
                matrix.setScale(-1f, 1f);
                break;
            case ExifInterface.ORIENTATION_ROTATE_180:
                matrix.setRotate(180f);
                break;
            case ExifInterface.ORIENTATION_FLIP_VERTICAL:
                matrix.setScale(1f, -1f);
                break;
            case ExifInterface.ORIENTATION_TRANSPOSE:
                matrix.setRotate(90f);
                matrix.postScale(-1f, 1f);
                break;
            case ExifInterface.ORIENTATION_ROTATE_90:
                matrix.setRotate(90f);
                break;
            case ExifInterface.ORIENTATION_TRANSVERSE:
                matrix.setRotate(-90f);
                matrix.postScale(-1f, 1f);
                break;
            case ExifInterface.ORIENTATION_ROTATE_270:
                matrix.setRotate(-90f);
                break;
            default:
                return bitmap;
        }
        try {
            Bitmap transformed = Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), matrix, true);
            if (transformed != bitmap) {
                bitmap.recycle();
            }
            return transformed;
        } catch (Throwable t) {
            return bitmap;
        }
    }
}
