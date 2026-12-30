package com.nwt.android;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.webkit.MimeTypeMap;

import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;

final class Util {
    private static final int[] AVATAR_COLORS = {
            0xFF4C73A6, 0xFF477F82, 0xFF25856C, 0xFFB16B3D, 0xFFAE5C63, 0xFF78649B
    };

    private Util() {
    }

    static int dp(Context context, float value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    static String formatTime(long millis) {
        if (millis <= 0) {
            return "";
        }
        return new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date(millis));
    }

    static boolean sameDay(long first, long second) {
        Calendar a = Calendar.getInstance();
        Calendar b = Calendar.getInstance();
        a.setTimeInMillis(first);
        b.setTimeInMillis(second);
        return a.get(Calendar.YEAR) == b.get(Calendar.YEAR)
                && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR);
    }

    static String formatMessageTime(long millis) {
        String date = formatConversationTime(millis);
        String time = formatTime(millis);
        return date.equals(time) ? "今天 " + time : date + " " + time;
    }

    static String formatConversationTime(long millis) {
        if (millis <= 0) {
            return "";
        }
        Calendar now = Calendar.getInstance();
        Calendar target = Calendar.getInstance();
        target.setTimeInMillis(millis);
        if (now.get(Calendar.YEAR) == target.get(Calendar.YEAR)
                && now.get(Calendar.DAY_OF_YEAR) == target.get(Calendar.DAY_OF_YEAR)) {
            return new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date(millis));
        }
        if (now.get(Calendar.YEAR) == target.get(Calendar.YEAR)) {
            return new SimpleDateFormat("MM-dd", Locale.getDefault()).format(new Date(millis));
        }
        return new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(new Date(millis));
    }

    static String formatSize(long bytes) {
        if (bytes < 0) {
            return "0 B";
        }
        if (bytes < 1024) {
            return bytes + " B";
        }
        double value = bytes;
        String[] units = {"KB", "MB", "GB", "TB"};
        int unit = -1;
        do {
            value /= 1024.0;
            unit++;
        } while (value >= 1024.0 && unit < units.length - 1);
        if (value >= 100) {
            return String.format(Locale.US, "%.0f %s", value, units[unit]);
        }
        return String.format(Locale.US, "%.1f %s", value, units[unit]);
    }

    static String statusLabel(boolean online, int status) {
        if (!online) {
            return "离线";
        }
        switch (status) {
            case 1:
                return "忙碌";
            case 2:
            case 3:
                return "离开";
            case -1:
                return "隐身";
            default:
                return "在线";
        }
    }

    static int statusColor(Context context, boolean online, int status) {
        if (!online) {
            return context.getColor(R.color.offline);
        }
        switch (status) {
            case 1:
                return context.getColor(R.color.busy);
            case 2:
            case 3:
                return context.getColor(R.color.away);
            case -1:
                return context.getColor(R.color.offline);
            default:
                return context.getColor(R.color.online);
        }
    }

    static String preview(JSONObject message) {
        String kind = message.optString("kind", "text");
        if ("image".equals(kind)) {
            return "[图片]";
        }
        if ("file".equals(kind)) {
            return "[文件] " + message.optString("fileName", "");
        }
        if ("nudge".equals(kind)) {
            return "[窗口抖动]";
        }
        String text = message.optString("text", "");
        if (text.length() > 80) {
            return text.substring(0, 80) + "…";
        }
        return text;
    }

    static String joinNonEmpty(String separator, String... values) {
        StringBuilder builder = new StringBuilder();
        for (String value : values) {
            if (value == null) {
                continue;
            }
            value = value.trim();
            if (value.isEmpty()) {
                continue;
            }
            if (builder.length() > 0) {
                builder.append(separator);
            }
            builder.append(value);
        }
        return builder.toString();
    }

    static String sanitizeFileName(String name) {
        if (TextUtils.isEmpty(name)) {
            return "file";
        }
        name = name.replace('/', '_').replace('\\', '_');
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c >= 32 && "<>:\"|?*".indexOf(c) < 0) {
                builder.append(c);
            } else {
                builder.append('_');
            }
        }
        String result = builder.toString().trim();
        if (result.isEmpty() || ".".equals(result) || "..".equals(result)) {
            return "file";
        }
        if (result.length() > 120) {
            result = result.substring(0, 120);
        }
        return result;
    }

    static String hostOnly(String address) {
        if (address == null) {
            return "";
        }
        int colon = address.lastIndexOf(':');
        if (colon > 0 && address.indexOf(':') == colon) {
            return address.substring(0, colon);
        }
        return address;
    }

    static String initial(String text) {
        if (text == null) {
            return "?";
        }
        String trimmed = text.trim();
        if (trimmed.isEmpty()) {
            return "?";
        }
        return trimmed.substring(0, 1).toUpperCase(Locale.getDefault());
    }

    static GradientDrawable avatarDrawable(String seed) {
        int index = seed == null ? 0 : (seed.hashCode() & 0x7fffffff);
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(AVATAR_COLORS[index % AVATAR_COLORS.length]);
        drawable.setShape(GradientDrawable.OVAL);
        return drawable;
    }

    static GradientDrawable chipDrawable(Context context, int color) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setShape(GradientDrawable.RECTANGLE);
        drawable.setCornerRadius(dp(context, 9));
        drawable.setColor(Color.argb(28, Color.red(color), Color.green(color), Color.blue(color)));
        return drawable;
    }

    static String imageMimeFor(String mime, String name) {
        String value = mime == null ? "" : mime.trim().toLowerCase(Locale.US);
        if ("image/jpg".equals(value) || "image/pjpeg".equals(value)) {
            value = "image/jpeg";
        }
        if ("image/png".equals(value) || "image/jpeg".equals(value) || "image/gif".equals(value)) {
            return value;
        }
        String lower = name == null ? "" : name.trim().toLowerCase(Locale.US);
        if (lower.endsWith(".png")) {
            return "image/png";
        }
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
            return "image/jpeg";
        }
        if (lower.endsWith(".gif")) {
            return "image/gif";
        }
        return "";
    }

    static String mimeTypeForName(String name) {
        if (name == null) {
            return "*/*";
        }
        int dot = name.lastIndexOf('.');
        if (dot > 0 && dot < name.length() - 1) {
            String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(
                    name.substring(dot + 1).toLowerCase(Locale.US));
            if (!TextUtils.isEmpty(mime)) {
                return mime;
            }
        }
        return "*/*";
    }
}
