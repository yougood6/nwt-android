package com.nwt.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONException;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public class ChatActivity extends Activity {
    private static final int REQ_PICK_FILE = 3001;
    private static final int REQ_PICK_IMAGE = 3002;
    private Store store;
    private String peerID;
    private String peerName;
    private String groupID;
    private boolean isGroup;
    private final List<JSONObject> messages = new ArrayList<>();
    private MessageAdapter adapter;
    private ListView list;
    private EditText input;
    private TextView peerNameView;
    private TextView peerStateView;
    private TextView peerAvatar;
    private ImageView peerAvatarImage;
    private View peerOnlineDot;
    private ImageView sendButton;

    private final BroadcastReceiver eventReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String toast = intent.getStringExtra("toast");
            if (toast != null && !toast.isEmpty()) {
                Toast.makeText(ChatActivity.this, toast, Toast.LENGTH_SHORT).show();
            }
            String error = intent.getStringExtra("error");
            if (error != null && !error.isEmpty()) {
                Toast.makeText(ChatActivity.this, error, Toast.LENGTH_LONG).show();
            }
            String eventType = intent.getStringExtra("type");
            String eventPeer = intent.getStringExtra("peerID");
            // Only the conversation this screen shows may trigger a reload. Events
            // for other chats (or toasts) must not yank the list scroll position,
            // otherwise plain scrolling while other people chat gets undone.
            boolean incomingMessage = "message".equals(eventType)
                    && peerID.equals(eventPeer);
            reload(incomingMessage);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        peerID = getIntent().getStringExtra("peerID");
        peerName = getIntent().getStringExtra("peerName");
        groupID = getIntent().getStringExtra("groupID");
        if (TextUtils.isEmpty(groupID) && peerID != null && peerID.startsWith("group:")) {
            groupID = peerID.substring("group:".length());
        }
        isGroup = !TextUtils.isEmpty(groupID);
        if (TextUtils.isEmpty(peerID)) {
            finish();
            return;
        }
        store = Store.get(this);
        setContentView(R.layout.activity_chat);
        EdgeToEdge.setup(this, findViewById(R.id.chatHeader), findViewById(R.id.chatRoot));
        list = findViewById(R.id.listMessages);
        input = findViewById(R.id.inputMsg);
        peerNameView = findViewById(R.id.peerName);
        peerStateView = findViewById(R.id.peerState);
        peerAvatar = findViewById(R.id.peerAvatar);
        peerAvatarImage = findViewById(R.id.peerAvatarImage);
        peerOnlineDot = findViewById(R.id.peerOnlineDot);
        sendButton = findViewById(R.id.btnSend);
        list.setEmptyView(findViewById(R.id.chatEmpty));
        adapter = new MessageAdapter();
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, position, id) -> showMessageDetails(messages.get(position)));

        findViewById(R.id.btnBack).setOnClickListener(v -> finish());
        sendButton.setOnClickListener(v -> sendText());
        findViewById(R.id.btnAttach).setOnClickListener(v -> pickFile());
        findViewById(R.id.btnPickImage).setOnClickListener(v -> pickImage());
        findViewById(R.id.btnNudge).setOnClickListener(v -> sendNudge());
        if (isGroup) {
            findViewById(R.id.btnNudge).setVisibility(View.GONE);
            input.setHint("发群消息…");
        }
        input.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                updateSendButton();
            }
        });
        updateSendButton();
    }

    private void updateSendButton() {
        boolean hasText = !input.getText().toString().trim().isEmpty();
        sendButton.setEnabled(hasText);
        sendButton.setAlpha(hasText ? 1f : 0.45f);
    }

    @Override
    protected void onStart() {
        super.onStart();
        IntentFilter filter = new IntentFilter(NwtService.ACTION_EVENT);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(eventReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(eventReceiver, filter);
        }
    }

    @Override
    protected void onStop() {
        try {
            unregisterReceiver(eventReceiver);
        } catch (IllegalArgumentException ignored) {
        }
        super.onStop();
    }

    @Override
    protected void onResume() {
        super.onResume();
        NwtService.visiblePeerIds.add(peerID);
        if (isGroup) {
            store.clearGroupUnread(groupID);
        } else {
            store.clearUnread(peerID);
        }
        reload(true);
    }

    @Override
    protected void onPause() {
        // A -> B: B.onResume clears our flag and sets its own key, so only the
        // owner of the visible conversation may clear the key.
        NwtService.visiblePeerIds.remove(peerID);
        super.onPause();
    }

    private void sendAction(Intent intent) {
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(intent);
        } else {
            startService(intent);
        }
    }

    private void reload(boolean scrollToBottom) {
        messages.clear();
        messages.addAll(store.getMessages(peerID));
        adapter.notifyDataSetChanged();
        updateHeader();
        if (scrollToBottom && !messages.isEmpty()) {
            list.post(() -> {
                if (isFinishing()) {
                    return;
                }
                list.setSelection(adapter.getCount() - 1);
                list.postDelayed(() -> {
                    if (!isFinishing() && adapter.getCount() > 0) {
                        list.setSelection(adapter.getCount() - 1);
                    }
                }, 80L);
            });
        }
    }

    private void updateHeader() {
        if (isGroup) {
            JSONObject group = store.getGroup(groupID);
            String name = group == null ? peerName : group.optString("name", "");
            if (TextUtils.isEmpty(name)) {
                name = "群聊";
            }
            peerName = name;
            peerNameView.setText(name);
            peerAvatar.setText(Util.initial(name));
            peerAvatar.setBackground(Util.avatarDrawable(name + peerID));
            peerAvatarImage.setTag(null);
            peerAvatarImage.setImageDrawable(null);
            peerAvatarImage.setVisibility(View.GONE);
            peerOnlineDot.setBackgroundResource(R.drawable.dot_online);
            JSONArray members = group == null ? null : group.optJSONArray("members");
            int count = members == null ? 0 : members.length();
            peerStateView.setText(count > 0 ? "群聊 · " + count + " 人" : "内网通群聊");
            return;
        }
        JSONObject peer = store.getPeer(peerID);
        if (peer != null) {
            String name = peer.optString("name", "");
            if (!name.isEmpty()) {
                peerName = name;
            }
        }
        String displayName = TextUtils.isEmpty(peerName) ? "内网通用户" : peerName;
        peerNameView.setText(displayName);
        peerAvatar.setText(Util.initial(displayName));
        peerAvatar.setBackground(Util.avatarDrawable(displayName + peerID));
        String avatarPath = peer == null ? "" : peer.optString("avatarPath", "");
        if (!avatarPath.isEmpty() && new File(avatarPath).exists()) {
            peerAvatarImage.setVisibility(View.VISIBLE);
            ImageLoader.load(avatarPath, peerAvatarImage, Util.dp(this, 42));
        } else {
            peerAvatarImage.setTag(null);
            peerAvatarImage.setImageDrawable(null);
            peerAvatarImage.setVisibility(View.GONE);
        }
        if (peer == null) {
            peerOnlineDot.setBackgroundResource(R.drawable.dot_offline);
            peerStateView.setText("正在获取联系人信息…");
            return;
        }
        boolean online = peer.optBoolean("online", false);
        int status = peer.optInt("status", 0);
        int dot = R.drawable.dot_offline;
        if (online) {
            dot = status == 1 ? R.drawable.dot_busy
                    : (status == 2 || status == 3) ? R.drawable.dot_away : R.drawable.dot_online;
        }
        peerOnlineDot.setBackgroundResource(dot);
        StringBuilder state = new StringBuilder(Util.statusLabel(online, status));
        if (online) {
            String address = Util.hostOnly(peer.optString("address", ""));
            if (!address.isEmpty()) {
                state.append(" · ").append(address);
            }
            String dept = peer.optString("department", "");
            if (!dept.isEmpty()) {
                state.append(" · ").append(dept);
            }
        }
        peerStateView.setText(state.toString());
    }

    private void sendText() {
        String text = input.getText().toString().trim();
        if (text.isEmpty()) {
            return;
        }
        String localId = UUID.randomUUID().toString();
        JSONObject msg = new JSONObject();
        try {
            msg.put("localId", localId);
            msg.put("direction", "out");
            msg.put("kind", "text");
            msg.put("text", text);
            msg.put("time", System.currentTimeMillis());
            msg.put("status", "sending");
            msg.put("packetID", 0);
            msg.put("taskID", 0);
            msg.put("offline", false);
            if (isGroup) {
                msg.put("groupID", groupID);
            }
        } catch (JSONException ignored) {
        }
        store.addMessage(peerID, msg);
        input.setText("");
        updateSendButton();
        reload(true);
        Intent intent = new Intent(this, NwtService.class)
                .setAction(NwtService.ACTION_SEND_TEXT)
                .putExtra("peerID", peerID)
                .putExtra("text", text)
                .putExtra("localId", localId);
        if (isGroup) {
            intent.putExtra("groupID", groupID);
        }
        sendAction(intent);
    }

    private void sendNudge() {
        String localId = UUID.randomUUID().toString();
        JSONObject msg = new JSONObject();
        try {
            msg.put("localId", localId);
            msg.put("direction", "out");
            msg.put("kind", "nudge");
            msg.put("text", "你发送了一个窗口抖动");
            msg.put("time", System.currentTimeMillis());
            msg.put("status", "sent");
            msg.put("packetID", 0);
            msg.put("taskID", 0);
            msg.put("offline", false);
        } catch (JSONException ignored) {
        }
        store.addMessage(peerID, msg);
        reload(true);
        sendAction(new Intent(this, NwtService.class)
                .setAction(NwtService.ACTION_NUDGE)
                .putExtra("peerID", peerID));
    }

    private void pickFile() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        try {
            startActivityForResult(intent, REQ_PICK_FILE);
        } catch (Throwable t) {
            Toast.makeText(this, "无法打开文件选择器", Toast.LENGTH_SHORT).show();
        }
    }

    private void pickImage() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("image/*");
        try {
            startActivityForResult(intent, REQ_PICK_IMAGE);
        } catch (Throwable t) {
            Toast.makeText(this, "无法打开图片选择器", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        if (requestCode != REQ_PICK_FILE && requestCode != REQ_PICK_IMAGE) {
            return;
        }
        final Uri uri = data.getData();
        final String displayName = queryDisplayName(uri);
        final boolean isImage = requestCode == REQ_PICK_IMAGE;
        final String mime = isImage ? Util.imageMimeFor(getContentResolver().getType(uri), displayName) : "";
        if (isImage && mime.isEmpty()) {
            Toast.makeText(this, "仅支持发送 PNG、JPEG、GIF 图片", Toast.LENGTH_LONG).show();
            return;
        }
        Toast.makeText(this, isImage ? "正在准备图片…" : "正在准备文件…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            copySelected(uri, displayName, mime);
        }, "nwt-copy-outbox").start();
    }

    private void copySelected(Uri uri, String displayName, String imageMime) {
        try {
            File outbox = new File(getExternalFilesDir(null), "outbox");
            if (!outbox.exists()) {
                //noinspection ResultOfMethodCallIgnored
                outbox.mkdirs();
            }
            String safeName = Util.sanitizeFileName(displayName);
            File dest = new File(outbox, System.currentTimeMillis() + "_" + safeName);
            long total = 0;
            try (InputStream in = getContentResolver().openInputStream(uri);
                 FileOutputStream out = new FileOutputStream(dest)) {
                if (in == null) {
                    throw new IllegalStateException("无法读取所选文件");
                }
                byte[] buffer = new byte[64 * 1024];
                int n;
                while ((n = in.read(buffer)) > 0) {
                    out.write(buffer, 0, n);
                    total += n;
                }
            }
            final long size = total;
            final File copied = dest;
            final String name = safeName;
            runOnUiThread(() -> {
                if (!TextUtils.isEmpty(imageMime)) {
                    if (size <= 0) {
                        Toast.makeText(ChatActivity.this, "图片为空", Toast.LENGTH_SHORT).show();
                    } else if (size > 24L * 1024 * 1024) {
                        Toast.makeText(ChatActivity.this, "图片超过 24MB，请改用“文件”发送", Toast.LENGTH_LONG).show();
                    } else {
                        startSendImage(copied, name, size, imageMime);
                    }
                } else {
                    startSendFile(copied, name, size);
                }
            });
        } catch (Throwable t) {
            runOnUiThread(() -> Toast.makeText(ChatActivity.this,
                    "读取文件失败：" + t.getMessage(), Toast.LENGTH_LONG).show());
        }
    }

    private String queryDisplayName(Uri uri) {
        String name = null;
        try (Cursor cursor = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME},
                null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (index >= 0) {
                    name = cursor.getString(index);
                }
            }
        } catch (Throwable ignored) {
        }
        if (TextUtils.isEmpty(name)) {
            name = "file";
        }
        return name;
    }

    private void startSendFile(File file, String name, long size) {
        if (size <= 0) {
            Toast.makeText(this, "内网通不支持发送空文件", Toast.LENGTH_SHORT).show();
            return;
        }
        String localId = UUID.randomUUID().toString();
        JSONObject msg = new JSONObject();
        try {
            msg.put("localId", localId);
            msg.put("direction", "out");
            msg.put("kind", "file");
            msg.put("fileName", name);
            msg.put("fileSize", size);
            msg.put("filePath", file.getAbsolutePath());
            msg.put("progressDone", 0);
            msg.put("progressTotal", size);
            msg.put("time", System.currentTimeMillis());
            msg.put("status", "sending");
            msg.put("packetID", 0);
            msg.put("taskID", 0);
            msg.put("offline", false);
            if (isGroup) {
                msg.put("groupID", groupID);
            }
        } catch (JSONException ignored) {
        }
        store.addMessage(peerID, msg);
        reload(true);
        Intent intent = new Intent(this, NwtService.class)
                .setAction(NwtService.ACTION_SEND_FILE)
                .putExtra("peerID", peerID)
                .putExtra("path", file.getAbsolutePath())
                .putExtra("name", name)
                .putExtra("localId", localId);
        if (isGroup) {
            intent.putExtra("groupID", groupID);
        }
        sendAction(intent);
    }

    private void startSendImage(File file, String name, long size, String mime) {
        String localId = UUID.randomUUID().toString();
        JSONObject msg = new JSONObject();
        try {
            msg.put("localId", localId);
            msg.put("direction", "out");
            msg.put("kind", "image");
            msg.put("imagePath", file.getAbsolutePath());
            msg.put("imageName", name);
            msg.put("imageMime", mime);
            msg.put("fileSize", size);
            msg.put("text", "[图片]");
            msg.put("time", System.currentTimeMillis());
            msg.put("status", "sending");
            msg.put("packetID", 0);
            msg.put("taskID", 0);
            msg.put("offline", false);
            if (isGroup) {
                msg.put("groupID", groupID);
            }
        } catch (JSONException ignored) {
        }
        store.addMessage(peerID, msg);
        reload(true);
        Intent intent = new Intent(this, NwtService.class)
                .setAction(NwtService.ACTION_SEND_IMAGE)
                .putExtra("peerID", peerID)
                .putExtra("path", file.getAbsolutePath())
                .putExtra("localId", localId);
        if (isGroup) {
            intent.putExtra("groupID", groupID);
        }
        sendAction(intent);
    }

    private void showMessageDetails(JSONObject msg) {
        String kind = msg.optString("kind", "text");
        if ("image".equals(kind)) {
            String path = msg.optString("imagePath", "");
            if (!path.isEmpty() && new File(path).exists()) {
                Intent viewer = new Intent(this, ImageViewerActivity.class);
                viewer.putExtra("path", path);
                viewer.putExtra("name", msg.optString("imageName", "图片"));
                startActivity(viewer);
                return;
            }
            String status = msg.optString("status", "");
            String message;
            if ("receiving".equals(status)) {
                message = "图片正在接收中…";
            } else if ("failed".equals(status)) {
                message = "图片接收失败：" + msg.optString("error", "未知错误");
            } else if ("sending".equals(status) || "sent".equals(status)) {
                message = "图片正在发送…";
            } else {
                message = "图片文件不存在或已被清理";
            }
            new AlertDialog.Builder(this)
                    .setTitle("图片")
                    .setMessage(message)
                    .setPositiveButton("关闭", null)
                    .show();
            return;
        }
        if ("file".equals(kind)) {
            String path = msg.optString("filePath", "");
            String publicUri = msg.optString("publicUri", "");
            String savedLocation = msg.optString("savedLocation", "");
            String exportError = msg.optString("exportError", "");
            String status = msg.optString("status", "");
            long done = msg.optLong("progressDone", 0);
            long total = msg.optLong("progressTotal", msg.optLong("fileSize", 0));
            String fileNameText = msg.optString("fileName", "file");
            StringBuilder message = new StringBuilder();
            message.append("文件名：").append(fileNameText).append('\n');
            message.append("大小：").append(Util.formatSize(msg.optLong("fileSize", 0))).append('\n');
            message.append("状态：").append(status);
            if (total > 0 && "receiving".equals(status)) {
                message.append(' ').append(Math.min(100, done * 100 / total)).append("%（")
                        .append(Util.formatSize(done)).append("）");
            }
            String error = msg.optString("error", "");
            if (!error.isEmpty()) {
                message.append('\n').append("错误：").append(error);
            }
            if (!exportError.isEmpty()) {
                message.append('\n').append("导出失败：").append(exportError);
            }
            if (!savedLocation.isEmpty()) {
                message.append('\n').append("保存位置：").append(savedLocation);
            } else if (!path.isEmpty()) {
                message.append('\n').append("保存位置：").append(path);
            }
            AlertDialog.Builder builder = new AlertDialog.Builder(this)
                    .setTitle("文件")
                    .setMessage(message.toString());
            boolean out = "out".equals(msg.optString("direction", ""));
            String exported = msg.optString("exportedPath", "");
            boolean exportedExists = !exported.isEmpty() && new File(exported).isFile();
            boolean hasPublicFile = !publicUri.isEmpty() || exportedExists;
            if ("done".equals(status) && hasPublicFile) {
                String openUri = publicUri;
                if (openUri.isEmpty()) {
                    openUri = new Uri.Builder().scheme("file").path(exported).build().toString();
                }
                final String openTarget = openUri;
                builder.setPositiveButton("打开文件", (dialog, which) ->
                        openExportedFile(openTarget, fileNameText));
                builder.setNegativeButton("关闭", null);
            } else if (!out && "done".equals(status) && !path.isEmpty() && new File(path).isFile()) {
                builder.setPositiveButton("导出并打开", (dialog, which) ->
                        exportExistingFile(msg, fileNameText));
                builder.setNegativeButton("关闭", null);
            } else {
                builder.setPositiveButton("关闭", null);
            }
            builder.show();
        } else {
            String text = msg.optString("text", "");
            if (text.isEmpty()) {
                return;
            }
            ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboard != null) {
                clipboard.setPrimaryClip(ClipData.newPlainText("消息", text));
                Toast.makeText(this, "已复制消息内容", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private static String exportedPath(JSONObject msg) {
        String publicPath = msg.optString("exportedPath", "");
        return publicPath.isEmpty() ? msg.optString("filePath", "") : publicPath;
    }

    /**
     * Saves a file that is marked done but has no public copy yet (either it
     * was kept only in the private folder by an older version, or the earlier
     * export failed). Uses the same conversation folder + original-name rule
     * as automatic reception.
     */
    private void exportExistingFile(final JSONObject msg, final String name) {
        final String path = msg.optString("filePath", "");
        final long taskID = msg.optLong("taskID", 0);
        final String localId = msg.optString("localId", "");
        final long packetID = msg.optLong("packetID", 0);
        final int partIndex = msg.optInt("partIndex", 0);
        final String senderPeerID = msg.optString("senderPeerID", "");
        if (TextUtils.isEmpty(path)) {
            return;
        }
        Toast.makeText(this, "正在导出到下载目录…", Toast.LENGTH_SHORT).show();
        final String conversation = isGroup ? groupID : peerID;
        final String folder = isGroup ? groupDisplayName() : singleDisplayName();
        new Thread(() -> {
            try {
                final NwtService.ExportedFile result = NwtService.exportReceivedFile(
                        getApplicationContext(), path, name, folder, "re-export file");
                JSONObject patch = new JSONObject();
                if (result.ok()) {
                    patch.put("publicUri", result.uri);
                    patch.put("exportedPath", result.exportedPath);
                    patch.put("savedLocation", result.location);
                    patch.put("fileName", result.fileName);
                    patch.put("exportError", "");
                } else {
                    patch.put("exportError", result.error);
                }
                if (isGroup && packetID > 0) {
                    store.updateByPacketPartFrom(conversation, packetID, senderPeerID, partIndex, patch);
                } else if (taskID > 0) {
                    store.updateByTaskId(conversation, taskID, patch);
                } else if (!localId.isEmpty()) {
                    store.updateByLocalId(conversation, localId, patch);
                }
                final String uri = result.uri;
                final String location = result.location;
                final String exportedName = TextUtils.isEmpty(result.fileName) ? name : result.fileName;
                final String error = result.error;
                runOnUiThread(() -> {
                    reload(false);
                    if (!result.ok()) {
                        Toast.makeText(ChatActivity.this,
                                "导出失败：" + error, Toast.LENGTH_LONG).show();
                    } else if (!TextUtils.isEmpty(uri)) {
                        openExportedFile(uri, exportedName);
                    } else {
                        Toast.makeText(ChatActivity.this,
                                "已保存到 " + location, Toast.LENGTH_LONG).show();
                    }
                });
            } catch (Throwable t) {
                runOnUiThread(() -> Toast.makeText(ChatActivity.this,
                        "导出失败：" + t.getMessage(), Toast.LENGTH_LONG).show());
            }
        }, "nwt-export-old-file").start();
    }

    private String groupDisplayName() {
        JSONObject group = store.getGroup(groupID);
        String name = group == null ? "" : group.optString("name", "");
        return TextUtils.isEmpty(name) ? "群聊" : name;
    }

    private String singleDisplayName() {
        JSONObject peer = store.getPeer(peerID);
        String name = peer == null ? "" : peer.optString("name", "");
        if (TextUtils.isEmpty(name)) {
            name = peerName == null ? "" : peerName;
        }
        return TextUtils.isEmpty(name) ? "内网通用户" : name;
    }

    private void openExportedFile(String uri, String name) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(Uri.parse(uri), Util.mimeTypeForName(name));
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                startActivity(intent);
            } catch (android.content.ActivityNotFoundException noViewer) {
                // Some types (e.g. .apk, .reg, unknown extensions) have no
                // VIEW handler; let the user at least pick where to send the file.
                Intent share = Intent.createChooser(new Intent(Intent.ACTION_SEND)
                        .setType(Util.mimeTypeForName(name))
                        .putExtra(Intent.EXTRA_STREAM, Uri.parse(uri))
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "用其他应用打开");
                share.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(share);
            }
        } catch (Throwable t) {
            Toast.makeText(this, "没有可打开此文件的应用：" + t.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private String fileStatusText(JSONObject msg) {
        String status = msg.optString("status", "");
        boolean out = "out".equals(msg.optString("direction", ""));
        boolean group = !msg.optString("groupID", "").isEmpty();
        long size = msg.optLong("fileSize", 0);
        long done = msg.optLong("progressDone", 0);
        long total = msg.optLong("progressTotal", size);
        switch (status) {
            case "receiving": {
                int percent = total > 0 ? (int) Math.min(100, done * 100 / total) : 0;
                return "正在接收 " + percent + "% · " + Util.formatSize(done) + " / " + Util.formatSize(total);
            }
            case "done":
                if (out) {
                    return "对方已接收";
                }
                boolean exported = !msg.optString("publicUri", "").isEmpty()
                        || !msg.optString("exportedPath", "").isEmpty()
                        && new File(msg.optString("exportedPath", "")).isFile();
                if (exported) {
                    return "已接收并保存 · 点击打开";
                }
                if (!msg.optString("exportError", "").isEmpty()) {
                    return "已接收，但保存到下载目录失败 · 点击查看";
                }
                return "已接收并保存 · 点击查看位置";
            case "error":
                return ("error".equals(status) && out ? "发送失败：" : "接收失败：")
                        + msg.optString("error", "未知错误");
            case "finalizing":
                return "正在保存到下载目录…";
            case "sending":
                return "正在发送…";
            case "sent":
                return group ? "已发送到群聊" : "已发送，等待对方接收";
            case "failed":
                return "发送失败：" + msg.optString("error", "未知错误");
            default:
                return Util.formatSize(size) + " · " + status;
        }
    }

    private String deliveryLabel(String status) {
        switch (status) {
            case "sending":
                return "发送中";
            case "sent":
                return "已发送";
            case "delivered":
                return "已送达";
            case "read":
                return "已读";
            case "failed":
                return "发送失败";
            default:
                return "";
        }
    }

    private final class MessageAdapter extends BaseAdapter {
        private final LayoutInflater inflater = LayoutInflater.from(ChatActivity.this);

        @Override
        public int getCount() {
            return messages.size();
        }

        @Override
        public Object getItem(int position) {
            return messages.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            if (convertView == null) {
                convertView = inflater.inflate(R.layout.item_message, parent, false);
            }
            JSONObject msg = messages.get(position);
            boolean out = "out".equals(msg.optString("direction"));
            String kind = msg.optString("kind", "text");
            LinearLayout row = convertView.findViewById(R.id.row);
            LinearLayout bubble = convertView.findViewById(R.id.bubble);
            FrameLayout avatarLeft = convertView.findViewById(R.id.avatarLeft);
            FrameLayout avatarRight = convertView.findViewById(R.id.avatarRight);
            TextView avatarLeftInitial = convertView.findViewById(R.id.avatarLeftInitial);
            TextView avatarRightInitial = convertView.findViewById(R.id.avatarRightInitial);
            ImageView avatarLeftImage = convertView.findViewById(R.id.avatarLeftImage);
            ImageView avatarRightImage = convertView.findViewById(R.id.avatarRightImage);
            TextView senderName = convertView.findViewById(R.id.senderName);
            TextView msgText = convertView.findViewById(R.id.msgText);
            TextView meta = convertView.findViewById(R.id.meta);
            TextView systemText = convertView.findViewById(R.id.systemText);
            LinearLayout fileBox = convertView.findViewById(R.id.fileBox);
            FrameLayout fileIconBox = convertView.findViewById(R.id.fileIconBox);
            ImageView fileIcon = convertView.findViewById(R.id.fileIcon);
            TextView fileName = convertView.findViewById(R.id.fileName);
            TextView fileInfo = convertView.findViewById(R.id.fileInfo);
            ProgressBar fileProgress = convertView.findViewById(R.id.fileProgress);
            LinearLayout imageBox = convertView.findViewById(R.id.imageBox);
            FrameLayout imageFrame = convertView.findViewById(R.id.imageFrame);
            ImageView imageView = convertView.findViewById(R.id.imageView);
            TextView imageStatus = convertView.findViewById(R.id.imageStatus);
            senderName.setVisibility(View.GONE);

            if ("nudge".equals(kind) || "system".equals(kind)) {
                bubble.setVisibility(View.GONE);
                systemText.setVisibility(View.VISIBLE);
                hideAvatar(avatarLeft, avatarLeftImage);
                hideAvatar(avatarRight, avatarRightImage);
                row.setGravity(Gravity.CENTER_HORIZONTAL);
                String label;
                if ("nudge".equals(kind)) {
                    label = out ? "你发送了一个窗口抖动" : "对方" + msg.optString("text", "给你发了一个窗口抖动");
                } else {
                    label = msg.optString("text", "");
                }
                String time = Util.formatTime(msg.optLong("time", 0));
                systemText.setText(time.isEmpty() ? label : label + "  ·  " + time);
                return convertView;
            }
            if ("text".equals(kind) && msg.optString("text", "").isEmpty()) {
                bubble.setVisibility(View.GONE);
                systemText.setVisibility(View.VISIBLE);
                hideAvatar(avatarLeft, avatarLeftImage);
                hideAvatar(avatarRight, avatarRightImage);
                row.setGravity(Gravity.CENTER_HORIZONTAL);
                String time = Util.formatTime(msg.optLong("time", 0));
                systemText.setText(time.isEmpty()
                        ? "旧版本未保存的消息内容"
                        : "旧版本未保存的消息内容  ·  " + time);
                return convertView;
            }

            bubble.setVisibility(View.VISIBLE);
            systemText.setVisibility(View.GONE);
            row.setGravity(out ? Gravity.END : Gravity.START);
            if (out) {
                hideAvatar(avatarLeft, avatarLeftImage);
                JSONObject profile = store.loadProfile();
                String selfName = profile == null ? "" : profile.optString("name", "");
                if (TextUtils.isEmpty(selfName)) {
                    selfName = "我";
                }
                bindAvatar(avatarRight, avatarRightInitial, avatarRightImage, selfName, selfName, "");
            } else {
                hideAvatar(avatarRight, avatarRightImage);
                String senderDisplay = msg.optString("senderName", "");
                String senderPeer = msg.optString("senderPeerID", "");
                if (!isGroup) {
                    senderPeer = peerID;
                    JSONObject peer = store.getPeer(peerID);
                    if (peer != null && !peer.optString("name", "").isEmpty()) {
                        senderDisplay = peer.optString("name", "");
                    }
                    if (TextUtils.isEmpty(senderDisplay)) {
                        senderDisplay = TextUtils.isEmpty(peerName) ? "对方" : peerName;
                    }
                } else {
                    if (TextUtils.isEmpty(senderDisplay)) {
                        senderDisplay = store.groupMemberName(groupID, senderPeer);
                    }
                    if (TextUtils.isEmpty(senderDisplay)) {
                        senderDisplay = "群成员";
                    }
                }
                JSONObject senderPeerObj = TextUtils.isEmpty(senderPeer) ? null : store.getPeer(senderPeer);
                String senderAvatar = senderPeerObj == null ? "" : senderPeerObj.optString("avatarPath", "");
                bindAvatar(avatarLeft, avatarLeftInitial, avatarLeftImage,
                        senderDisplay, senderDisplay + senderPeer, senderAvatar);
            }
            bubble.setBackgroundResource(out ? R.drawable.bg_bubble_out : R.drawable.bg_bubble_in);
            bubble.setElevation(Util.dp(ChatActivity.this, out ? 2 : 1));
            int horizontalPad = Util.dp(ChatActivity.this, "image".equals(kind) ? 8 : 14);
            bubble.setPadding(horizontalPad, Util.dp(ChatActivity.this, "image".equals(kind) ? 8 : 9),
                    horizontalPad, Util.dp(ChatActivity.this, 7));
            // The row is a horizontal LinearLayout. Android measures it left
            // to right, so for an outgoing bubble it only knows about the
            // avatar that comes AFTER it at the end: without an explicit cap
            // the text wraps to the full row width and then the avatar pushes
            // the whole bubble off the left edge (long sent messages get
            // clipped). Cap the text to the width that is really left beside
            // the avatar; incoming (avatar first) already measures fine.
            int textWidth = bubbleTextMaxWidth();
            msgText.setMaxWidth(textWidth);
            senderName.setMaxWidth(textWidth);
            msgText.setTextColor(out ? Color.WHITE : getColor(R.color.text_primary));
            meta.setTextColor(out ? Color.parseColor("#D9FFFFFF") : getColor(R.color.text_hint));
            if (isGroup && !out) {
                String sender = msg.optString("senderName", "");
                if (TextUtils.isEmpty(sender)) {
                    sender = store.groupMemberName(groupID, msg.optString("senderPeerID", ""));
                }
                if (!TextUtils.isEmpty(sender)) {
                    senderName.setText(sender);
                    senderName.setTextColor(out ? Color.WHITE : getColor(R.color.primary));
                    senderName.setVisibility(View.VISIBLE);
                }
            }

            if ("image".equals(kind)) {
                msgText.setVisibility(View.GONE);
                fileBox.setVisibility(View.GONE);
                imageBox.setVisibility(View.VISIBLE);
                String imagePath = msg.optString("imagePath", "");
                String status = msg.optString("status", "");
                if (!imagePath.isEmpty() && new File(imagePath).exists()) {
                    ImageLoader.loadSized(imagePath, imageView, imageFrame,
                            Util.dp(ChatActivity.this, 236),
                            Util.dp(ChatActivity.this, 190),
                            Util.dp(ChatActivity.this, 200),
                            Util.dp(ChatActivity.this, 190),
                            Util.dp(ChatActivity.this, 150));
                } else {
                    imageView.setTag(null);
                    imageView.setImageDrawable(null);
                    ImageLoader.loadSized("", imageView, imageFrame, 0,
                            Util.dp(ChatActivity.this, 190), Util.dp(ChatActivity.this, 236),
                            Util.dp(ChatActivity.this, 190), Util.dp(ChatActivity.this, 150));
                }
                String statusText = "";
                if ("receiving".equals(status)) {
                    statusText = "正在接收图片…";
                } else if ("failed".equals(status)) {
                    statusText = (out ? "发送失败：" : "接收失败：") + msg.optString("error", "未知错误");
                } else if (!out && msg.optBoolean("savedGallery", false)) {
                    statusText = "已保存到相册";
                }
                if (statusText.isEmpty()) {
                    imageStatus.setVisibility(View.GONE);
                } else {
                    imageStatus.setVisibility(View.VISIBLE);
                    imageStatus.setText(statusText);
                    if (out) {
                        imageStatus.setTextColor(Color.parseColor("#E6FFFFFF"));
                    } else {
                        imageStatus.setTextColor("failed".equals(status)
                                ? getColor(R.color.danger) : getColor(R.color.text_secondary));
                    }
                }
            } else if ("file".equals(kind)) {
                msgText.setVisibility(View.GONE);
                imageBox.setVisibility(View.GONE);
                imageView.setTag(null);
                imageView.setImageDrawable(null);
                fileBox.setVisibility(View.VISIBLE);
                fileBox.setBackgroundResource(out ? R.drawable.bg_file_inner_glass : R.drawable.bg_file_inner_light);
                fileIconBox.setBackgroundResource(out ? R.drawable.bg_file_icon_out : R.drawable.bg_file_icon_in);
                fileIcon.setImageTintList(ColorStateList.valueOf(out ? Color.WHITE : getColor(R.color.primary)));
                fileName.setTextColor(out ? Color.WHITE : getColor(R.color.text_primary));
                fileInfo.setTextColor(out ? Color.parseColor("#D9FFFFFF") : getColor(R.color.text_secondary));
                fileName.setText(msg.optString("fileName", "file"));
                fileInfo.setText(fileStatusText(msg));
                boolean receiving = "receiving".equals(msg.optString("status", ""));
                long done = msg.optLong("progressDone", 0);
                long total = msg.optLong("progressTotal", msg.optLong("fileSize", 0));
                int percent = total > 0 ? (int) Math.min(100, done * 100 / total) : 0;
                fileProgress.setVisibility(receiving ? View.VISIBLE : View.GONE);
                if (receiving) {
                    fileProgress.setProgress(percent);
                    fileProgress.setProgressTintList(ColorStateList.valueOf(
                            out ? Color.WHITE : getColor(R.color.primary)));
                }
            } else {
                msgText.setVisibility(View.VISIBLE);
                fileBox.setVisibility(View.GONE);
                imageBox.setVisibility(View.GONE);
                imageView.setTag(null);
                imageView.setImageDrawable(null);
                msgText.setText(msg.optString("text", ""));
            }

            StringBuilder metaText = new StringBuilder(Util.formatTime(msg.optLong("time", 0)));
            if (out && !"file".equals(kind)) {
                String label = deliveryLabel(msg.optString("status", ""));
                if (!label.isEmpty()) {
                    metaText.append(" · ").append(label);
                }
            }
            if (msg.optBoolean("offline", false)) {
                metaText.append(" · 离线补发");
            }
            meta.setText(metaText.toString());
            return convertView;
        }
    }

    /**
     * Maximum width available to the text inside a message bubble. Row =
     * list content width - avatar (36dp + 8dp margin) - bubble horizontal
     * padding (14dp each side) - a small safety margin.
     */
    private int bubbleTextMaxWidth() {
        int width = list.getWidth() > 0 ? list.getWidth()
                : getResources().getDisplayMetrics().widthPixels;
        width -= list.getPaddingLeft() + list.getPaddingRight();
        width -= Util.dp(this, 36 + 8 + 14 * 2 + 4);
        return Math.max(Util.dp(this, 96), width);
    }

    private void bindAvatar(FrameLayout box, TextView initial, ImageView image,
                            String name, String seed, String avatarPath) {
        box.setVisibility(View.VISIBLE);
        initial.setText(Util.initial(name));
        initial.setBackground(Util.avatarDrawable(seed));
        if (!TextUtils.isEmpty(avatarPath) && new File(avatarPath).exists()) {
            image.setVisibility(View.VISIBLE);
            ImageLoader.load(avatarPath, image, Util.dp(ChatActivity.this, 36));
        } else {
            image.setTag(null);
            image.setImageDrawable(null);
            image.setVisibility(View.GONE);
        }
    }

    private void hideAvatar(FrameLayout box, ImageView image) {
        box.setVisibility(View.GONE);
        image.setTag(null);
        image.setImageDrawable(null);
    }
}
