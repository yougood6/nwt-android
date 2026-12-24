package com.nwt.android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.text.TextUtils;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.util.Collections;
import java.util.List;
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
    public static final String ACTION_UPDATE_PROFILE = "com.nwt.android.UPDATE_PROFILE";
    public static final String ACTION_PROBE = "com.nwt.android.PROBE";
    public static final String ACTION_NUDGE = "com.nwt.android.NUDGE";
    public static final String ACTION_REFRESH = "com.nwt.android.REFRESH";
    public static final String ACTION_CHECK_UPDATE = "com.nwt.android.CHECK_UPDATE";

    private static final String CH_SERVICE = "nwt_service";
    private static final String CH_MESSAGES = "nwt_messages";
    private static final String CH_UPDATE = "nwt_update";
    private static final int SERVICE_NOTIFICATION_ID = 1001;

    public static volatile String visiblePeerId = null;
    public static volatile boolean running = false;
    public static volatile String lastError = "";
    public static volatile int onlineCount = 0;
    public static volatile String localName = "";

    private Store store;
    private Thread pollThread;
    private volatile boolean polling = false;
    private WifiManager.MulticastLock multicastLock;
    private WifiManager.WifiLock wifiLock;
    private final Set<String> avatarRequested =
            Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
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
        if (ACTION_SEND_TEXT.equals(action)) {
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
                store.updateByPacketPart(peerID, packetID, index, patch);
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
                store.updateByPacketPart(peerID, packetID, index, patch);
                broadcastEvent("messageUpdated", peerID, null, null);
                break;
            }
            case "avatar":
                saveIncomingAvatar(ev.optString("peerID"));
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
                store.updateByPacketPartFrom(conversationID, packetID, senderPeerID, index, patch);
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
                store.updateByPacketPartFrom(conversationID, packetID, senderPeerID, index, patch);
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
                if (complete) {
                    if (!error.isEmpty()) {
                        patch.put("status", "error");
                        patch.put("error", error);
                    } else {
                        patch.put("status", "finalizing");
                    }
                } else {
                    patch.put("status", "receiving");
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
                store.updateByPacketId(peerID, packetID, patch);
                broadcastEvent("messageUpdated", peerID, null, null);
                break;
            }
            case "receipt": {
                String peerID = ev.optString("peerID");
                long packetID = ev.optLong("packetID", 0);
                JSONObject patch = new JSONObject();
                patch.put("status", "read");
                store.updateByPacketId(peerID, packetID, patch);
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
                if (complete) {
                    if (!error.isEmpty()) {
                        patch.put("status", "error");
                        patch.put("error", error);
                    } else {
                        patch.put("status", "finalizing");
                    }
                } else {
                    patch.put("status", "receiving");
                }
                store.updateByTaskId(peerID, taskID, patch);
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
                store.updateByTaskId(peerID, taskID, patch);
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
            msg.put("status", "receiving");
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
        final String name = ev.optString("name", "文件");
        final long size = ev.optLong("size", 0);
        new Thread(() -> {
            String publicUri = "";
            String exportedPath = originalPath;
            String location = originalPath;
            String exportError = "";
            try {
                File source = new File(originalPath);
                FileExporter.Result result = FileExporter.exportToDownloads(this, source, name);
                publicUri = result.uri == null ? "" : result.uri;
                exportedPath = result.path == null ? originalPath : result.path;
                location = result.location == null ? originalPath : result.location;
            } catch (Throwable t) {
                exportError = String.valueOf(t.getMessage());
                Log.w(TAG, "file export", t);
            }
            try {
                JSONObject patch = new JSONObject();
                patch.put("status", "done");
                patch.put("filePath", originalPath);
                patch.put("exportedPath", exportedPath);
                patch.put("publicUri", publicUri);
                patch.put("savedLocation", location);
                patch.put("fileSize", size);
                patch.put("progressDone", size);
                patch.put("progressTotal", size);
                if (!TextUtils.isEmpty(exportError)) {
                    patch.put("exportError", exportError);
                }
                store.updateByTaskId(peerID, taskID, patch);
                notifyFileDone(peerID, name, TextUtils.isEmpty(publicUri) ? exportedPath : publicUri);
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
        final String name = ev.optString("name", "文件");
        final long size = ev.optLong("size", 0);
        new Thread(() -> {
            String publicUri = "";
            String exportedPath = originalPath;
            String location = originalPath;
            String exportError = "";
            try {
                File source = new File(originalPath);
                FileExporter.Result result = FileExporter.exportToDownloads(this, source, name);
                publicUri = result.uri == null ? "" : result.uri;
                exportedPath = result.path == null ? originalPath : result.path;
                location = result.location == null ? originalPath : result.location;
            } catch (Throwable t) {
                exportError = String.valueOf(t.getMessage());
                Log.w(TAG, "group file export", t);
            }
            try {
                JSONObject patch = new JSONObject();
                patch.put("status", "done");
                patch.put("filePath", originalPath);
                patch.put("exportedPath", exportedPath);
                patch.put("publicUri", publicUri);
                patch.put("savedLocation", location);
                patch.put("fileSize", size);
                patch.put("progressDone", size);
                patch.put("progressTotal", size);
                if (!TextUtils.isEmpty(exportError)) {
                    patch.put("exportError", exportError);
                }
                store.updateByPacketPartFrom(conversationID, packetID, senderPeerID, index, patch);
                notifyFileDone(conversationID, name, TextUtils.isEmpty(publicUri) ? exportedPath : publicUri);
                broadcastEvent("messageUpdated", conversationID, null, null);
            } catch (JSONException ignored) {
            }
        }, "nwt-export-group-file").start();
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
            if (!TextUtils.isEmpty(senderPeerID)) {
                store.updateByPacketPartFrom(conversationID, packetID, senderPeerID, partIndex, patch);
            } else {
                store.updateByPacketPart(conversationID, packetID, partIndex, patch);
            }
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
        msg.put("status", "receiving");
        if (store.addMessage(peerID, msg)) {
            store.incrementUnread(peerID);
            notifyMessage(peerID, msg);
            broadcastEvent("message", peerID, null, null);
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
        String peerID = intent.getStringExtra("peerID");
        String text = intent.getStringExtra("text");
        String localId = intent.getStringExtra("localId");
        if (TextUtils.isEmpty(peerID) || TextUtils.isEmpty(text) || TextUtils.isEmpty(localId)) {
            return;
        }
        try {
            String packetText = Mobile.sendText(peerID, text);
            JSONObject patch = new JSONObject();
            patch.put("packetID", Long.parseLong(packetText));
            patch.put("status", "sent");
            store.updateByLocalId(peerID, localId, patch);
            broadcastEvent("messageUpdated", peerID, null, null);
        } catch (Throwable t) {
            markSendFailed(peerID, localId, String.valueOf(t.getMessage()));
        }
    }

    private void handleSendGroupText(Intent intent) {
        String conversationID = intent.getStringExtra("peerID");
        String groupID = intent.getStringExtra("groupID");
        String text = intent.getStringExtra("text");
        String localId = intent.getStringExtra("localId");
        if (TextUtils.isEmpty(conversationID) || TextUtils.isEmpty(groupID)
                || TextUtils.isEmpty(text) || TextUtils.isEmpty(localId)) {
            return;
        }
        try {
            String packetText = Mobile.sendGroupText(groupID, text);
            JSONObject patch = new JSONObject();
            patch.put("packetID", Long.parseLong(packetText));
            patch.put("status", "sent");
            store.updateByLocalId(conversationID, localId, patch);
            broadcastEvent("messageUpdated", conversationID, null, null);
        } catch (Throwable t) {
            markSendFailed(conversationID, localId, String.valueOf(t.getMessage()));
        }
    }

    private void handleSendFile(Intent intent) {
        String peerID = intent.getStringExtra("peerID");
        String path = intent.getStringExtra("path");
        String name = intent.getStringExtra("name");
        String localId = intent.getStringExtra("localId");
        if (TextUtils.isEmpty(peerID) || TextUtils.isEmpty(path) || TextUtils.isEmpty(localId)) {
            return;
        }
        try {
            String taskText = Mobile.sendFile(peerID, path, name == null ? "" : name);
            JSONObject patch = new JSONObject();
            patch.put("taskID", Long.parseLong(taskText));
            patch.put("status", "sent");
            store.updateByLocalId(peerID, localId, patch);
            broadcastEvent("messageUpdated", peerID, null, null);
        } catch (Throwable t) {
            markSendFailed(peerID, localId, String.valueOf(t.getMessage()));
        }
    }

    private void handleSendImage(Intent intent) {
        final String peerID = intent.getStringExtra("peerID");
        final String path = intent.getStringExtra("path");
        final String localId = intent.getStringExtra("localId");
        if (TextUtils.isEmpty(peerID) || TextUtils.isEmpty(path) || TextUtils.isEmpty(localId)) {
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    String raw = Mobile.sendImage(peerID, path);
                    JSONObject result = new JSONObject(raw);
                    JSONObject patch = new JSONObject();
                    patch.put("packetID", Long.parseLong(result.optString("packetID", "0")));
                    patch.put("taskID", Long.parseLong(result.optString("taskID", "0")));
                    patch.put("status", "sent");
                    store.updateByLocalId(peerID, localId, patch);
                    broadcastEvent("messageUpdated", peerID, null, null);
                } catch (Throwable t) {
                    markSendFailed(peerID, localId, String.valueOf(t.getMessage()));
                }
            }
        }, "nwt-send-image").start();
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
        new Thread(() -> {
            try {
                String raw = Mobile.sendGroupFile(groupID, path, name == null ? "" : name);
                JSONObject result = new JSONObject(raw);
                JSONObject patch = new JSONObject();
                patch.put("packetID", Long.parseLong(result.optString("packetID", "0")));
                patch.put("status", "sent");
                store.updateByLocalId(conversationID, localId, patch);
                broadcastEvent("messageUpdated", conversationID, null, null);
            } catch (Throwable t) {
                markSendFailed(conversationID, localId, String.valueOf(t.getMessage()));
            }
        }, "nwt-send-group-file").start();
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
        new Thread(() -> {
            try {
                String raw = Mobile.sendGroupImage(groupID, path);
                JSONObject result = new JSONObject(raw);
                JSONObject patch = new JSONObject();
                patch.put("packetID", Long.parseLong(result.optString("packetID", "0")));
                patch.put("status", "sent");
                store.updateByLocalId(conversationID, localId, patch);
                broadcastEvent("messageUpdated", conversationID, null, null);
            } catch (Throwable t) {
                markSendFailed(conversationID, localId, String.valueOf(t.getMessage()));
            }
        }, "nwt-send-group-image").start();
    }

    private void markSendFailed(String peerID, String localId, String error) {
        try {
            JSONObject patch = new JSONObject();
            patch.put("status", "failed");
            patch.put("error", error == null ? "发送失败" : error);
            store.updateByLocalId(peerID, localId, patch);
        } catch (JSONException ignored) {
        }
        broadcastEvent("messageUpdated", peerID, "发送失败：" + error, null);
    }

    private void requestAvatar(final String peerID) {
        if (TextUtils.isEmpty(peerID) || !avatarRequested.add(peerID)) {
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

    private void saveIncomingAvatar(String peerID) {
        if (TextUtils.isEmpty(peerID)) {
            return;
        }
        try {
            String base64 = Mobile.avatar(peerID);
            if (TextUtils.isEmpty(base64)) {
                File dir = new File(getFilesDir(), "avatars");
                String safe = peerID.replaceAll("[^a-zA-Z0-9_-]", "_");
                File dest = new File(dir, safe + ".png");
                if (dest.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    dest.delete();
                }
                store.setPeerAvatar(peerID, "");
                broadcastEvent("peer", peerID, null, null);
                return;
            }
            byte[] data = Base64.decode(base64, Base64.DEFAULT);
            if (data.length == 0 || data.length > (1 << 20)) {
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
                store.setPeerAvatar(peerID, dest.getAbsolutePath());
                broadcastEvent("peer", peerID, null, null);
            } else {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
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
        if (peerID != null && peerID.equals(visiblePeerId)) {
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
        if (peerID != null && peerID.equals(visiblePeerId)) {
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
}
