package com.nwt.android;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.media.MediaScannerConnection;
import android.net.wifi.WifiManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.IBinder;
import android.provider.MediaStore;
import android.text.TextUtils;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import mobile.Mobile;

public class NwtService extends Service {
    private static final String TAG = "NwtService";
    public static final String ACTION_EVENT = "com.nwt.android.EVENT";

    public static final String ACTION_START = "com.nwt.android.START";
    public static final String ACTION_STOP = "com.nwt.android.STOP";
    public static final String ACTION_SEND_TEXT = "com.nwt.android.SEND_TEXT";
    public static final String ACTION_SEND_FILE = "com.nwt.android.SEND_FILE";
    public static final String ACTION_SEND_IMAGE = "com.nwt.android.SEND_IMAGE";
    public static final String ACTION_DOWNLOAD_FILE = "com.nwt.android.DOWNLOAD_FILE";
    public static final String ACTION_UPDATE_PROFILE = "com.nwt.android.UPDATE_PROFILE";
    public static final String ACTION_PROBE = "com.nwt.android.PROBE";
    public static final String ACTION_NUDGE = "com.nwt.android.NUDGE";
    public static final String ACTION_REFRESH = "com.nwt.android.REFRESH";
    public static final String ACTION_CHECK_UPDATE = "com.nwt.android.CHECK_UPDATE";
    public static final String ACTION_KICK_SWEEP = "com.nwt.android.KICK_SWEEP";

    private static final String CH_SERVICE = "nwt_service";
    private static final String CH_MESSAGES = "nwt_messages";
    private static final String CH_UPDATE = "nwt_update";
    private static final int SERVICE_NOTIFICATION_ID = 1001;
    // A fetch that ended up with no image payload (peer has no avatar, or the
    // avatar is not served) would otherwise be retried by every single
    // presence update that LAN discovery produces.
    private static final long AVATAR_RETRY_MS = 5 * 60 * 1000L;
    private final Object prefCommitLock = new Object();

    public static final Set<String> visiblePeerIds =
            Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    // Text as well as blob/image receipts are written to the per-chat files by
    // the event thread while sender threads write receiving state; serialize
    // read-modify-write cycles on the same chat file.
    private final Object messageFileLock = new Object();
    public static volatile boolean running = false;
    public static volatile String lastError = "";
    public static volatile int onlineCount = 0;
    public static volatile String localName = "";

    private Store store;
    private Thread pollThread;
    private volatile boolean polling = false;
    private WifiManager.MulticastLock multicastLock;
    private WifiManager.WifiLock wifiLock;
    private android.os.PowerManager.WakeLock keepAliveWakeLock;
    private final Set<String> avatarRequested =
            Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private final Map<String, Long> avatarRetryAfter = new ConcurrentHashMap<>();
    private final Set<String> updateProbedHosts =
            Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    @Override
    public void onCreate() {
        super.onCreate();
        store = Store.get(this);
        createChannels();
        startForeground(SERVICE_NOTIFICATION_ID, buildServiceNotification("正在启动…"));
        acquireWifiLocks();
        startPolling();
        UpdateManager.start(this, candidate -> {
            broadcastEvent("updateAvailable", null, null, null);
            notifyUpdateAvailable(candidate);
        });
        registerConnectivityCallback();
    }

    private void registerConnectivityCallback() {
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                    getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null || Build.VERSION.SDK_INT < 24) {
                return;
            }
            cm.registerDefaultNetworkCallback(new android.net.ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(android.net.Network network) {
                    // Wi-Fi came back after sleep/flight mode: check connections now.
                    try {
                        Mobile.kickLinkSweep();
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "connectivity callback", t);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null && intent.getAction() != null ? intent.getAction() : ACTION_START;
        if (ACTION_STOP.equals(action)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(action)) {
            ensureStarted();
            try {
                Mobile.kickLinkSweep();
            } catch (Throwable ignored) {
            }
            return START_STICKY;
        }
        if (ACTION_UPDATE_PROFILE.equals(action)) {
            handleUpdateProfile();
            return START_STICKY;
        }
        if (ACTION_PROBE.equals(action)) {
            handleProbe(intent.getStringExtra("target"));
            return START_STICKY;
        }
        if (ACTION_CHECK_UPDATE.equals(action)) {
            handleCheckUpdate();
            return START_STICKY;
        }
        if (ACTION_REFRESH.equals(action)) {
            if (!ensureStarted()) {
                return START_STICKY;
            }
            try {
                Mobile.setBroadcastEnabled(true);
                Mobile.kickLinkSweep();
                updateProbedHosts.clear();
                checkKnownUpdateHosts(false);
                broadcastEvent("refreshed", null, null, null);
            } catch (Throwable t) {
                lastError = String.valueOf(t.getMessage());
                broadcastEvent("error", null, "刷新失败：" + t.getMessage(), null);
            }
            return START_STICKY;
        }
        if (!ensureStarted()) {
            return START_STICKY;
        }
        if (ACTION_DOWNLOAD_FILE.equals(action)) {
            handleDownloadFile(intent);
        } else if (ACTION_SEND_TEXT.equals(action)) {
            if (!TextUtils.isEmpty(intent.getStringExtra("groupID"))) {
                handleSendGroupText(intent);
            } else {
                handleSendText(intent);
            }
        } else if (ACTION_SEND_FILE.equals(action)) {
            if (!TextUtils.isEmpty(intent.getStringExtra("groupID"))) {
                handleSendGroupFile(intent);
            } else {
                handleSendFile(intent);
            }
        } else if (ACTION_SEND_IMAGE.equals(action)) {
            if (!TextUtils.isEmpty(intent.getStringExtra("groupID"))) {
                handleSendGroupImage(intent);
            } else {
                handleSendImage(intent);
            }
        } else if (ACTION_NUDGE.equals(action)) {
            handleNudge(intent);
        } else if (ACTION_KICK_SWEEP.equals(action)) {
            try {
                Mobile.kickLinkSweep();
            } catch (Throwable ignored) {
            }
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        polling = false;
        if (pollThread != null) {
            pollThread.interrupt();
            pollThread = null;
        }
        if (Mobile.isRunning()) {
            try {
                Mobile.stop();
            } catch (Throwable t) {
                Log.w(TAG, "stop", t);
            }
        }
        running = false;
        UpdateManager.stop();
        releaseWifiLocks();
        super.onDestroy();
    }

    // ------------------------------------------------------------------ startup

    private boolean ensureStarted() {
        if (Mobile.isRunning()) {
            running = true;
            return true;
        }
        JSONObject profile = store.loadProfile();
        if (profile == null) {
            lastError = "尚未设置个人资料";
            broadcastEvent("error", null, lastError, null);
            return false;
        }
        File downloadDir = new File(getExternalFilesDir(null), "Download");
        if (!downloadDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            downloadDir.mkdirs();
        }
        File imageDir = new File(getFilesDir(), "images");
        if (!imageDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            imageDir.mkdirs();
        }
        localName = profile.optString("name", "Android");
        try {
            JSONObject config = store.buildStartConfig(profile,
                    downloadDir.getAbsolutePath(), imageDir.getAbsolutePath());
            store.markAllPeersOffline();
            store.resetInterruptedFileDownloads();
            Mobile.start(config.toString());
            running = true;
            lastError = "";
            refreshOnlineCount();
            updateServiceNotification(notificationSummary());
            broadcastEvent("started", null, null, null);
            checkKnownUpdateHosts(false);
            return true;
        } catch (Throwable t) {
            running = false;
            lastError = String.valueOf(t.getMessage());
            updateServiceNotification("启动失败：" + lastError);
            broadcastEvent("error", null, "启动失败：" + lastError, null);
            return false;
        }
    }

    private void acquireWifiLocks() {
        try {
            WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wifi == null) {
                return;
            }
            multicastLock = wifi.createMulticastLock("nwt-android-multicast");
            multicastLock.setReferenceCounted(false);
            multicastLock.acquire();
            wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "nwt-android-wifi");
            wifiLock.setReferenceCounted(false);
            wifiLock.acquire();
            // Keeping the CPU awake lets the Go heartbeat/keepalive loop run
            // while the screen is off; without it Doze/App Standby suspends
            // the process and peers time the phone out as offline.
            android.os.PowerManager pm = (android.os.PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                keepAliveWakeLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "nwt-android-keepalive");
                keepAliveWakeLock.setReferenceCounted(false);
                keepAliveWakeLock.acquire();
            }
        } catch (Throwable t) {
            Log.w(TAG, "wifi lock", t);
        }
    }

    private void releaseWifiLocks() {
        try {
            if (multicastLock != null && multicastLock.isHeld()) {
                multicastLock.release();
            }
        } catch (Throwable ignored) {
        }
        try {
            if (wifiLock != null && wifiLock.isHeld()) {
                wifiLock.release();
            }
        } catch (Throwable ignored) {
        }
        try {
            if (keepAliveWakeLock != null && keepAliveWakeLock.isHeld()) {
                keepAliveWakeLock.release();
            }
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------ polling

    private void startPolling() {
        polling = true;
        pollThread = new Thread(new Runnable() {
            @Override
            public void run() {
                while (polling) {
                    try {
                        String raw = Mobile.pollEvents();
                        if (raw != null && !raw.equals("[]")) {
                            processEvents(raw);
                        }
                        Thread.sleep(180L);
                    } catch (InterruptedException e) {
                        break;
                    } catch (Throwable t) {
                        Log.w(TAG, "poll", t);
                        try {
                            Thread.sleep(1000L);
                        } catch (InterruptedException e) {
                            break;
                        }
                    }
                }
            }
        }, "nwt-event-poll");
        pollThread.start();
    }

    private void processEvents(String raw) {
        try {
            JSONArray events = new JSONArray(raw);
            for (int i = 0; i < events.length(); i++) {
                JSONObject ev = events.optJSONObject(i);
                if (ev == null) {
                    continue;
                }
                try {
                    dispatchEvent(ev);
                } catch (Throwable t) {
                    Log.w(TAG, "event " + ev.optString("type"), t);
                }
            }
        } catch (JSONException e) {
            Log.w(TAG, "bad events", e);
        }
    }

    private void dispatchEvent(JSONObject ev) throws JSONException {
        String type = ev.optString("type", "");
        switch (type) {
            case "started":
                running = true;
                updateServiceNotification(notificationSummary());
                broadcastEvent("started", null, null, null);
                for (JSONObject peer : store.getPeerList()) {
                    if (peer.optBoolean("online", false)) {
                        requestAvatar(peer.optString("id", ""));
                    }
                }
                checkKnownUpdateHosts(false);
                break;
            case "peer":
                handlePeer(ev.optJSONObject("peer"));
                break;
            case "message":
                handleIncoming(ev);
                break;
            case "imageReady": {
                String peerID = ev.optString("peerID");
                long packetID = ev.optLong("packetID", 0);
                int index = ev.optInt("index", 0);
                String path = ev.optString("path", "");
                String mime = ev.optString("mime", "");
                JSONObject patch = new JSONObject();
                patch.put("status", "done");
                patch.put("imagePath", path);
                patch.put("imageMime", mime);
                patch.put("fileSize", ev.optLong("size", 0));
                synchronized (messageFileLock) {
                    store.updateByPacketPart(peerID, packetID, index, patch);
                }
                broadcastEvent("messageUpdated", peerID, null, null);
                saveImageToGalleryAsync(peerID, packetID, "", index, path, mime);
                break;
            }
            case "imageFailed": {
                String peerID = ev.optString("peerID");
                long packetID = ev.optLong("packetID", 0);
                int index = ev.optInt("index", 0);
                JSONObject patch = new JSONObject();
                patch.put("status", "failed");
                patch.put("error", ev.optString("error", "图片接收失败"));
                synchronized (messageFileLock) {
                    store.updateByPacketPart(peerID, packetID, index, patch);
                }
                broadcastEvent("messageUpdated", peerID, null, null);
                break;
            }
            case "avatar":
                saveIncomingAvatar(ev.optString("peerID"));
                break;
            case "avatarCleared":
                clearAvatar(ev.optString("peerID"));
                break;
            case "group": {
                store.upsertGroup(ev);
                String groupID = ev.optString("id", "");
                broadcastEvent("group", "group:" + groupID, null, null);
                break;
            }
            case "groupRemoved": {
                String groupID = ev.optString("groupID", "");
                store.removeGroup(groupID);
                broadcastEvent("groupRemoved", "group:" + groupID, null, null);
                break;
            }
            case "groupMessage":
                handleGroupMessage(ev);
                break;
            case "groupImageReady": {
                String groupID = ev.optString("groupID", "");
                String senderPeerID = ev.optString("senderPeerID", "");
                String conversationID = "group:" + groupID;
                long packetID = ev.optLong("packetID", 0);
                int index = ev.optInt("index", 0);
                String path = ev.optString("path", "");
                String mime = ev.optString("mime", "");
                JSONObject patch = new JSONObject();
                patch.put("status", "done");
                patch.put("imagePath", path);
                patch.put("imageMime", mime);
                patch.put("fileSize", ev.optLong("size", 0));
                synchronized (messageFileLock) {
                    store.updateByPacketPartFrom(conversationID, packetID, senderPeerID, index, patch);
                }
                broadcastEvent("messageUpdated", conversationID, null, null);
                saveImageToGalleryAsync(conversationID, packetID, senderPeerID, index, path, mime);
                break;
            }
            case "groupImageFailed": {
                String groupID = ev.optString("groupID", "");
                String senderPeerID = ev.optString("senderPeerID", "");
                String conversationID = "group:" + groupID;
                long packetID = ev.optLong("packetID", 0);
                int index = ev.optInt("index", 0);
                JSONObject patch = new JSONObject();
                patch.put("status", "failed");
                patch.put("error", ev.optString("error", "群图片接收失败"));
                synchronized (messageFileLock) {
                    store.updateByPacketPartFrom(conversationID, packetID, senderPeerID, index, patch);
                }
                broadcastEvent("messageUpdated", conversationID, null, null);
                break;
            }
            case "groupFileProgress": {
                String groupID = ev.optString("groupID", "");
                String senderPeerID = ev.optString("senderPeerID", "");
                String conversationID = "group:" + groupID;
                long packetID = ev.optLong("packetID", 0);
                int index = ev.optInt("index", 0);
                JSONObject patch = new JSONObject();
                patch.put("progressDone", ev.optLong("done", 0));
                patch.put("progressTotal", ev.optLong("total", 0));
                boolean complete = ev.optBoolean("complete", false);
                String error = ev.optString("error", "");
                patch.put("status", complete ? (error.isEmpty() ? "finalizing" : "error") : "receiving");
                if (!error.isEmpty()) {
                    patch.put("error", error);
                }
                store.updateByPacketPartFrom(conversationID, packetID, senderPeerID, index, patch);
                broadcastEvent("messageUpdated", conversationID, null, null);
                break;
            }
            case "groupFileDone": {
                handleGroupFileDone(ev);
                break;
            }
            case "ack": {
                String peerID = ev.optString("peerID");
                long packetID = ev.optLong("packetID", 0);
                JSONObject patch = new JSONObject();
                patch.put("status", "delivered");
                synchronized (messageFileLock) {
                    store.updateByPacketId(peerID, packetID, patch);
                }
                broadcastEvent("messageUpdated", peerID, null, null);
                break;
            }
            case "receipt": {
                String peerID = ev.optString("peerID");
                long packetID = ev.optLong("packetID", 0);
                JSONObject patch = new JSONObject();
                patch.put("status", "read");
                synchronized (messageFileLock) {
                    store.updateByPacketId(peerID, packetID, patch);
                }
                broadcastEvent("messageUpdated", peerID, null, null);
                break;
            }
            case "nudge": {
                String peerID = ev.optString("peerID");
                JSONObject msg = baseMessage("in", "nudge");
                msg.put("text", "给你发了一个窗口抖动");
                if (store.addMessage(peerID, msg)) {
                    store.incrementUnread(peerID);
                    notifyMessage(peerID, msg);
                    broadcastEvent("message", peerID, null, null);
                }
                break;
            }
            case "fileOffer":
                handleFileOffer(ev);
                break;
            case "fileProgress": {
                String peerID = ev.optString("peerID");
                long taskID = ev.optLong("taskID", 0);
                JSONObject patch = new JSONObject();
                patch.put("progressDone", ev.optLong("done", 0));
                patch.put("progressTotal", ev.optLong("total", 0));
                boolean complete = ev.optBoolean("complete", false);
                String error = ev.optString("error", "");
                patch.put("status", complete ? (error.isEmpty() ? "finalizing" : "error") : "receiving");
                if (!error.isEmpty()) {
                    patch.put("error", error);
                }
                synchronized (messageFileLock) {
                    store.updateByTaskId(peerID, taskID, patch);
                }
                broadcastEvent("messageUpdated", peerID, null, null);
                break;
            }
            case "fileDone": {
                handleFileDone(ev);
                break;
            }
            case "fileCancelled": {
                String peerID = ev.optString("peerID");
                long taskID = ev.optLong("taskID", 0);
                JSONObject patch = new JSONObject();
                patch.put("status", "error");
                patch.put("error", "对方取消了文件发送");
                synchronized (messageFileLock) {
                    store.updateByTaskId(peerID, taskID, patch);
                }
                broadcastEvent("messageUpdated", peerID, null, null);
                break;
            }
            case "error":
                broadcastEvent("error", ev.optString("peerID", null), ev.optString("message", "未知错误"), null);
                break;
            default:
                break;
        }
    }

    private void handleGroupMessage(JSONObject ev) throws JSONException {
        String groupID = ev.optString("groupID", "");
        String senderPeerID = ev.optString("senderPeerID", "");
        if (TextUtils.isEmpty(groupID)) {
            return;
        }
        if (store.getGroup(groupID) == null) {
            JSONObject placeholder = new JSONObject();
            placeholder.put("id", groupID);
            placeholder.put("name", "群聊");
            store.upsertGroup(placeholder);
        }
        String conversationID = "group:" + groupID;
        String kind = ev.optString("kind", "text");
        String senderName = senderName(groupID, senderPeerID);
        JSONObject msg = baseMessage("in", "text");
        msg.put("packetID", ev.optLong("packetID", 0));
        msg.put("partIndex", ev.optInt("index", 0));
        msg.put("remoteMessageID", ev.optString("id", ""));
        msg.put("groupID", groupID);
        msg.put("senderPeerID", senderPeerID);
        msg.put("senderName", senderName);
        if ("recall".equals(kind)) {
            msg.put("kind", "system");
            msg.put("text", senderName + "撤回了一条消息");
        } else if ("image".equals(kind)) {
            msg.put("kind", "image");
            msg.put("selector", ev.optLong("selector", 0));
            msg.put("text", "[图片]");
            msg.put("status", "receiving");
        } else if ("file".equals(kind)) {
            String name = ev.optString("name", "file");
            long size = ev.optLong("size", 0);
            msg.put("kind", "file");
            msg.put("fileName", name);
            msg.put("fileSize", size);
            msg.put("filePath", ev.optString("path", ""));
            msg.put("fileRef", ev.optString("fileRef", ""));
            msg.put("progressDone", 0);
            msg.put("progressTotal", size);
            msg.put("status", "pending");
            msg.put("error", "");
            msg.put("exportError", "");
            msg.put("publicUri", "");
            msg.put("exportedPath", "");
            msg.put("savedLocation", "");
        } else if ("text".equals(kind)) {
            msg.put("text", ev.optString("text", ""));
        } else {
            msg.put("kind", "system");
            String text = ev.optString("text", "");
            msg.put("text", TextUtils.isEmpty(text) ? "[收到暂不支持的消息类型]" : text);
        }
        if (ev.optBoolean("offline", false) && ev.optLong("offlineAt", 0) > 0) {
            msg.put("time", ev.optLong("offlineAt", System.currentTimeMillis()));
            msg.put("offline", true);
        }
        if (store.addMessage(conversationID, msg)) {
            store.incrementGroupUnread(groupID);
            notifyMessage(conversationID, msg);
            broadcastEvent("message", conversationID, null, null);
        }
    }

    private String senderName(String groupID, String senderPeerID) {
        String name = store.groupMemberName(groupID, senderPeerID);
        if (!TextUtils.isEmpty(name)) {
            return name;
        }
        return peerName(senderPeerID);
    }

    private void handleFileDone(final JSONObject ev) {
        final String peerID = ev.optString("peerID");
        final long taskID = ev.optLong("taskID", 0);
        final String originalPath = ev.optString("path", "");
        final String name = ev.optString("name", "");
        final long size = ev.optLong("size", 0);
        new Thread(() -> {
            ExportedFile exported = exportReceivedFile(this, originalPath, name,
                    peerName(peerID), "file export");
            String openTarget = exported.openTarget(originalPath);
            try {
                JSONObject patch = new JSONObject();
                patch.put("status", "done");
                patch.put("error", "");
                exported.applyTo(patch, originalPath, size);
                synchronized (messageFileLock) {
                    store.updateByTaskId(peerID, taskID, patch);
                }
                if (exported.ok()) {
                    deleteStagingFile(this, originalPath);
                }
                notifyFileDone(peerID, exported.fileName, openTarget);
                broadcastEvent("messageUpdated", peerID, null, null);
            } catch (JSONException ignored) {
            }
        }, "nwt-export-file").start();
    }

    private void handleGroupFileDone(final JSONObject ev) {
        final String groupID = ev.optString("groupID", "");
        final String senderPeerID = ev.optString("senderPeerID", "");
        final String conversationID = "group:" + groupID;
        final long packetID = ev.optLong("packetID", 0);
        final int index = ev.optInt("index", 0);
        final String originalPath = ev.optString("path", "");
        final String name = ev.optString("name", "");
        final long size = ev.optLong("size", 0);
        new Thread(() -> {
            ExportedFile exported = exportReceivedFile(this, originalPath, name,
                    conversationName(conversationID), "group file export");
            String openTarget = exported.openTarget(originalPath);
            try {
                JSONObject patch = new JSONObject();
                patch.put("status", "done");
                patch.put("error", "");
                exported.applyTo(patch, originalPath, size);
                synchronized (messageFileLock) {
                    store.updateByPacketPartFrom(conversationID, packetID, senderPeerID, index, patch);
                }
                if (exported.ok()) {
                    deleteStagingFile(this, originalPath);
                }
                notifyFileDone(conversationID, exported.fileName, openTarget);
                broadcastEvent("messageUpdated", conversationID, null, null);
            } catch (JSONException ignored) {
            }
        }, "nwt-export-group-file").start();
    }

    /** Result of copying a received file into the public Download folder. */
    static final class ExportedFile {
        String uri = "";
        /** Renamed public file, named after the sender's original name. */
        String exportedPath = "";
        /** Human readable location, e.g. Download/Nwt/张三/报告.pdf. */
        String location = "";
        /** Name the public file actually got (after de-duplication, if any). */
        String fileName = "";
        /** Private copy kept inside the app; used for re-export. */
        String path = "";
        String error = "";

        boolean ok() {
            return TextUtils.isEmpty(error);
        }

        /** Extra fields to write on the chat message record, if truly saved. */
        void applyTo(JSONObject patch, String originalPath, long size) throws JSONException {
            patch.put("filePath", originalPath);
            patch.put("fileSize", size);
            patch.put("progressDone", size);
            patch.put("progressTotal", size);
            if (!ok()) {
                patch.put("exportError", error);
                return;
            }
            patch.put("exportedPath", exportedPath);
            patch.put("publicUri", uri);
            patch.put("savedLocation", location);
            patch.put("fileName", fileName);
            patch.put("exportError", "");
        }

        String openTarget(String originalPath) {
            if (!TextUtils.isEmpty(uri)) {
                return uri;
            }
            if (!TextUtils.isEmpty(exportedPath) && new File(exportedPath).isFile()) {
                return exportedPath;
            }
            return originalPath;
        }
    }

    /**
     * Builds the public file name from the name the sender offered. A sender
     * may transmit a full Windows path (e.g. "C:\\Users\\x\\视频\\a.mp4");
     * only its last segment is the file name, on both Windows and Android.
     */
    private static String receivedFileName(String displayName, String originalPath) {
        String wanted = baseName(displayName);
        if (wanted.isEmpty() || "file".equals(wanted) && TextUtils.isEmpty(displayName)) {
            wanted = baseName(originalPath == null ? "" : new File(originalPath).getName());
        }
        if (nameHasNoExtension(wanted)) {
            String ext = extensionOf(originalPath == null ? "" : new File(originalPath).getName());
            if (!ext.isEmpty()) {
                wanted = wanted + ext;
            }
        }
        return wanted;
    }

    /**
     * Last path segment of a sender-side name, accepting both slash styles
     * and dropping empty trailing separators. Returns "" when nothing usable
     * is left, so callers can fall back to the received file's temp name.
     */
    private static String baseName(String raw) {
        if (raw == null) {
            return "";
        }
        String normalized = raw.trim().replace('\\', '/');
        int slash = normalized.lastIndexOf('/');
        String last = (slash >= 0 ? normalized.substring(slash + 1) : normalized).trim();
        // A path ending in a separator (".../") has no file name.
        if (last.isEmpty() || ".".equals(last) || "..".equals(last)) {
            return "";
        }
        return Util.sanitizeFileName(last);
    }

    private static boolean nameHasNoExtension(String name) {
        int dot = name.lastIndexOf('.');
        return dot <= 0 || dot == name.length() - 1;
    }

    private static String extensionOf(String name) {
        int dot = name.lastIndexOf('.');
        if (dot <= 0 || dot == name.length() - 1 || name.length() - dot > 16) {
            return "";
        }
        return name.substring(dot);
    }

    /**
     * Copies a received file into {@code Download/Nwt/<conversation>/}.
     *
     * <p>The public file keeps the sender's original file name and extension.
     * The protocol's {@code name} may carry a full sender path, so only its
     * last segment is used. A name already taken in the folder gets a numeric
     * suffix before the extension: {@code 图片 (1).png}, {@code 图片 (2).png}
     * (same rule as the private folder). Older versions saved received files
     * as {@code 1681234567890_xxx.tmp} or with the sender's full path, so the
     * destination name is always derived from the sender offer, never from
     * the private temp file.
     */
    static ExportedFile exportReceivedFile(Context context, String originalPath,
                                           String displayName, String conversation,
                                           String logLabel) {
        ExportedFile exported = new ExportedFile();
        File source = new File(originalPath == null ? "" : originalPath);
        if (!source.isFile() || source.length() <= 0) {
            exported.error = "接收文件不存在或为空";
            return exported;
        }
        String folder = Util.sanitizeFileName(conversation);
        String wanted = receivedFileName(displayName, originalPath);
        exported.fileName = wanted;
        exported.path = originalPath;
        try {
            File base = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS), "Nwt");
            File dir = new File(base, folder);
            if (Build.VERSION.SDK_INT >= 29) {
                if (!dir.exists() && !dir.mkdirs()) {
                    throw new IOException("无法创建下载目录");
                }
                // Pick the next free name in the conversation folder and add
                // it to the media index. Copying through MediaStore.insert()
                // with an existing name makes the provider reuse the same
                // physical path, which fails with UNIQUE[_data] on update.
                File dest = FileExporter.uniqueFile(dir, wanted);
                String chosen = dest.getName();
                exported.fileName = chosen;
                exported.location = "Download/Nwt/" + folder + "/" + chosen;
                exported.exportedPath = dest.getAbsolutePath();
                ContentResolver resolver = context.getContentResolver();
                ContentValues values = new ContentValues();
                values.put(MediaStore.Downloads.DISPLAY_NAME, chosen);
                values.put(MediaStore.Downloads.MIME_TYPE, FileExporter.mimeFor(chosen));
                values.put(MediaStore.Downloads.RELATIVE_PATH,
                        Environment.DIRECTORY_DOWNLOADS + "/Nwt/" + folder);
                values.put(MediaStore.Downloads.IS_PENDING, 1);
                Uri uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (uri == null) {
                    throw new IOException("系统下载目录拒绝创建文件");
                }
                try {
                    if (!FileExporter.copy(source, resolver.openOutputStream(uri))) {
                        throw new IOException("写入不完整");
                    }
                    // Publish through the same URI. copy() closed and flushed
                    // the stream; providers may update their size bookkeeping
                    // a moment later, so checking size right here is racy.
                    values.clear();
                    values.put(MediaStore.Downloads.IS_PENDING, 0);
                    resolver.update(uri, values, null, null);
                } catch (Throwable t) {
                    try {
                        resolver.delete(uri, null, null);
                    } catch (Throwable ignored) {
                    }
                    // The copy failed half-way: do not leave a partial file
                    // behind, otherwise the next name would skip a number.
                    //noinspection ResultOfMethodCallIgnored
                    new File(dest.getAbsolutePath()).delete();
                    throw t instanceof IOException ? (IOException) t
                            : new IOException("保存到下载目录失败：" + t.getMessage(), t);
                }
                exported.uri = uri.toString();
                return exported;
            }
            if (context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    != PackageManager.PERMISSION_GRANTED) {
                throw new IOException("需要存储权限才能保存到下载目录");
            }
            if (!dir.exists() && !dir.mkdirs()) {
                throw new IOException("无法创建下载目录");
            }
            File dest = FileExporter.uniqueFile(dir, wanted);
            try (FileOutputStream out = new FileOutputStream(dest)) {
                if (!FileExporter.copy(source, out)) {
                    throw new IOException("写入不完整");
                }
            }
            exported.fileName = dest.getName();
            exported.location = "Download/Nwt/" + folder + "/" + dest.getName();
            exported.exportedPath = dest.getAbsolutePath();
            MediaScannerConnection.scanFile(context,
                    new String[]{dest.getAbsolutePath()},
                    new String[]{FileExporter.mimeFor(dest.getName())}, null);
            return exported;
        } catch (Throwable t) {
            exported.error = String.valueOf(t.getMessage());
            Log.w(TAG, logLabel, t);
            return exported;
        }
    }

    static void deleteStagingFile(Context context, String path) {
        if (context == null || TextUtils.isEmpty(path)) {
            return;
        }
        try {
            File base = context.getExternalFilesDir(null);
            if (base == null) {
                return;
            }
            File root = new File(base, "Download").getCanonicalFile();
            File target = new File(path).getCanonicalFile();
            if (!target.getPath().startsWith(root.getPath() + File.separator) || !target.isFile()) {
                return;
            }
            if (!target.delete()) {
                Log.w(TAG, "failed to delete staging file: " + target);
                return;
            }
            File parent = target.getParentFile();
            if (parent != null && !parent.equals(root)) {
                String[] left = parent.list();
                if (left != null && left.length == 0) {
                    //noinspection ResultOfMethodCallIgnored
                    parent.delete();
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "delete staging file", t);
        }
    }


    private void commitStore() {
        // apply() writes asynchronously; commit() blocks until the same change
        // is on disk so that a following load() cannot observe a stale map.
        Store.get(this).commitPreferences();
    }

    private void saveImageToGalleryAsync(final String conversationID, final long packetID,
                                         final String senderPeerID, final int partIndex,
                                         final String path, final String mime) {
        if (TextUtils.isEmpty(path)) {
            return;
        }
        new Thread(() -> {
            JSONObject patch = new JSONObject();
            try {
                String ext = ".png";
                if ("image/jpeg".equals(mime)) {
                    ext = ".jpg";
                } else if ("image/gif".equals(mime)) {
                    ext = ".gif";
                }
                String suggested = "nwt_image" + ext;
                String location = ImageExporter.saveSync(this, path, suggested);
                patch.put("savedGallery", true);
                patch.put("galleryLocation", location);
            } catch (Throwable t) {
                Log.w(TAG, "gallery save", t);
                try {
                    patch.put("savedGallery", false);
                    patch.put("galleryError", String.valueOf(t.getMessage()));
                } catch (JSONException ignored) {
                }
            }
            synchronized (messageFileLock) {
                if (!TextUtils.isEmpty(senderPeerID)) {
                    store.updateByPacketPartFrom(conversationID, packetID, senderPeerID, partIndex, patch);
                } else {
                    store.updateByPacketPart(conversationID, packetID, partIndex, patch);
                }
            }
            commitStore();
            broadcastEvent("messageUpdated", conversationID, null, null);
        }, "nwt-save-gallery").start();
    }

    private void handlePeer(JSONObject peer) {
        if (peer == null) {
            return;
        }
        store.upsertPeer(peer);
        String peerID = peer.optString("id", "");
        if (peer.optBoolean("online", false)) {
            requestAvatar(peerID);
            maybeProbeUpdateHost(peer);
        } else {
            avatarRequested.remove(peerID);
        }
        refreshOnlineCount();
        updateServiceNotification(notificationSummary());
        broadcastEvent("peer", peer.optString("id", null), null, null);
    }

    private void handleIncoming(JSONObject ev) throws JSONException {
        String peerID = ev.optString("peerID");
        String kind = ev.optString("kind", "text");
        if ("receipt".equals(kind)) {
            long packetID = ev.optLong("packetID", 0);
            JSONObject patch = new JSONObject();
            patch.put("status", "read");
            store.updateByPacketId(peerID, packetID, patch);
            broadcastEvent("messageUpdated", peerID, null, null);
            return;
        }
        if ("image".equals(kind)) {
            handleIncomingImage(ev);
            return;
        }
        JSONObject msg = baseMessage("in", "text");
        msg.put("packetID", ev.optLong("packetID", 0));
        msg.put("partIndex", ev.optInt("index", 0));
        msg.put("remoteMessageID", ev.optString("id", ""));
        if ("recall".equals(kind)) {
            msg.put("kind", "system");
            msg.put("text", "对方撤回了一条消息");
        } else if ("text".equals(kind)) {
            msg.put("text", ev.optString("text", ""));
        } else {
            msg.put("kind", "system");
            msg.put("text", "[收到暂不支持的消息类型]");
        }
        if (ev.optBoolean("offline", false) && ev.optLong("offlineAt", 0) > 0) {
            msg.put("time", ev.optLong("offlineAt", System.currentTimeMillis()));
            msg.put("offline", true);
        }
        if (store.addMessage(peerID, msg)) {
            String name = peerName(peerID);
            store.incrementUnread(peerID);
            notifyMessage(peerID, msg);
            broadcastEvent("message", peerID, null, null);
        }
    }

    private void handleIncomingImage(JSONObject ev) throws JSONException {
        String peerID = ev.optString("peerID");
        JSONObject msg = baseMessage("in", "image");
        msg.put("packetID", ev.optLong("packetID", 0));
        msg.put("partIndex", ev.optInt("index", 0));
        msg.put("remoteMessageID", ev.optString("id", ""));
        msg.put("selector", ev.optLong("selector", 0));
        msg.put("text", "[图片]");
        msg.put("status", "receiving");
        if (ev.optBoolean("offline", false) && ev.optLong("offlineAt", 0) > 0) {
            msg.put("time", ev.optLong("offlineAt", System.currentTimeMillis()));
            msg.put("offline", true);
        }
        if (store.addMessage(peerID, msg)) {
            store.incrementUnread(peerID);
            notifyMessage(peerID, msg);
            broadcastEvent("message", peerID, null, null);
        }
    }

    private void handleFileOffer(JSONObject ev) throws JSONException {
        String peerID = ev.optString("peerID");
        long taskID = ev.optLong("taskID", 0);
        JSONObject msg = baseMessage("in", "file");
        msg.put("taskID", taskID);
        msg.put("fileID", ev.optLong("fileID", 0));
        msg.put("fileName", ev.optString("name", "file"));
        msg.put("fileSize", ev.optLong("size", 0));
        msg.put("filePath", ev.optString("path", ""));
        msg.put("progressDone", 0);
        msg.put("progressTotal", ev.optLong("size", 0));
        msg.put("status", "pending");
        msg.put("error", "");
        msg.put("exportError", "");
        msg.put("publicUri", "");
        msg.put("exportedPath", "");
        msg.put("savedLocation", "");
        if (store.upsertIncomingFileOffer(peerID, msg)) {
            store.incrementUnread(peerID);
            notifyMessage(peerID, msg);
            broadcastEvent("message", peerID, null, null);
        } else {
            broadcastEvent("messageUpdated", peerID, null, null);
        }
    }

    private JSONObject baseMessage(String direction, String kind) throws JSONException {
        JSONObject msg = new JSONObject();
        msg.put("localId", UUID.randomUUID().toString());
        msg.put("direction", direction);
        msg.put("kind", kind);
        msg.put("time", System.currentTimeMillis());
        msg.put("status", "out".equals(direction) ? "sending" : "received");
        msg.put("packetID", 0);
        msg.put("taskID", 0);
        msg.put("offline", false);
        return msg;
    }

    // ------------------------------------------------------------------ actions

    private void handleSendText(Intent intent) {
        final String peerID = intent.getStringExtra("peerID");
        final String text = intent.getStringExtra("text");
        final String localId = intent.getStringExtra("localId");
        if (TextUtils.isEmpty(peerID) || TextUtils.isEmpty(text) || TextUtils.isEmpty(localId)) {
            return;
        }
        sendOnWorker("nwt-send-text", () -> {
            try {
                String packetText = Mobile.sendText(peerID, text);
                JSONObject patch = new JSONObject();
                patch.put("packetID", Long.parseLong(packetText));
                patch.put("status", "sent");
                applyMessagePatch(peerID, localId, patch);
                broadcastEvent("messageUpdated", peerID, null, null);
            } catch (Throwable t) {
                markSendFailed(peerID, localId, String.valueOf(t.getMessage()));
            }
        });
    }

    private void handleDownloadFile(Intent intent) {
        final String groupID = intent.getStringExtra("groupID");
        final String name = intent.getStringExtra("name");
        final long size = intent.getLongExtra("size", 0);
        if (!TextUtils.isEmpty(groupID)) {
            final String senderPeerID = intent.getStringExtra("senderPeerID");
            final String fileRef = intent.getStringExtra("fileRef");
            final long packetID = intent.getLongExtra("packetID", 0);
            final int partIndex = intent.getIntExtra("partIndex", 0);
            if (TextUtils.isEmpty(senderPeerID) || TextUtils.isEmpty(fileRef) || packetID <= 0) {
                return;
            }
            final String conversationID = "group:" + groupID;
            try {
                JSONObject patch = new JSONObject();
                patch.put("status", "receiving");
                patch.put("progressDone", 0);
                patch.put("progressTotal", size);
                patch.put("error", "");
                synchronized (messageFileLock) {
                    store.updateByPacketPartFrom(conversationID, packetID, senderPeerID, partIndex, patch);
                }
            } catch (JSONException ignored) {
            }
            broadcastEvent("messageUpdated", conversationID, null, null);
            sendOnWorker("nwt-download-group-file", () -> {
                try {
                    Mobile.downloadGroupFile(groupID, senderPeerID, fileRef,
                            name == null ? "" : name, size, packetID, partIndex);
                } catch (Throwable t) {
                    markGroupDownloadFailed(conversationID, packetID, senderPeerID, partIndex,
                            String.valueOf(t.getMessage()));
                }
            });
            return;
        }
        final String peerID = intent.getStringExtra("peerID");
        final long taskID = intent.getLongExtra("taskID", 0);
        final long fileID = intent.getLongExtra("fileID", 0);
        if (TextUtils.isEmpty(peerID) || taskID <= 0 || fileID <= 0) {
            return;
        }
        try {
            JSONObject patch = new JSONObject();
            patch.put("status", "receiving");
            patch.put("progressDone", 0);
            patch.put("progressTotal", size);
            patch.put("error", "");
            synchronized (messageFileLock) {
                store.updateByTaskId(peerID, taskID, patch);
            }
        } catch (JSONException ignored) {
        }
        broadcastEvent("messageUpdated", peerID, null, null);
        sendOnWorker("nwt-download-file", () -> {
            try {
                Mobile.downloadFile(peerID, taskID, fileID, size, name == null ? "" : name);
            } catch (Throwable t) {
                markFileDownloadFailed(peerID, taskID, String.valueOf(t.getMessage()));
            }
        });
    }

    private void markFileDownloadFailed(String peerID, long taskID, String error) {
        try {
            JSONObject patch = new JSONObject();
            patch.put("status", "error");
            patch.put("error", TextUtils.isEmpty(error) ? "文件下载失败" : error);
            synchronized (messageFileLock) {
                store.updateByTaskId(peerID, taskID, patch);
            }
        } catch (JSONException ignored) {
        }
        broadcastEvent("messageUpdated", peerID, null, null);
    }

    private void markGroupDownloadFailed(String conversationID, long packetID, String senderPeerID,
                                         int partIndex, String error) {
        try {
            JSONObject patch = new JSONObject();
            patch.put("status", "error");
            patch.put("error", TextUtils.isEmpty(error) ? "群文件下载失败" : error);
            synchronized (messageFileLock) {
                store.updateByPacketPartFrom(conversationID, packetID, senderPeerID, partIndex, patch);
            }
        } catch (JSONException ignored) {
        }
        broadcastEvent("messageUpdated", conversationID, null, null);
    }

    private void handleSendGroupText(Intent intent) {
        final String conversationID = intent.getStringExtra("peerID");
        final String groupID = intent.getStringExtra("groupID");
        final String text = intent.getStringExtra("text");
        final String localId = intent.getStringExtra("localId");
        if (TextUtils.isEmpty(conversationID) || TextUtils.isEmpty(groupID)
                || TextUtils.isEmpty(text) || TextUtils.isEmpty(localId)) {
            return;
        }
        sendOnWorker("nwt-send-group-text", () -> {
            try {
                String packetText = Mobile.sendGroupText(groupID, text);
                JSONObject patch = new JSONObject();
                patch.put("packetID", Long.parseLong(packetText));
                patch.put("status", "sent");
                applyMessagePatch(conversationID, localId, patch);
                broadcastEvent("messageUpdated", conversationID, null, null);
            } catch (Throwable t) {
                markSendFailed(conversationID, localId, String.valueOf(t.getMessage()));
            }
        });
    }

    private void handleSendFile(Intent intent) {
        final String peerID = intent.getStringExtra("peerID");
        final String path = intent.getStringExtra("path");
        final String name = intent.getStringExtra("name");
        final String localId = intent.getStringExtra("localId");
        if (TextUtils.isEmpty(peerID) || TextUtils.isEmpty(path) || TextUtils.isEmpty(localId)) {
            return;
        }
        sendOnWorker("nwt-send-file", () -> {
            try {
                String taskText = Mobile.sendFile(peerID, path, name == null ? "" : name);
                JSONObject patch = new JSONObject();
                patch.put("taskID", Long.parseLong(taskText));
                patch.put("status", "sent");
                applyMessagePatch(peerID, localId, patch);
                broadcastEvent("messageUpdated", peerID, null, null);
            } catch (Throwable t) {
                markSendFailed(peerID, localId, String.valueOf(t.getMessage()));
            }
        });
    }

    private void handleSendImage(Intent intent) {
        final String peerID = intent.getStringExtra("peerID");
        final String path = intent.getStringExtra("path");
        final String localId = intent.getStringExtra("localId");
        if (TextUtils.isEmpty(peerID) || TextUtils.isEmpty(path) || TextUtils.isEmpty(localId)) {
            return;
        }
        sendOnWorker("nwt-send-image", () -> {
            try {
                String raw = Mobile.sendImage(peerID, path);
                JSONObject result = new JSONObject(raw);
                JSONObject patch = new JSONObject();
                patch.put("packetID", Long.parseLong(result.optString("packetID", "0")));
                patch.put("taskID", Long.parseLong(result.optString("taskID", "0")));
                patch.put("status", "sent");
                applyMessagePatch(peerID, localId, patch);
                broadcastEvent("messageUpdated", peerID, null, null);
            } catch (Throwable t) {
                markSendFailed(peerID, localId, String.valueOf(t.getMessage()));
            }
        });
    }

    private void handleSendGroupFile(Intent intent) {
        final String conversationID = intent.getStringExtra("peerID");
        final String groupID = intent.getStringExtra("groupID");
        final String path = intent.getStringExtra("path");
        final String name = intent.getStringExtra("name");
        final String localId = intent.getStringExtra("localId");
        if (TextUtils.isEmpty(conversationID) || TextUtils.isEmpty(groupID)
                || TextUtils.isEmpty(path) || TextUtils.isEmpty(localId)) {
            return;
        }
        sendOnWorker("nwt-send-group-file", () -> {
            try {
                String raw = Mobile.sendGroupFile(groupID, path, name == null ? "" : name);
                JSONObject result = new JSONObject(raw);
                JSONObject patch = new JSONObject();
                patch.put("packetID", Long.parseLong(result.optString("packetID", "0")));
                patch.put("status", "sent");
                applyMessagePatch(conversationID, localId, patch);
                broadcastEvent("messageUpdated", conversationID, null, null);
            } catch (Throwable t) {
                markSendFailed(conversationID, localId, String.valueOf(t.getMessage()));
            }
        });
    }

    private void handleSendGroupImage(Intent intent) {
        final String conversationID = intent.getStringExtra("peerID");
        final String groupID = intent.getStringExtra("groupID");
        final String path = intent.getStringExtra("path");
        final String localId = intent.getStringExtra("localId");
        if (TextUtils.isEmpty(conversationID) || TextUtils.isEmpty(groupID)
                || TextUtils.isEmpty(path) || TextUtils.isEmpty(localId)) {
            return;
        }
        sendOnWorker("nwt-send-group-image", () -> {
            try {
                String raw = Mobile.sendGroupImage(groupID, path);
                JSONObject result = new JSONObject(raw);
                JSONObject patch = new JSONObject();
                patch.put("packetID", Long.parseLong(result.optString("packetID", "0")));
                patch.put("status", "sent");
                applyMessagePatch(conversationID, localId, patch);
                broadcastEvent("messageUpdated", conversationID, null, null);
            } catch (Throwable t) {
                markSendFailed(conversationID, localId, String.valueOf(t.getMessage()));
            }
        });
    }

    private static void sendOnWorker(String name, Runnable work) {
        new Thread(work, name).start();
    }

    private void applyMessagePatch(String conversationID, String localId, JSONObject patch) {
        synchronized (messageFileLock) {
            store.updateByLocalId(conversationID, localId, patch);
        }
    }

    private void markSendFailed(String peerID, String localId, String error) {
        try {
            JSONObject patch = new JSONObject();
            patch.put("status", "failed");
            patch.put("error", error == null ? "发送失败" : error);
            applyMessagePatch(peerID, localId, patch);
        } catch (JSONException ignored) {
        }
        broadcastEvent("messageUpdated", peerID, "发送失败：" + error, null);
    }

    private void requestAvatar(final String peerID) {
        if (TextUtils.isEmpty(peerID) || !avatarRequested.add(peerID)) {
            return;
        }
        Long retryAfter = avatarRetryAfter.get(peerID);
        if (retryAfter != null && retryAfter > System.currentTimeMillis()) {
            avatarRequested.remove(peerID);
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Mobile.fetchAvatar(peerID);
                } catch (Throwable t) {
                    avatarRequested.remove(peerID);
                }
            }
        }, "nwt-avatar").start();
    }

    private void clearAvatar(String peerID) {
        if (TextUtils.isEmpty(peerID)) {
            return;
        }
        avatarRetryAfter.remove(peerID);
        String safe = peerID.replaceAll("[^a-zA-Z0-9_-]", "_");
        File dest = new File(new File(getFilesDir(), "avatars"), safe + ".png");
        boolean changed;
        synchronized (prefCommitLock) {
            JSONObject peer = store.getPeer(peerID);
            if (peer == null || TextUtils.isEmpty(peer.optString("avatarPath", ""))) {
                changed = false;
            } else {
                store.setPeerAvatar(peerID, "");
                changed = true;
            }
            if (changed) {
                commitStore();
            }
        }
        if (changed) {
            //noinspection ResultOfMethodCallIgnored
            if (dest.exists()) dest.delete();
            broadcastEvent("peer", peerID, null, null);
        }
    }

    private void saveIncomingAvatar(String peerID) {
        if (TextUtils.isEmpty(peerID)) {
            return;
        }
        try {
            String base64 = Mobile.avatar(peerID);
            if (TextUtils.isEmpty(base64)) {
                clearAvatar(peerID);
                return;
            }
            byte[] data = Base64.decode(base64, Base64.DEFAULT);
            if (data.length == 0 || data.length > (1 << 20)) {
                avatarRequested.remove(peerID);
                return;
            }
            File dir = new File(getFilesDir(), "avatars");
            if (!dir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
            }
            String safe = peerID.replaceAll("[^a-zA-Z0-9_-]", "_");
            File dest = new File(dir, safe + ".png");
            File tmp = new File(dir, safe + ".png.part");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(data);
            }
            if (dest.exists()) {
                //noinspection ResultOfMethodCallIgnored
                dest.delete();
            }
            if (tmp.renameTo(dest)) {
                avatarRetryAfter.remove(peerID);
                synchronized (prefCommitLock) {
                    store.setPeerAvatar(peerID, dest.getAbsolutePath());
                }
                commitStore();
                broadcastEvent("peer", peerID, null, null);
            } else {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                avatarRequested.remove(peerID);
            }
        } catch (Throwable t) {
            Log.w(TAG, "avatar save", t);
            avatarRequested.remove(peerID);
        }
    }

    private void handleUpdateProfile() {
        JSONObject profile = store.loadProfile();
        if (profile == null) {
            return;
        }
        localName = profile.optString("name", "Android");
        if (!ensureStarted()) {
            return;
        }
        try {
            File imageDir = new File(getFilesDir(), "images");
            if (!imageDir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                imageDir.mkdirs();
            }
            JSONObject cfg = store.buildStartConfig(profile, "", imageDir.getAbsolutePath());
            Mobile.updateProfile(cfg.toString());
            updateServiceNotification(notificationSummary());
            broadcastEvent("profileUpdated", null, null, null);
        } catch (Throwable t) {
            lastError = String.valueOf(t.getMessage());
            broadcastEvent("error", null, "更新资料失败：" + t.getMessage(), null);
        }
    }

    private void handleProbe(String target) {
        if (TextUtils.isEmpty(target)) {
            return;
        }
        if (!ensureStarted()) {
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    String peerJSON = Mobile.probePeer(target);
                    JSONObject peer = new JSONObject(peerJSON);
                    store.upsertPeer(peer);
                    // The user explicitly asked for this peer: allow an
                    // avatar retry even if the last attempt was unanswered.
                    avatarRetryAfter.remove(peer.optString("id", ""));
                    requestAvatar(peer.optString("id", ""));
                    refreshOnlineCount();
                    broadcastEvent("peer", peer.optString("id", null), "已连接 " + peer.optString("name", target), null);
                    updateServiceNotification(notificationSummary());
                } catch (Throwable t) {
                    broadcastEvent("error", null, "连接失败：" + t.getMessage(), null);
                }
            }
        }, "nwt-probe").start();
    }

    private void handleNudge(Intent intent) {
        String peerID = intent.getStringExtra("peerID");
        if (TextUtils.isEmpty(peerID)) {
            return;
        }
        try {
            Mobile.sendNudge(peerID);
        } catch (Throwable t) {
            broadcastEvent("error", peerID, "抖动发送失败：" + t.getMessage(), null);
        }
    }

    private void handleCheckUpdate() {
        updateProbedHosts.clear();
        checkKnownUpdateHosts(true);
        new Thread(() -> {
            try {
                Thread.sleep(2200L);
            } catch (InterruptedException ignored) {
                return;
            }
            if (UpdateManager.getBestCandidate() != null) {
                broadcastEvent("updateAvailable", null, null, null);
            } else {
                broadcastEvent("updateChecked", null, "当前已是最新版本", null);
            }
        }, "nwt-update-check").start();
    }

    private void checkKnownUpdateHosts(boolean force) {
        List<String> hosts = collectUpdateHosts();
        if (!hosts.isEmpty()) {
            UpdateManager.checkHosts(hosts, force);
        }
    }

    private void maybeProbeUpdateHost(JSONObject peer) {
        String host = Util.hostOnly(peer.optString("address", ""));
        if (TextUtils.isEmpty(host) || host.startsWith("127.")) {
            return;
        }
        if (updateProbedHosts.add(host)) {
            UpdateManager.checkHosts(Collections.singletonList(host), false);
        }
    }

    private List<String> collectUpdateHosts() {
        List<String> hosts = new java.util.ArrayList<>();
        for (JSONObject peer : store.getPeerList()) {
            String host = Util.hostOnly(peer.optString("address", ""));
            if (!TextUtils.isEmpty(host) && !host.startsWith("127.") && !hosts.contains(host)) {
                hosts.add(host);
            }
        }
        return hosts;
    }

    // ------------------------------------------------------------- notifications

    private void createChannels() {
        if (Build.VERSION.SDK_INT < 26) {
            return;
        }
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) {
            return;
        }
        NotificationChannel service = new NotificationChannel(
                CH_SERVICE, getString(R.string.service_channel_name), NotificationManager.IMPORTANCE_LOW);
        service.setDescription(getString(R.string.service_channel_desc));
        service.setShowBadge(false);
        nm.createNotificationChannel(service);

        NotificationChannel messages = new NotificationChannel(
                CH_MESSAGES, getString(R.string.msg_channel_name), NotificationManager.IMPORTANCE_HIGH);
        messages.setDescription(getString(R.string.msg_channel_desc));
        messages.enableVibration(true);
        messages.enableLights(true);
        messages.setLightColor(Color.BLUE);
        nm.createNotificationChannel(messages);

        NotificationChannel update = new NotificationChannel(
                CH_UPDATE, "软件更新", NotificationManager.IMPORTANCE_DEFAULT);
        update.setDescription("局域网内发现新版本");
        nm.createNotificationChannel(update);
    }

    private PendingIntent mainPendingIntent() {
        Intent intent = new Intent(this, MainActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        return PendingIntent.getActivity(this, 0, intent, flags);
    }

    @SuppressWarnings("deprecation")
    private Notification buildServiceNotification(String text) {
        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= 26) {
            builder = new Notification.Builder(this, CH_SERVICE);
        } else {
            builder = new Notification.Builder(this);
        }
        builder.setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("内网通")
                .setContentText(text)
                .setContentIntent(mainPendingIntent())
                .setOngoing(true)
                .setShowWhen(false)
                .setColor(getColor(R.color.primary));
        return builder.build();
    }

    private void updateServiceNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(SERVICE_NOTIFICATION_ID, buildServiceNotification(text));
        }
    }

    private String notificationSummary() {
        String name = localName;
        if (TextUtils.isEmpty(name)) {
            JSONObject profile = store.loadProfile();
            name = profile == null ? "Android" : profile.optString("name", "Android");
        }
        return "在线 · " + name + " · 局域网在线 " + onlineCount + " 人";
    }

    private void refreshOnlineCount() {
        int count = 0;
        for (JSONObject peer : store.getPeerList()) {
            if (peer.optBoolean("online", false)) {
                count++;
            }
        }
        onlineCount = count;
    }

    private String peerName(String peerID) {
        JSONObject peer = store.getPeer(peerID);
        if (peer == null) {
            return "内网通用户";
        }
        String name = peer.optString("name", "");
        return name.isEmpty() ? "内网通用户" : name;
    }

    private String groupName(String groupID) {
        JSONObject group = store.getGroup(groupID);
        if (group == null) {
            return "群聊";
        }
        String name = group.optString("name", "");
        return name.isEmpty() ? "群聊" : name;
    }

    private String conversationName(String conversationID) {
        if (conversationID != null && conversationID.startsWith("group:")) {
            return groupName(conversationID.substring("group:".length()));
        }
        return peerName(conversationID);
    }

    @SuppressWarnings("deprecation")
    private void notifyMessage(String peerID, JSONObject msg) {
        if (isVisible(peerID)) {
            return;
        }
        String text = Util.preview(msg);
        if (TextUtils.isEmpty(text)) {
            text = "新消息";
        }
        Intent intent = new Intent(this, ChatActivity.class);
        intent.putExtra("peerID", peerID);
        boolean group = peerID != null && peerID.startsWith("group:");
        if (group) {
            intent.putExtra("groupID", peerID.substring("group:".length()));
            intent.putExtra("peerName", conversationName(peerID));
        } else {
            intent.putExtra("peerName", peerName(peerID));
        }
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent content = PendingIntent.getActivity(this, peerID == null ? 0 : peerID.hashCode(), intent, flags);

        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= 26) {
            builder = new Notification.Builder(this, CH_MESSAGES);
        } else {
            builder = new Notification.Builder(this);
        }
        builder.setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(conversationName(peerID))
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setContentIntent(content)
                .setShowWhen(true)
                .setColor(getColor(R.color.primary));

        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(2000 + (peerID == null ? 0 : (peerID.hashCode() & 0x0FFFFFFF)), builder.build());
        }
    }

    private void notifyFileDone(String peerID, String name, String path) {
        if (isVisible(peerID)) {
            return;
        }
        JSONObject msg = new JSONObject();
        try {
            msg.put("kind", "file");
            msg.put("fileName", name);
        } catch (JSONException ignored) {
        }
        notifyMessage(peerID, msg);
    }

    @SuppressWarnings("deprecation")
    private void notifyUpdateAvailable(UpdateManager.Candidate candidate) {
        if (candidate == null || candidate.versionCode <= UpdateManager.localVersionCode(this)) {
            return;
        }
        Intent intent = new Intent(this, MainActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent content = PendingIntent.getActivity(this, 3000, intent, flags);
        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= 26) {
            builder = new Notification.Builder(this, CH_UPDATE);
        } else {
            builder = new Notification.Builder(this);
        }
        builder.setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("发现内网通新版本")
                .setContentText("v" + candidate.versionName + " · 点击查看更新")
                .setAutoCancel(true)
                .setContentIntent(content)
                .setShowWhen(true)
                .setColor(getColor(R.color.primary));
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(3000, builder.build());
        }
    }

    // ------------------------------------------------------------------ helpers

    private void broadcastEvent(String type, String peerID, String toast, String error) {
        Intent intent = new Intent(ACTION_EVENT);
        intent.setPackage(getPackageName());
        intent.putExtra("type", type);
        if (peerID != null) {
            intent.putExtra("peerID", peerID);
        }
        if (toast != null) {
            intent.putExtra("toast", toast);
        }
        if (error != null) {
            intent.putExtra("error", error);
        }
        sendBroadcast(intent);
    }

    private static boolean isVisible(String conversationID) {
        return conversationID != null && visiblePeerIds.contains(conversationID);
    }
}
