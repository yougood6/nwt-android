package com.nwt.android;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;

final class Store {
    private static final int MAX_MESSAGES = 200;
    private static Store instance;
    private final Context context;
    private final SharedPreferences prefs;

    private Store(Context context) {
        this.context = context.getApplicationContext();
        this.prefs = this.context.getSharedPreferences("nwt_store", Context.MODE_PRIVATE);
    }

    static synchronized Store get(Context context) {
        if (instance == null) {
            instance = new Store(context);
        }
        return instance;
    }

    // ------------------------------------------------------------------ profile

    JSONObject loadProfile() {
        String raw = prefs.getString("profile", null);
        if (raw == null) {
            return null;
        }
        try {
            return new JSONObject(raw);
        } catch (JSONException e) {
            return null;
        }
    }

    JSONObject ensureProfile(String defaultName) {
        JSONObject profile = loadProfile();
        if (profile != null) {
            return profile;
        }
        profile = new JSONObject();
        try {
            profile.put("id", UUID.randomUUID().toString().replace("-", ""));
            profile.put("name", defaultName == null || defaultName.trim().isEmpty() ? "Android" : defaultName.trim());
            profile.put("group", "Default");
            profile.put("department", "");
            profile.put("company", "");
            profile.put("sign", "");
            profile.put("gender", "");
            profile.put("phone", "");
            profile.put("mobile", "");
            profile.put("email", "");
            profile.put("status", 0);
        } catch (JSONException ignored) {
        }
        saveProfile(profile);
        return profile;
    }

    void saveProfile(JSONObject profile) {
        prefs.edit().putString("profile", profile.toString()).apply();
    }

    JSONObject buildStartConfig(JSONObject profile, String downloadDir, String imageDir) {
        JSONObject cfg = new JSONObject();
        try {
            cfg.put("id", profile.optString("id", ""));
            cfg.put("name", profile.optString("name", "Android"));
            cfg.put("group", profile.optString("group", "Default"));
            cfg.put("department", profile.optString("department", ""));
            cfg.put("company", profile.optString("company", ""));
            cfg.put("sign", profile.optString("sign", ""));
            cfg.put("gender", profile.optString("gender", ""));
            cfg.put("phone", profile.optString("phone", ""));
            cfg.put("mobile", profile.optString("mobile", ""));
            cfg.put("email", profile.optString("email", ""));
            cfg.put("status", profile.optInt("status", 0));
            cfg.put("downloadDir", downloadDir);
            cfg.put("imageDir", imageDir);
            cfg.put("discoveryPort", 9011);
            cfg.put("controlPort", 9012);
            cfg.put("transferPort", 9013);
            cfg.put("directReceive", false);
            cfg.put("disableBroadcast", false);
            JSONObject groups = groupMap();
            JSONArray savedGroups = new JSONArray();
            Iterator<String> groupKeys = groups.keys();
            while (groupKeys.hasNext()) {
                String key = groupKeys.next();
                JSONObject group = groups.optJSONObject(key);
                if (group == null) {
                    continue;
                }
                JSONObject saved = new JSONObject();
                saved.put("id", group.optString("id", key));
                saved.put("name", group.optString("name", ""));
                saved.put("owner", group.optString("owner", ""));
                JSONArray members = group.optJSONArray("members");
                saved.put("members", members == null ? new JSONArray() : members);
                savedGroups.put(saved);
            }
            if (savedGroups.length() > 0) {
                cfg.put("groups", savedGroups);
            }
        } catch (JSONException ignored) {
        }
        return cfg;
    }

    // -------------------------------------------------------------------- peers

    private JSONObject peerMap() {
        String raw = prefs.getString("peers", "{}");
        try {
            return new JSONObject(raw);
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    private void savePeerMap(JSONObject map) {
        prefs.edit().putString("peers", map.toString()).apply();
    }

    JSONObject getPeer(String id) {
        if (id == null) {
            return null;
        }
        JSONObject map = peerMap();
        JSONObject peer = map.optJSONObject(id);
        return peer == null ? null : copy(peer);
    }

    void upsertPeer(JSONObject peer) {
        if (peer == null) {
            return;
        }
        String id = peer.optString("id", "");
        if (id.isEmpty()) {
            return;
        }
        JSONObject map = peerMap();
        JSONObject old = map.optJSONObject(id);
        JSONObject merged = new JSONObject();
        int unread = old != null ? old.optInt("unread", 0) : 0;
        long lastMessageAt = old != null ? old.optLong("lastMessageAt", 0) : 0;
        try {
            if (old != null) {
                Iterator<String> keys = old.keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    merged.put(key, old.opt(key));
                }
            }
            Iterator<String> keys = peer.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                Object value = peer.opt(key);
                merged.put(key, value);
            }
            merged.put("unread", unread);
            merged.put("lastMessageAt", lastMessageAt);
            if (!merged.has("online")) {
                merged.put("online", true);
            }
        } catch (JSONException ignored) {
        }
        try {
            map.put(id, merged);
        } catch (JSONException ignored) {
        }
        savePeerMap(map);
    }

    void removePeer(String id) {
        JSONObject map = peerMap();
        map.remove(id);
        savePeerMap(map);
    }

    void markAllPeersOffline() {
        JSONObject map = peerMap();
        Iterator<String> keys = map.keys();
        boolean changed = false;
        while (keys.hasNext()) {
            JSONObject peer = map.optJSONObject(keys.next());
            if (peer == null) {
                continue;
            }
            try {
                if (peer.optBoolean("online", false)) {
                    peer.put("online", false);
                    changed = true;
                }
            } catch (JSONException ignored) {
            }
        }
        if (changed) {
            savePeerMap(map);
        }
    }

    int countOfflinePeers() {
        JSONObject map = peerMap();
        Iterator<String> keys = map.keys();
        int count = 0;
        while (keys.hasNext()) {
            JSONObject peer = map.optJSONObject(keys.next());
            if (peer != null && !peer.optBoolean("online", false)) {
                count++;
            }
        }
        return count;
    }

    int removeOfflinePeers() {
        JSONObject map = peerMap();
        List<String> remove = new ArrayList<>();
        Iterator<String> keys = map.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            JSONObject peer = map.optJSONObject(key);
            if (peer != null && !peer.optBoolean("online", false)) {
                remove.add(key);
                String avatarPath = peer.optString("avatarPath", "");
                if (!avatarPath.isEmpty()) {
                    try {
                        File avatar = new File(avatarPath);
                        String root = context.getFilesDir().getCanonicalPath() + File.separator;
                        if (avatar.getCanonicalPath().startsWith(root)) {
                            //noinspection ResultOfMethodCallIgnored
                            avatar.delete();
                        }
                    } catch (IOException ignored) {
                    }
                }
            }
        }
        for (String key : remove) {
            map.remove(key);
        }
        if (!remove.isEmpty()) {
            savePeerMap(map);
        }
        return remove.size();
    }

    void incrementUnread(String peerId) {
        JSONObject map = peerMap();
        JSONObject peer = map.optJSONObject(peerId);
        if (peer == null) {
            return;
        }
        try {
            peer.put("unread", peer.optInt("unread", 0) + 1);
            peer.put("lastMessageAt", System.currentTimeMillis());
        } catch (JSONException ignored) {
        }
        savePeerMap(map);
    }

    void clearUnread(String peerId) {
        JSONObject map = peerMap();
        JSONObject peer = map.optJSONObject(peerId);
        if (peer == null) {
            return;
        }
        try {
            peer.put("unread", 0);
        } catch (JSONException ignored) {
        }
        savePeerMap(map);
    }

    List<JSONObject> getPeerList() {
        JSONObject map = peerMap();
        List<JSONObject> list = new ArrayList<>();
        Iterator<String> keys = map.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            JSONObject peer = map.optJSONObject(key);
            if (peer != null) {
                list.add(copy(peer));
            }
        }
        Collections.sort(list, new Comparator<JSONObject>() {
            @Override
            public int compare(JSONObject a, JSONObject b) {
                boolean ao = a.optBoolean("online", false);
                boolean bo = b.optBoolean("online", false);
                if (ao != bo) {
                    return ao ? -1 : 1;
                }
                String an = a.optString("name", "");
                String bn = b.optString("name", "");
                int byName = an.compareToIgnoreCase(bn);
                if (byName != 0) {
                    return byName;
                }
                return a.optString("id", "").compareTo(b.optString("id", ""));
            }
        });
        return list;
    }

    // -------------------------------------------------------------------- groups

    private JSONObject groupMap() {
        String raw = prefs.getString("groups", "{}");
        try {
            return new JSONObject(raw);
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    private void saveGroupMap(JSONObject map) {
        prefs.edit().putString("groups", map.toString()).apply();
    }

    JSONObject getGroup(String groupId) {
        if (groupId == null) {
            return null;
        }
        JSONObject group = groupMap().optJSONObject(groupId);
        return group == null ? null : copy(group);
    }

    void upsertGroup(JSONObject group) {
        if (group == null) {
            return;
        }
        String id = group.optString("id", "");
        if (id.isEmpty()) {
            return;
        }
        JSONObject map = groupMap();
        JSONObject old = map.optJSONObject(id);
        JSONObject merged = new JSONObject();
        int unread = old != null ? old.optInt("unread", 0) : 0;
        long lastMessageAt = old != null ? old.optLong("lastMessageAt", 0) : 0;
        try {
            if (old != null) {
                merged.put("unread", old.optInt("unread", 0));
                merged.put("lastMessageAt", old.optLong("lastMessageAt", 0));
                merged.put("name", old.optString("name", ""));
                merged.put("owner", old.optString("owner", ""));
                JSONArray oldMembers = old.optJSONArray("members");
                if (oldMembers != null) {
                    merged.put("members", oldMembers);
                }
            }
            Iterator<String> keys = group.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                if ("type".equals(key)) {
                    continue;
                }
                Object value = group.opt(key);
                if (value instanceof String && ((String) value).isEmpty()
                        && old != null && !old.optString(key, "").isEmpty()) {
                    continue;
                }
                if ("members".equals(key) && old != null) {
                    boolean empty = value == null || value == JSONObject.NULL
                            || value instanceof JSONArray && ((JSONArray) value).length() == 0;
                    if (empty) {
                        JSONArray previous = old.optJSONArray("members");
                        if (previous != null && previous.length() > 0) {
                            continue;
                        }
                    }
                }
                merged.put(key, value);
            }
            merged.put("id", id);
            merged.put("unread", unread);
            merged.put("lastMessageAt", lastMessageAt);
        } catch (JSONException ignored) {
        }
        try {
            map.put(id, merged);
        } catch (JSONException ignored) {
        }
        saveGroupMap(map);
    }

    void removeGroup(String groupId) {
        if (groupId == null) {
            return;
        }
        JSONObject map = groupMap();
        map.remove(groupId);
        saveGroupMap(map);
    }

    void incrementGroupUnread(String groupId) {
        if (groupId == null || groupId.isEmpty()) {
            return;
        }
        JSONObject map = groupMap();
        JSONObject group = map.optJSONObject(groupId);
        if (group == null) {
            group = new JSONObject();
            try {
                group.put("id", groupId);
                group.put("name", "群聊");
            } catch (JSONException ignored) {
            }
        }
        try {
            group.put("unread", group.optInt("unread", 0) + 1);
            group.put("lastMessageAt", System.currentTimeMillis());
        } catch (JSONException ignored) {
        }
        try {
            map.put(groupId, group);
        } catch (JSONException ignored) {
        }
        saveGroupMap(map);
    }

    /** Flush pending SharedPreferences edits so later reads see them. */
    void commitPreferences() {
        prefs.edit().commit();
    }

    void clearGroupUnread(String groupId) {
        if (groupId == null) {
            return;
        }
        JSONObject map = groupMap();
        JSONObject group = map.optJSONObject(groupId);
        if (group == null) {
            return;
        }
        try {
            group.put("unread", 0);
        } catch (JSONException ignored) {
        }
        saveGroupMap(map);
    }

    List<JSONObject> getGroupList() {
        JSONObject map = groupMap();
        List<JSONObject> list = new ArrayList<>();
        Iterator<String> keys = map.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            JSONObject group = map.optJSONObject(key);
            if (group != null) {
                JSONObject item = copy(group);
                String groupId = item == null ? key : item.optString("id", key);
                try {
                    item.put("isGroup", true);
                    item.put("conversationID", "group:" + groupId);
                    JSONArray members = item.optJSONArray("members");
                    item.put("memberCount", members == null ? 0 : members.length());
                } catch (JSONException ignored) {
                }
                list.add(item);
            }
        }
        Collections.sort(list, new Comparator<JSONObject>() {
            @Override
            public int compare(JSONObject a, JSONObject b) {
                long at = a.optLong("lastMessageAt", 0);
                long bt = b.optLong("lastMessageAt", 0);
                if (at != bt) {
                    return at > bt ? -1 : 1;
                }
                int byName = a.optString("name", "").compareToIgnoreCase(b.optString("name", ""));
                if (byName != 0) {
                    return byName;
                }
                return a.optString("id", "").compareTo(b.optString("id", ""));
            }
        });
        return list;
    }

    List<JSONObject> getChatList() {
        final JSONObject peersMap = peerMap();
        final JSONObject groupsMap = groupMap();
        List<JSONObject> result = new ArrayList<>();
        Iterator<String> peerKeys = peersMap.keys();
        while (peerKeys.hasNext()) {
            String peerId = peerKeys.next();
            JSONObject peer = peersMap.optJSONObject(peerId);
            if (peer == null) {
                continue;
            }
            JSONArray messages = readMessages(peerId);
            if (messages.length() == 0) {
                continue;
            }
            JSONObject lastMessage = messages.optJSONObject(messages.length() - 1);
            JSONObject item = copy(peer);
            try {
                item.put("isGroup", false);
                item.put("conversationID", peerId);
                item.put("lastMessage", lastMessage);
                long lastAt = Math.max(peer.optLong("lastMessageAt", 0),
                        lastMessage == null ? 0 : lastMessage.optLong("time", 0));
                item.put("lastMessageAt", lastAt);
            } catch (JSONException ignored) {
            }
            result.add(item);
        }
        Iterator<String> groupKeys = groupsMap.keys();
        while (groupKeys.hasNext()) {
            String groupId = groupKeys.next();
            JSONObject group = groupsMap.optJSONObject(groupId);
            if (group == null) {
                continue;
            }
            String conversationID = "group:" + groupId;
            JSONArray messages = readMessages(conversationID);
            if (messages.length() == 0) {
                continue;
            }
            JSONObject lastMessage = messages.optJSONObject(messages.length() - 1);
            JSONObject item = copy(group);
            try {
                item.put("isGroup", true);
                item.put("conversationID", conversationID);
                item.put("online", true);
                item.put("status", 0);
                JSONArray members = item.optJSONArray("members");
                int memberCount = 0;
                if (members != null) {
                    for (int i = 0; i < members.length(); i++) {
                        if (members.optJSONObject(i) != null) {
                            memberCount++;
                        }
                    }
                }
                item.put("memberCount", memberCount);
                item.put("lastMessage", lastMessage);
                long lastAt = Math.max(group.optLong("lastMessageAt", 0),
                        lastMessage == null ? 0 : lastMessage.optLong("time", 0));
                item.put("lastMessageAt", lastAt);
            } catch (JSONException ignored) {
            }
            result.add(item);
        }
        Collections.sort(result, new Comparator<JSONObject>() {
            @Override
            public int compare(JSONObject a, JSONObject b) {
                long at = a.optLong("lastMessageAt", 0);
                long bt = b.optLong("lastMessageAt", 0);
                if (at != bt) {
                    return at > bt ? -1 : 1;
                }
                int byName = a.optString("name", "").compareToIgnoreCase(b.optString("name", ""));
                if (byName != 0) {
                    return byName;
                }
                return a.optString("conversationID", "").compareTo(b.optString("conversationID", ""));
            }
        });
        return result;
    }

    private void touchConversation(String conversationID, long at) {
        if (conversationID == null || conversationID.isEmpty()) {
            return;
        }
        if (conversationID.startsWith("group:")) {
            String groupId = conversationID.substring("group:".length());
            JSONObject map = groupMap();
            JSONObject group = map.optJSONObject(groupId);
            if (group == null) {
                return;
            }
            try {
                group.put("lastMessageAt", at);
            } catch (JSONException ignored) {
            }
            saveGroupMap(map);
            return;
        }
        JSONObject map = peerMap();
        JSONObject peer = map.optJSONObject(conversationID);
        if (peer == null) {
            return;
        }
        try {
            peer.put("lastMessageAt", at);
        } catch (JSONException ignored) {
        }
        savePeerMap(map);
    }

    List<JSONObject> getConversationList() {
        List<JSONObject> result = new ArrayList<>();
        for (JSONObject peer : getPeerList()) {
            JSONObject item = copy(peer);
            if (item == null) {
                continue;
            }
            try {
                item.put("isGroup", false);
                item.put("conversationID", item.optString("id", ""));
            } catch (JSONException ignored) {
            }
            result.add(item);
        }
        for (JSONObject group : getGroupList()) {
            JSONObject item = copy(group);
            if (item == null) {
                continue;
            }
            String groupId = item.optString("id", "");
            try {
                item.put("isGroup", true);
                item.put("conversationID", "group:" + groupId);
                item.put("online", true);
                item.put("status", 0);
                JSONArray members = item.optJSONArray("members");
                item.put("memberCount", members == null ? 0 : members.length());
            } catch (JSONException ignored) {
            }
            result.add(item);
        }
        Collections.sort(result, new Comparator<JSONObject>() {
            @Override
            public int compare(JSONObject a, JSONObject b) {
                boolean ag = a.optBoolean("isGroup", false);
                boolean bg = b.optBoolean("isGroup", false);
                if (ag != bg) {
                    return ag ? -1 : 1;
                }
                if (!ag) {
                    boolean ao = a.optBoolean("online", false);
                    boolean bo = b.optBoolean("online", false);
                    if (ao != bo) {
                        return ao ? -1 : 1;
                    }
                }
                int byName = a.optString("name", "").compareToIgnoreCase(b.optString("name", ""));
                if (byName != 0) {
                    return byName;
                }
                return a.optString("conversationID", "").compareTo(b.optString("conversationID", ""));
            }
        });
        return result;
    }

    String groupMemberName(String groupId, String memberId) {
        if (groupId == null || memberId == null) {
            return "";
        }
        JSONObject group = getGroup(groupId);
        if (group == null) {
            return "";
        }
        JSONArray members = group.optJSONArray("members");
        if (members == null) {
            return "";
        }
        for (int i = 0; i < members.length(); i++) {
            JSONObject member = members.optJSONObject(i);
            if (member != null && memberId.equalsIgnoreCase(member.optString("id", ""))) {
                return member.optString("name", "");
            }
        }
        return "";
    }

    // ----------------------------------------------------------------- messages

    private File chatFile(String peerId) {
        String safe = peerId == null ? "unknown" : peerId.replaceAll("[^a-zA-Z0-9_-]", "_");
        return new File(context.getFilesDir(), "chat_" + safe + ".json");
    }

    private synchronized JSONArray readMessages(String peerId) {
        File file = chatFile(peerId);
        if (!file.exists()) {
            return new JSONArray();
        }
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] data = new byte[(int) file.length()];
            int read = 0;
            while (read < data.length) {
                int n = in.read(data, read, data.length - read);
                if (n < 0) {
                    break;
                }
                read += n;
            }
            return new JSONArray(new String(data, 0, read, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private synchronized void writeMessages(String peerId, JSONArray array) {
        writeMessagesFile(chatFile(peerId), array);
    }

    private synchronized void writeMessagesFile(File file, JSONArray array) {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(array.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
        }
    }

    synchronized boolean addMessage(String peerId, JSONObject message) {
        JSONArray array = readMessages(peerId);
        long packetId = message.optLong("packetID", 0);
        String direction = message.optString("direction", "");
        String localId = message.optString("localId", "");
        int partIndex = message.optInt("partIndex", 0);
        String senderPeerID = message.optString("senderPeerID", "");
        String remoteMessageID = message.optString("remoteMessageID", "");
        if (!localId.isEmpty()) {
            for (int i = 0; i < array.length(); i++) {
                JSONObject old = array.optJSONObject(i);
                if (old != null && localId.equals(old.optString("localId", ""))) {
                    return false;
                }
            }
        }
        if (!remoteMessageID.isEmpty() && "in".equals(direction)) {
            for (int i = 0; i < array.length(); i++) {
                JSONObject old = array.optJSONObject(i);
                if (old != null && "in".equals(old.optString("direction"))
                        && remoteMessageID.equals(old.optString("remoteMessageID", ""))
                        && old.optInt("partIndex", 0) == partIndex
                        && senderPeerID.equals(old.optString("senderPeerID", ""))) {
                    return false;
                }
            }
        }
        if (packetId > 0 && "in".equals(direction)) {
            for (int i = 0; i < array.length(); i++) {
                JSONObject old = array.optJSONObject(i);
                if (old != null && "in".equals(old.optString("direction"))
                        && old.optLong("packetID", 0) == packetId
                        && old.optInt("partIndex", 0) == partIndex
                        && senderPeerID.equals(old.optString("senderPeerID", ""))) {
                    return false;
                }
            }
        }
        array.put(message);
        while (array.length() > MAX_MESSAGES) {
            array.remove(0);
        }
        writeMessages(peerId, array);
        touchConversation(peerId, System.currentTimeMillis());
        return true;
    }

    synchronized boolean upsertIncomingFileOffer(String peerId, JSONObject message) {
        JSONArray array = readMessages(peerId);
        long taskId = message.optLong("taskID", 0);
        long fileId = message.optLong("fileID", 0);
        for (int i = array.length() - 1; i >= 0; i--) {
            JSONObject old = array.optJSONObject(i);
            if (old == null || !"in".equals(old.optString("direction", ""))
                    || !"file".equals(old.optString("kind", ""))) {
                continue;
            }
            boolean sameTask = taskId > 0 && old.optLong("taskID", 0) == taskId;
            boolean sameFile = fileId > 0 && old.optLong("fileID", 0) == fileId;
            if (!sameTask && !sameFile) {
                continue;
            }
            String status = old.optString("status", "");
            if ("done".equals(status) || "receiving".equals(status) || "finalizing".equals(status)) {
                return false;
            }
            merge(old, message);
            writeMessages(peerId, array);
            return false;
        }
        return addMessage(peerId, message);
    }

    synchronized int resetInterruptedFileDownloads() {
        File[] files = context.getFilesDir().listFiles();
        if (files == null) {
            return 0;
        }
        int changedFiles = 0;
        for (File file : files) {
            String name = file.getName();
            if (!name.startsWith("chat_") || !name.endsWith(".json")) {
                continue;
            }
            try (FileInputStream in = new FileInputStream(file)) {
                byte[] data = new byte[(int) file.length()];
                int read = 0;
                while (read < data.length) {
                    int n = in.read(data, read, data.length - read);
                    if (n < 0) {
                        break;
                    }
                    read += n;
                }
                JSONArray array = new JSONArray(new String(data, 0, read, StandardCharsets.UTF_8));
                boolean changed = false;
                for (int i = 0; i < array.length(); i++) {
                    JSONObject message = array.optJSONObject(i);
                    if (message == null || !"in".equals(message.optString("direction", ""))
                            || !"file".equals(message.optString("kind", ""))) {
                        continue;
                    }
                    String status = message.optString("status", "");
                    if ("receiving".equals(status) || "finalizing".equals(status)) {
                        message.put("status", "pending");
                        message.put("progressDone", 0);
                        message.put("error", "");
                        changed = true;
                    }
                }
                if (changed) {
                    writeMessagesFile(file, array);
                    changedFiles++;
                }
            } catch (Exception ignored) {
            }
        }
        return changedFiles;
    }

    synchronized List<JSONObject> getMessages(String peerId) {
        JSONArray array = readMessages(peerId);
        List<JSONObject> result = new ArrayList<>();
        int start = Math.max(0, array.length() - MAX_MESSAGES);
        for (int i = start; i < array.length(); i++) {
            JSONObject message = array.optJSONObject(i);
            if (message != null) {
                result.add(copy(message));
            }
        }
        return result;
    }

    synchronized JSONObject findMessage(String peerId, String localId) {
        JSONArray array = readMessages(peerId);
        for (int i = array.length() - 1; i >= 0; i--) {
            JSONObject message = array.optJSONObject(i);
            if (message != null && localId.equals(message.optString("localId", ""))) {
                return copy(message);
            }
        }
        return null;
    }

    synchronized boolean updateByLocalId(String peerId, String localId, JSONObject patch) {
        JSONArray array = readMessages(peerId);
        boolean changed = false;
        for (int i = array.length() - 1; i >= 0; i--) {
            JSONObject message = array.optJSONObject(i);
            if (message != null && localId.equals(message.optString("localId", ""))) {
                merge(message, patch);
                changed = true;
                break;
            }
        }
        if (changed) {
            writeMessages(peerId, array);
        }
        return changed;
    }

    synchronized boolean updateByPacketId(String peerId, long packetId, JSONObject patch) {
        if (packetId <= 0) {
            return false;
        }
        JSONArray array = readMessages(peerId);
        boolean changed = false;
        for (int i = array.length() - 1; i >= 0; i--) {
            JSONObject message = array.optJSONObject(i);
            if (message != null && message.optLong("packetID", 0) == packetId) {
                merge(message, patch);
                changed = true;
                break;
            }
        }
        if (changed) {
            writeMessages(peerId, array);
        }
        return changed;
    }

    synchronized boolean updateByPacketPart(String peerId, long packetId, int partIndex, JSONObject patch) {
        return updateByPacketPartFrom(peerId, packetId, "", partIndex, patch);
    }

    synchronized boolean updateByPacketPartFrom(String peerId, long packetId, String senderPeerID,
                                                int partIndex, JSONObject patch) {
        if (packetId <= 0) {
            return false;
        }
        String expectedSender = senderPeerID == null ? "" : senderPeerID;
        JSONArray array = readMessages(peerId);
        boolean changed = false;
        for (int i = array.length() - 1; i >= 0; i--) {
            JSONObject message = array.optJSONObject(i);
            if (message != null && message.optLong("packetID", 0) == packetId
                    && message.optInt("partIndex", 0) == partIndex
                    && (expectedSender.isEmpty() || expectedSender.equals(message.optString("senderPeerID", "")))) {
                merge(message, patch);
                changed = true;
                break;
            }
        }
        if (changed) {
            writeMessages(peerId, array);
        }
        return changed;
    }

    void setPeerAvatar(String peerId, String path) {
        if (peerId == null || path == null) {
            return;
        }
        JSONObject map = peerMap();
        JSONObject peer = map.optJSONObject(peerId);
        if (peer == null) {
            return;
        }
        try {
            peer.put("avatarPath", path);
        } catch (JSONException ignored) {
        }
        savePeerMap(map);
    }

    synchronized boolean updateByTaskId(String peerId, long taskId, JSONObject patch) {
        if (taskId <= 0) {
            return false;
        }
        JSONArray array = readMessages(peerId);
        boolean changed = false;
        for (int i = array.length() - 1; i >= 0; i--) {
            JSONObject message = array.optJSONObject(i);
            if (message != null && message.optLong("taskID", 0) == taskId && "file".equals(message.optString("kind"))) {
                merge(message, patch);
                changed = true;
                break;
            }
        }
        if (changed) {
            writeMessages(peerId, array);
        }
        return changed;
    }

    private static void merge(JSONObject target, JSONObject patch) {
        if (patch == null) {
            return;
        }
        Iterator<String> keys = patch.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            try {
                target.put(key, patch.opt(key));
            } catch (JSONException ignored) {
            }
        }
    }

    static JSONObject copy(JSONObject source) {
        if (source == null) {
            return null;
        }
        try {
            return new JSONObject(source.toString());
        } catch (JSONException e) {
            return new JSONObject();
        }
    }
}
