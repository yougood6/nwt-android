package com.nwt.android;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.app.ProgressDialog;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONException;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public class MainActivity extends Activity {
    private static final int REQ_NOTIFICATIONS = 1001;
    private static final int REQ_LEGACY_STORAGE = 1002;
    private static final int TAB_CHATS = 0;
    private static final int TAB_CONTACTS = 1;
    private static final int TAB_GROUPS = 2;
    private Store store;
    private final List<JSONObject> chatItems = new ArrayList<>();
    private final List<JSONObject> contactItems = new ArrayList<>();
    private final List<JSONObject> contactRows = new ArrayList<>();
    private final List<JSONObject> groupItems = new ArrayList<>();
    private final Set<String> collapsedDepartments = new HashSet<>();
    private ConversationAdapter chatAdapter;
    private ContactTreeAdapter contactAdapter;
    private PeerAdapter groupAdapter;
    private ListView list;
    private int currentTab = TAB_CHATS;
    private TextView pageTitle;
    private LinearLayout onlinePeers;
    private View onlineSection;
    private TextView summaryText;
    private TextView meAvatar;
    private TextView updateBanner;
    private TextView peerCount;
    private TextView clearOfflineButton;
    private TextView sectionTitle;
    private TextView emptyTitle;
    private TextView emptySubtitle;
    private View contactsActions;
    private View emptyRadar;
    private View emptyPills;
    private TextView tabChatsBadge;
    private LinearLayout tabChats;
    private LinearLayout tabContacts;
    private LinearLayout tabGroups;

    private final BroadcastReceiver eventReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String toast = intent.getStringExtra("toast");
            if (toast != null && !toast.isEmpty()) {
                Toast.makeText(MainActivity.this, toast, Toast.LENGTH_SHORT).show();
            }
            String error = intent.getStringExtra("error");
            if (error != null && !error.isEmpty()) {
                Toast.makeText(MainActivity.this, error, Toast.LENGTH_LONG).show();
            }
            reloadPeers();
            refreshUpdateBanner();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        store = Store.get(this);
        setContentView(R.layout.activity_main);
        EdgeToEdge.setup(this, findViewById(R.id.header), findViewById(R.id.root));
        pageTitle = findViewById(R.id.pageTitle);
        onlineSection = findViewById(R.id.onlineSection);
        onlinePeers = findViewById(R.id.onlinePeers);
        findViewById(R.id.showContacts).setOnClickListener(v -> selectTab(TAB_CONTACTS));
        findViewById(R.id.quickAdd).setOnClickListener(v -> showAddDialog());
        summaryText = findViewById(R.id.summaryText);
        meAvatar = findViewById(R.id.btnMe);
        updateBanner = findViewById(R.id.updateBanner);
        updateBanner.setOnClickListener(v -> onUpdateBannerClicked());
        peerCount = findViewById(R.id.peerCount);
        clearOfflineButton = findViewById(R.id.btnClearOffline);
        clearOfflineButton.setOnClickListener(v -> confirmClearOfflinePeers());
        sectionTitle = findViewById(R.id.sectionTitle);
        emptyTitle = findViewById(R.id.emptyTitle);
        emptySubtitle = findViewById(R.id.emptySubtitle);
        contactsActions = findViewById(R.id.contactsActions);
        emptyRadar = findViewById(R.id.emptyRadar);
        emptyPills = findViewById(R.id.emptyPills);
        tabChatsBadge = findViewById(R.id.navChatsBadge);
        tabChats = findViewById(R.id.tabChats);
        tabContacts = findViewById(R.id.tabContacts);
        tabGroups = findViewById(R.id.tabGroups);

        list = findViewById(R.id.listPeers);
        list.setEmptyView(findViewById(R.id.emptyView));
        chatAdapter = new ConversationAdapter();
        contactAdapter = new ContactTreeAdapter();
        groupAdapter = new PeerAdapter(groupItems);
        tabChats.setOnClickListener(v -> selectTab(TAB_CHATS));
        tabContacts.setOnClickListener(v -> selectTab(TAB_CONTACTS));
        tabGroups.setOnClickListener(v -> selectTab(TAB_GROUPS));
        selectTab(TAB_CHATS);

        meAvatar.setOnClickListener(v -> showProfileDialog(false));
        findViewById(R.id.btnAdd).setOnClickListener(v -> showAddDialog());
        findViewById(R.id.btnRefresh).setOnClickListener(v -> {
            startServiceAction(NwtService.ACTION_REFRESH);
            Toast.makeText(MainActivity.this, "已重新广播本机设备信息", Toast.LENGTH_SHORT).show();
        });

        requestNotificationPermission();
        requestLegacyStoragePermission();
        if (store.loadProfile() == null) {
            showProfileDialog(true);
        } else {
            startServiceAction(NwtService.ACTION_START);
        }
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
        // The process may have been frozen in the background (Doze / App
        // Standby). Probe and re-dial peers whose ENet session went stale
        // while we were asleep instead of waiting for the next sweep tick.
        if (NwtService.running) {
            new Thread(() -> {
                try {
                    mobile.Mobile.kickLinkSweep();
                } catch (Throwable ignored) {
                }
            }, "nwt-kick-sweep").start();
        }
        reloadPeers();
        refreshUpdateBanner();
        maybeInstallPendingUpdate();
    }

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFICATIONS);
        }
    }

    private void requestLegacyStoragePermission() {
        if (Build.VERSION.SDK_INT <= 28
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_LEGACY_STORAGE);
        }
    }

    private void startServiceAction(String action) {
        Intent intent = new Intent(this, NwtService.class).setAction(action);
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(intent);
        } else {
            startService(intent);
        }
    }

    private void startProbe(String target) {
        Intent intent = new Intent(this, NwtService.class)
                .setAction(NwtService.ACTION_PROBE)
                .putExtra("target", target);
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(intent);
        } else {
            startService(intent);
        }
    }

    private void selectTab(int tab) {
        currentTab = tab;
        tabChats.setSelected(tab == TAB_CHATS);
        tabContacts.setSelected(tab == TAB_CONTACTS);
        tabGroups.setSelected(tab == TAB_GROUPS);
        contactsActions.setVisibility(tab == TAB_CONTACTS ? View.VISIBLE : View.GONE);
        boolean contactsTab = tab == TAB_CONTACTS;
        findViewById(R.id.quickAdd).setVisibility(contactsTab ? View.GONE : View.VISIBLE);
        emptyRadar.setVisibility(contactsTab ? View.VISIBLE : View.GONE);
        emptyPills.setVisibility(contactsTab ? View.VISIBLE : View.GONE);
        if (tab == TAB_CHATS) {
            pageTitle.setText(R.string.app_name);
            sectionTitle.setText("最近会话");
            emptyTitle.setText("暂无聊天消息");
            emptySubtitle.setText("选择联系人或群聊，开始聊天");
            list.setAdapter(chatAdapter);
        } else if (tab == TAB_CONTACTS) {
            pageTitle.setText("联系人");
            sectionTitle.setText("组织架构");
            emptyTitle.setText("正在寻找局域网里的设备");
            emptySubtitle.setText("确保手机与电脑连接同一个 Wi-Fi，并在电脑上打开内网通");
            list.setAdapter(contactAdapter);
        } else {
            pageTitle.setText("群聊");
            sectionTitle.setText("我的群聊");
            emptyTitle.setText("还没有加入群聊");
            emptySubtitle.setText("收到内网通群邀请并同步群成员后，会显示在这里");
            list.setAdapter(groupAdapter);
        }
        reloadPeers();
    }

    private void reloadPeers() {
        chatItems.clear();
        chatItems.addAll(store.getChatList());
        contactItems.clear();
        contactItems.addAll(store.getPeerList());
        groupItems.clear();
        groupItems.addAll(store.getGroupList());
        buildContactRows();
        chatAdapter.notifyDataSetChanged();
        contactAdapter.notifyDataSetChanged();
        groupAdapter.notifyDataSetChanged();

        int online = 0;
        int totalUnread = 0;
        for (JSONObject peer : contactItems) {
            if (peer.optBoolean("online", false)) {
                online++;
            }
        }
        for (JSONObject item : chatItems) {
            totalUnread += Math.max(0, item.optInt("unread", 0));
        }
        int offline = contactItems.size() - online;
        if (currentTab == TAB_CONTACTS && offline > 0) {
            clearOfflineButton.setText("清理离线(" + offline + ")");
            clearOfflineButton.setVisibility(View.VISIBLE);
        } else {
            clearOfflineButton.setVisibility(View.GONE);
        }
        if (totalUnread > 0) {
            tabChatsBadge.setVisibility(View.VISIBLE);
            tabChatsBadge.setText(totalUnread > 99 ? "99+" : String.valueOf(totalUnread));
        } else {
            tabChatsBadge.setVisibility(View.GONE);
        }

        JSONObject profile = store.loadProfile();
        String name = profile == null ? "" : profile.optString("name", "");
        meAvatar.setText(Util.initial(name));
        meAvatar.setContentDescription("我的资料 · " + name);
        int status = profile == null ? 0 : profile.optInt("status", 0);
        findViewById(R.id.meStatus).setBackgroundResource(dotFor(NwtService.running, status));
        if (NwtService.running) {
            summaryText.setText(online > 0 ? "局域网 · " + online + " 台设备在线" : "正在扫描局域网设备…");
        } else if (!TextUtils.isEmpty(NwtService.lastError)) {
            summaryText.setText("连接失败 · " + NwtService.lastError);
        } else {
            summaryText.setText("正在连接局域网服务");
        }
        bindOnlinePeers(online);
        if (currentTab == TAB_CHATS) {
            peerCount.setText(chatItems.size() + " 个会话");
        } else if (currentTab == TAB_CONTACTS) {
            peerCount.setText(online + " 台在线");
        } else {
            peerCount.setText(groupItems.size() + " 个群聊");
        }
    }

    private void bindOnlinePeers(int online) {
        boolean visible = currentTab == TAB_CHATS && online > 0
                && getResources().getConfiguration().screenHeightDp >= 520;
        onlineSection.setVisibility(visible ? View.VISIBLE : View.GONE);
        if (!visible) {
            return;
        }
        // Store.getPeerList() sorts online peers before offline peers.
        int count = Math.min(online, 5);
        if (onlinePeers.getChildCount() > count) {
            onlinePeers.removeViews(count, onlinePeers.getChildCount() - count);
        }
        for (int i = 0; i < count; i++) {
            JSONObject peer = contactItems.get(i);
            View shortcut = onlinePeers.getChildAt(i);
            if (shortcut == null) {
                shortcut = getLayoutInflater().inflate(R.layout.item_online_peer, onlinePeers, false);
                onlinePeers.addView(shortcut);
            }
            String name = peer.optString("name", "");
            if (name.trim().isEmpty()) {
                name = "内网通用户";
            }
            TextView label = shortcut.findViewById(R.id.quickName);
            label.setText(name);
            TextView avatar = shortcut.findViewById(R.id.quickAvatar);
            avatar.setText(Util.initial(name));
            avatar.setBackground(Util.avatarDrawable(name + peer.optString("id", "")));
            bindAvatarImage(shortcut.findViewById(R.id.quickAvatarImage), peer, 44);
            shortcut.findViewById(R.id.quickOnlineDot).setBackgroundResource(
                    dotFor(true, peer.optInt("status", 0)));
            shortcut.setOnClickListener(v -> openChat(peer));
            shortcut.setOnLongClickListener(v -> {
                showPeerMenu(peer);
                return true;
            });
        }
    }

    private void bindAvatarImage(ImageView image, JSONObject peer, int sizeDp) {
        String path = peer.optString("avatarPath", "");
        boolean available = !peer.optBoolean("isGroup", false) && !path.isEmpty() && new File(path).exists();
        image.setVisibility(available ? View.VISIBLE : View.GONE);
        ImageLoader.load(available ? path : "", image, Util.dp(this, sizeDp));
    }

    private void openChat(JSONObject peer) {
        String conversationID = peer.optString("conversationID", peer.optString("id", ""));
        Intent intent = new Intent(this, ChatActivity.class);
        intent.putExtra("peerID", conversationID);
        intent.putExtra("peerName", peer.optString("name", peer.optBoolean("isGroup", false) ? "群聊" : "内网通用户"));
        if (peer.optBoolean("isGroup", false)) {
            intent.putExtra("groupID", peer.optString("id", ""));
        }
        startActivity(intent);
    }

    private void confirmClearOfflinePeers() {
        final int offline = store.countOfflinePeers();
        if (offline <= 0) {
            Toast.makeText(this, "当前没有离线用户", Toast.LENGTH_SHORT).show();
            reloadPeers();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("清理离线用户")
                .setMessage("将从本机联系人列表移除 " + offline
                        + " 个离线用户，并清理其头像缓存。\n\n不会删除本机聊天记录；对方下次上线时会重新出现在联系人列表。")
                .setPositiveButton("清理", (dialog, which) -> {
                    int removed = store.removeOfflinePeers();
                    reloadPeers();
                    Toast.makeText(MainActivity.this, "已清理 " + removed + " 个离线用户", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showGroupInfo(JSONObject group) {
        final Dialog dialog = new Dialog(this, R.style.SheetDialogTheme);
        View content = LayoutInflater.from(this).inflate(R.layout.dialog_peer_menu, null, false);
        TextView avatar = content.findViewById(R.id.peerMenuAvatar);
        ImageView avatarImage = content.findViewById(R.id.peerMenuAvatarImage);
        TextView nameView = content.findViewById(R.id.peerMenuName);
        TextView subView = content.findViewById(R.id.peerMenuSub);
        String name = group.optString("name", "群聊");
        avatar.setText(Util.initial(name));
        avatar.setBackground(Util.avatarDrawable(name + group.optString("id", "")));
        avatarImage.setVisibility(View.GONE);
        nameView.setText(name);
        JSONArray members = group.optJSONArray("members");
        StringBuilder names = new StringBuilder();
        int count = 0;
        if (members != null) {
            for (int i = 0; i < members.length(); i++) {
                JSONObject member = members.optJSONObject(i);
                String memberName = member == null ? "" : member.optString("name", "");
                if (memberName.isEmpty()) {
                    continue;
                }
                if (names.length() > 0) {
                    names.append("、");
                }
                names.append(memberName);
                count++;
            }
        }
        subView.setText(count > 0 ? "群聊 · " + count + " 人 · " + names : "内网通原生群聊");
        content.findViewById(R.id.actionNudge).setVisibility(View.GONE);
        content.findViewById(R.id.actionCopy).setVisibility(View.GONE);
        content.findViewById(R.id.actionRemove).setVisibility(View.GONE);
        content.findViewById(R.id.btnCancelPeer).setOnClickListener(v -> dialog.dismiss());
        showSheet(dialog, content);
    }

    private void showSheet(Dialog dialog, View content) {
        dialog.setContentView(content);
        dialog.setCanceledOnTouchOutside(true);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            WindowManager.LayoutParams params = window.getAttributes();
            params.width = WindowManager.LayoutParams.MATCH_PARENT;
            params.height = WindowManager.LayoutParams.WRAP_CONTENT;
            params.dimAmount = 0.45f;
            window.setAttributes(params);
            window.setGravity(Gravity.BOTTOM);
        }
        EdgeToEdge.applyBottomInset(content);
        dialog.show();
        Window shown = dialog.getWindow();
        if (shown != null) {
            shown.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT);
            shown.setGravity(Gravity.BOTTOM);
        }
    }

    private int statusIndex(int status) {
        if (status == 1) {
            return 1;
        }
        if (status == 2 || status == 3) {
            return 2;
        }
        if (status == -1) {
            return 3;
        }
        return 0;
    }

    private void selectChip(TextView[] chips, int[] selected, int index) {
        selected[0] = index;
        for (int i = 0; i < chips.length; i++) {
            chips[i].setSelected(i == index);
        }
    }

    private void hideKeyboard(View view) {
        InputMethodManager manager = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (manager != null) {
            manager.hideSoftInputFromWindow(view.getWindowToken(), 0);
        }
    }

    private void showProfileDialog(final boolean firstRun) {
        final JSONObject existing = store.ensureProfile(Build.MODEL == null ? "Android" : Build.MODEL);
        final Dialog dialog = new Dialog(this, R.style.SheetDialogTheme);
        View content = LayoutInflater.from(this).inflate(R.layout.dialog_profile, null, false);
        final EditText nickname = content.findViewById(R.id.editNick);
        final EditText department = content.findViewById(R.id.editDept);
        final EditText company = content.findViewById(R.id.editCompany);
        final EditText sign = content.findViewById(R.id.editSign);
        TextView title = content.findViewById(R.id.sheetTitle);
        TextView subtitle = content.findViewById(R.id.sheetSubtitle);
        TextView cancel = content.findViewById(R.id.btnCancelProfile);
        Button save = content.findViewById(R.id.btnSaveProfile);
        final TextView[] chips = {
                content.findViewById(R.id.chipOnline),
                content.findViewById(R.id.chipBusy),
                content.findViewById(R.id.chipAway),
                content.findViewById(R.id.chipInvisible)
        };

        nickname.setText(existing.optString("name", ""));
        department.setText(existing.optString("department", ""));
        company.setText(existing.optString("company", ""));
        sign.setText(existing.optString("sign", ""));
        if (firstRun) {
            title.setText("欢迎使用内网通");
            subtitle.setText("填好昵称，让局域网里的同事一眼认出你");
            cancel.setText("退出应用");
        }
        final int[] selected = {statusIndex(existing.optInt("status", 0))};
        selectChip(chips, selected, selected[0]);
        for (int i = 0; i < chips.length; i++) {
            final int index = i;
            chips[i].setOnClickListener(v -> selectChip(chips, selected, index));
        }
        content.findViewById(R.id.btnCheckUpdate).setOnClickListener(v -> {
            hideKeyboard(content);
            dialog.dismiss();
            startServiceAction(NwtService.ACTION_CHECK_UPDATE);
            Toast.makeText(MainActivity.this, "正在检查局域网更新…", Toast.LENGTH_SHORT).show();
        });

        save.setOnClickListener(v -> {
            String nick = nickname.getText().toString().trim();
            if (nick.isEmpty()) {
                nickname.setError("请输入昵称");
                nickname.requestFocus();
                return;
            }
            try {
                existing.put("name", nick);
                existing.put("department", department.getText().toString().trim());
                existing.put("company", company.getText().toString().trim());
                existing.put("sign", sign.getText().toString().trim());
                int[] values = {0, 1, 3, -1};
                existing.put("status", values[selected[0]]);
            } catch (JSONException ignored) {
            }
            store.saveProfile(existing);
            hideKeyboard(content);
            dialog.dismiss();
            if (!NwtService.running) {
                startServiceAction(NwtService.ACTION_START);
            } else {
                startServiceAction(NwtService.ACTION_UPDATE_PROFILE);
            }
            Toast.makeText(MainActivity.this, "资料已保存", Toast.LENGTH_SHORT).show();
            reloadPeers();
        });
        cancel.setOnClickListener(v -> {
            dialog.dismiss();
            if (firstRun) {
                finishAffinity();
            }
        });
        showSheet(dialog, content);
    }

    private void showAddDialog() {
        final Dialog dialog = new Dialog(this, R.style.SheetDialogTheme);
        View content = LayoutInflater.from(this).inflate(R.layout.dialog_add, null, false);
        final EditText target = content.findViewById(R.id.editTarget);
        content.findViewById(R.id.btnConnect).setOnClickListener(v -> {
            String text = target.getText().toString().trim();
            if (text.isEmpty()) {
                target.setError("请输入设备 IP");
                target.requestFocus();
                return;
            }
            hideKeyboard(content);
            dialog.dismiss();
            startProbe(text);
            Toast.makeText(MainActivity.this, "正在连接 " + text + "…", Toast.LENGTH_SHORT).show();
        });
        content.findViewById(R.id.btnCancelAdd).setOnClickListener(v -> dialog.dismiss());
        showSheet(dialog, content);
    }

    private void showPeerMenu(final JSONObject peer) {
        final String peerID = peer.optString("id", "");
        final String name = peer.optString("name", "内网通用户");
        final boolean online = peer.optBoolean("online", false);
        final Dialog dialog = new Dialog(this, R.style.SheetDialogTheme);
        View content = LayoutInflater.from(this).inflate(R.layout.dialog_peer_menu, null, false);
        TextView avatar = content.findViewById(R.id.peerMenuAvatar);
        ImageView avatarImage = content.findViewById(R.id.peerMenuAvatarImage);
        TextView menuName = content.findViewById(R.id.peerMenuName);
        TextView menuSub = content.findViewById(R.id.peerMenuSub);
        avatar.setText(Util.initial(name));
        avatar.setBackground(Util.avatarDrawable(name + peerID));
        String avatarPath = peer.optString("avatarPath", "");
        if (!avatarPath.isEmpty() && new File(avatarPath).exists()) {
            avatarImage.setVisibility(View.VISIBLE);
            ImageLoader.load(avatarPath, avatarImage, Util.dp(this, 46));
        } else {
            avatarImage.setVisibility(View.GONE);
        }
        menuName.setText(name);
        String address = Util.hostOnly(peer.optString("address", ""));
        StringBuilder sub = new StringBuilder();
        sub.append(Util.statusLabel(online, peer.optInt("status", 0)));
        String version = peer.optString("version", "");
        if (!version.isEmpty()) {
            sub.append(" · 内网通 ").append(version);
        }
        if (!address.isEmpty()) {
            sub.append(" · ").append(address);
        }
        menuSub.setText(sub.toString());

        content.findViewById(R.id.actionNudge).setOnClickListener(v -> {
            dialog.dismiss();
            startService(new Intent(MainActivity.this, NwtService.class)
                    .setAction(NwtService.ACTION_NUDGE)
                    .putExtra("peerID", peerID));
            Toast.makeText(MainActivity.this, "已发送窗口抖动", Toast.LENGTH_SHORT).show();
        });
        content.findViewById(R.id.actionCopy).setOnClickListener(v -> {
            dialog.dismiss();
            ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboard != null) {
                clipboard.setPrimaryClip(ClipData.newPlainText("IP", address));
            }
            Toast.makeText(MainActivity.this, "已复制 " + address, Toast.LENGTH_SHORT).show();
        });
        content.findViewById(R.id.actionRemove).setOnClickListener(v -> {
            dialog.dismiss();
            new AlertDialog.Builder(MainActivity.this)
                    .setTitle("移除联系人")
                    .setMessage("仅从本机列表移除“" + name + "”，不会删除聊天记录。")
                    .setPositiveButton("移除", (d, which) -> {
                        store.removePeer(peerID);
                        reloadPeers();
                        Toast.makeText(MainActivity.this, "已从列表移除", Toast.LENGTH_SHORT).show();
                    })
                    .setNegativeButton("取消", null)
                    .show();
        });
        content.findViewById(R.id.btnCancelPeer).setOnClickListener(v -> dialog.dismiss());
        showSheet(dialog, content);
    }

    private int dotFor(boolean online, int status) {
        if (!online || status == -1) {
            return R.drawable.dot_offline;
        }
        if (status == 1) {
            return R.drawable.dot_busy;
        }
        if (status == 2 || status == 3) {
            return R.drawable.dot_away;
        }
        return R.drawable.dot_online;
    }

    private void refreshUpdateBanner() {
        UpdateManager.Candidate candidate = UpdateManager.getBestCandidate();
        int localCode = UpdateManager.localVersionCode(this);
        if (candidate != null && candidate.versionCode > localCode) {
            updateBanner.setText("发现新版本 v" + candidate.versionName + " · 点击更新");
            updateBanner.setVisibility(View.VISIBLE);
        } else {
            updateBanner.setVisibility(View.GONE);
        }
    }

    private void onUpdateBannerClicked() {
        UpdateManager.Candidate candidate = UpdateManager.getBestCandidate();
        if (candidate == null || candidate.versionCode <= UpdateManager.localVersionCode(this)) {
            startServiceAction(NwtService.ACTION_CHECK_UPDATE);
            Toast.makeText(this, "正在检查局域网更新…", Toast.LENGTH_SHORT).show();
            return;
        }
        showUpdateDialog(candidate);
    }

    private void showUpdateDialog(final UpdateManager.Candidate candidate) {
        String localName = UpdateManager.localVersionName(this);
        if (localName.isEmpty()) {
            localName = String.valueOf(UpdateManager.localVersionCode(this));
        }
        new AlertDialog.Builder(this)
                .setTitle("发现新版本")
                .setMessage("局域网内发现新版本 v" + candidate.versionName
                        + "\n当前版本 v" + localName
                        + "\n更新来源：" + candidate.host
                        + "\n\n下载完成后会打开系统安装界面。")
                .setPositiveButton("下载并更新", (dialog, which) -> downloadUpdate(candidate))
                .setNegativeButton("稍后", null)
                .show();
    }

    private void downloadUpdate(final UpdateManager.Candidate candidate) {
        final ProgressDialog progress = new ProgressDialog(this);
        progress.setTitle("正在下载更新");
        progress.setMessage("正在连接 " + candidate.host + "…");
        progress.setProgressStyle(ProgressDialog.STYLE_HORIZONTAL);
        progress.setMax(100);
        progress.setCancelable(false);
        progress.show();
        Toast.makeText(this, "正在从局域网下载 v" + candidate.versionName + "…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            try {
                File apk = UpdateManager.downloadApk(this, candidate, (percent, done, total) ->
                        runOnUiThread(() -> {
                            progress.setProgress(percent);
                            progress.setMessage(Util.formatSize(done) + " / " + Util.formatSize(total));
                        }));
                runOnUiThread(() -> {
                    progress.dismiss();
                    Toast.makeText(MainActivity.this, "下载完成，正在打开系统安装器", Toast.LENGTH_SHORT).show();
                    installApk(apk);
                });
            } catch (Throwable t) {
                runOnUiThread(() -> {
                    progress.dismiss();
                    new AlertDialog.Builder(MainActivity.this)
                            .setTitle("更新失败")
                            .setMessage("下载更新失败：" + t.getMessage())
                            .setPositiveButton("关闭", null)
                            .show();
                });
            }
        }, "nwt-update-download").start();
    }

    private void installApk(File apk) {
        if (apk == null || !apk.isFile()) {
            Toast.makeText(this, "更新包不存在", Toast.LENGTH_LONG).show();
            return;
        }
        if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
            UpdateManager.setPendingApk(apk.getAbsolutePath());
            Toast.makeText(this, "请允许本应用安装未知来源应用，返回后会自动继续", Toast.LENGTH_LONG).show();
            try {
                Intent settings = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getPackageName()));
                startActivity(settings);
            } catch (Throwable t) {
                Toast.makeText(this, "无法打开安装权限设置：" + t.getMessage(), Toast.LENGTH_LONG).show();
            }
            return;
        }
        Uri uri = new Uri.Builder()
                .scheme("content")
                .authority(UpdateFileProvider.AUTHORITY)
                .appendPath(apk.getName())
                .build();
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(uri, "application/vnd.android.package-archive");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        intent.setClipData(ClipData.newRawUri("update", uri));
        try {
            startActivity(intent);
        } catch (Throwable t) {
            Toast.makeText(this, "无法打开系统安装器：" + t.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void maybeInstallPendingUpdate() {
        if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
            return;
        }
        String pending = UpdateManager.getPendingApk();
        if (pending == null || pending.isEmpty()) {
            return;
        }
        File apk = new File(pending);
        UpdateManager.clearPendingApk();
        if (apk.isFile()) {
            installApk(apk);
        }
    }

    private static final class DeptNode {
        final String key;
        final String name;
        final int depth;
        final Map<String, DeptNode> children = new LinkedHashMap<>();
        final List<JSONObject> peers = new ArrayList<>();
        int totalCount;
        int onlineCount;

        DeptNode(String key, String name, int depth) {
            this.key = key;
            this.name = name;
            this.depth = depth;
        }
    }

    private static String cleanDepartmentPart(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder builder = new StringBuilder();
        boolean lastSpace = false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 32 || c == 127 || Character.isWhitespace(c)) {
                if (!lastSpace) {
                    builder.append(' ');
                    lastSpace = true;
                }
            } else {
                builder.append(c);
                lastSpace = false;
            }
        }
        String text = builder.toString().trim();
        return "未分组".equals(text) ? "" : text;
    }

    private static List<String> splitDepartmentPath(String raw) {
        List<String> parts = new ArrayList<>();
        if (raw == null) {
            return parts;
        }
        String normalized = raw.replace('\\', '/')
                .replace('／', '/')
                .replace('＞', '>')
                .replace('›', '>');
        for (String piece : normalized.split("[/>]+")) {
            String name = cleanDepartmentPart(piece);
            if (!name.isEmpty()) {
                parts.add(name);
            }
        }
        return parts;
    }

    private static void sortDeptChildren(List<DeptNode> nodes) {
        final Collator collator = Collator.getInstance(Locale.CHINA);
        Collections.sort(nodes, new Comparator<DeptNode>() {
            @Override
            public int compare(DeptNode a, DeptNode b) {
                boolean au = "未分组".equals(a.name);
                boolean bu = "未分组".equals(b.name);
                if (au != bu) {
                    return au ? 1 : -1;
                }
                int byName = collator.compare(a.name, b.name);
                if (byName != 0) {
                    return byName;
                }
                return a.key.compareTo(b.key);
            }
        });
    }

    private static int computeDeptCount(DeptNode node) {
        int count = node.peers.size();
        node.onlineCount = 0;
        for (JSONObject peer : node.peers) {
            if (peer.optBoolean("online", false)) {
                node.onlineCount++;
            }
        }
        for (DeptNode child : node.children.values()) {
            count += computeDeptCount(child);
            node.onlineCount += child.onlineCount;
        }
        node.totalCount = count;
        return count;
    }

    private void buildContactRows() {
        contactRows.clear();
        DeptNode root = new DeptNode("", "", -1);
        for (JSONObject peer : contactItems) {
            if (peer == null) {
                continue;
            }
            String company = cleanDepartmentPart(peer.optString("company", ""));
            List<String> deptParts = splitDepartmentPath(peer.optString("department", ""));
            if (!company.isEmpty() && !deptParts.isEmpty()
                    && company.equalsIgnoreCase(deptParts.get(0))) {
                deptParts.remove(0);
            }
            DeptNode current = root;
            int depth = 0;
            if (!company.isEmpty()) {
                String key = "c:" + company;
                DeptNode node = current.children.get(key);
                if (node == null) {
                    node = new DeptNode(key, company, depth);
                    current.children.put(key, node);
                }
                current = node;
                depth++;
            }
            for (String part : deptParts) {
                String key = current.key + "/d:" + part;
                DeptNode node = current.children.get(key);
                if (node == null) {
                    node = new DeptNode(key, part, depth);
                    current.children.put(key, node);
                }
                current = node;
                depth++;
            }
            if (company.isEmpty() && deptParts.isEmpty()) {
                String key = "u:";
                DeptNode node = current.children.get(key);
                if (node == null) {
                    node = new DeptNode(key, "未分组", 0);
                    current.children.put(key, node);
                }
                current = node;
            }
            current.peers.add(Store.copy(peer));
        }
        computeDeptCount(root);
        List<DeptNode> tops = new ArrayList<>(root.children.values());
        sortDeptChildren(tops);
        for (DeptNode top : tops) {
            flattenDeptNode(top);
        }
    }

    private void flattenDeptNode(DeptNode node) {
        try {
            JSONObject header = new JSONObject();
            header.put("rowType", "department");
            header.put("key", node.key);
            header.put("name", node.name);
            header.put("depth", node.depth);
            header.put("count", node.totalCount);
            header.put("onlineCount", node.onlineCount);
            header.put("collapsed", collapsedDepartments.contains(node.key));
            contactRows.add(header);
        } catch (JSONException ignored) {
        }
        if (collapsedDepartments.contains(node.key)) {
            return;
        }
        List<DeptNode> children = new ArrayList<>(node.children.values());
        sortDeptChildren(children);
        for (DeptNode child : children) {
            flattenDeptNode(child);
        }
        for (JSONObject peer : node.peers) {
            try {
                JSONObject row = Store.copy(peer);
                row.put("rowType", "contact");
                row.put("depth", node.depth + 1);
                contactRows.add(row);
            } catch (JSONException ignored) {
            }
        }
    }

    private void toggleDepartment(String key) {
        if (TextUtils.isEmpty(key)) {
            return;
        }
        if (collapsedDepartments.contains(key)) {
            collapsedDepartments.remove(key);
        } else {
            collapsedDepartments.add(key);
        }
        int anchor = list.getFirstVisiblePosition();
        View anchorView = list.getChildAt(0);
        int anchorTop = anchorView == null ? 0 : anchorView.getTop();
        buildContactRows();
        contactAdapter.notifyDataSetChanged();
        list.setSelectionFromTop(anchor, anchorTop);
    }

    private String conversationPreview(JSONObject item) {
        JSONObject last = item.optJSONObject("lastMessage");
        if (last == null) {
            return "";
        }
        String preview = Util.preview(last);
        if (preview.isEmpty()) {
            preview = last.optString("text", "");
        }
        if (preview.isEmpty()) {
            String kind = last.optString("kind", "text");
            if ("image".equals(kind)) {
                preview = "[图片]";
            } else if ("file".equals(kind)) {
                preview = "[文件]";
            } else {
                preview = "[消息]";
            }
        }
        if ("out".equals(last.optString("direction", ""))) {
            return "我：" + preview;
        }
        if (item.optBoolean("isGroup", false)) {
            String sender = last.optString("senderName", "");
            if (sender.isEmpty()) {
                sender = store.groupMemberName(item.optString("id", ""),
                        last.optString("senderPeerID", ""));
            }
            if (!sender.isEmpty()) {
                return sender + "：" + preview;
            }
        }
        return preview;
    }

    private View bindPeerView(View convertView, final JSONObject peer) {
        boolean isGroup = peer.optBoolean("isGroup", false);
        LinearLayout card = convertView.findViewById(R.id.peerCard);
        TextView avatar = convertView.findViewById(R.id.avatar);
        ImageView avatarImage = convertView.findViewById(R.id.avatarImage);
        View onlineDot = convertView.findViewById(R.id.onlineDot);
        TextView name = convertView.findViewById(R.id.name);
        TextView unreadBadge = convertView.findViewById(R.id.unreadBadge);
        TextView state = convertView.findViewById(R.id.state);
        TextView detail = convertView.findViewById(R.id.detail);
        TextView sign = convertView.findViewById(R.id.sign);

        String id = peer.optString("conversationID", peer.optString("id", ""));
        String peerName = peer.optString("name", isGroup ? "群聊" : "内网通用户");
        if (peerName.trim().isEmpty()) {
            peerName = isGroup ? "群聊" : "内网通用户";
        }
        boolean online = peer.optBoolean("online", false);
        int status = peer.optInt("status", 0);
        int unread = peer.optInt("unread", 0);

        avatar.setText(Util.initial(peerName));
        avatar.setBackground(Util.avatarDrawable(peerName + id));
        bindAvatarImage(avatarImage, peer, 44);
        onlineDot.setVisibility(isGroup ? View.GONE : View.VISIBLE);
        onlineDot.setBackgroundResource(dotFor(online, status));
        name.setText(peerName);
        if (unread > 0) {
            unreadBadge.setVisibility(View.VISIBLE);
            unreadBadge.setText(unread > 99 ? "99+" : String.valueOf(unread));
        } else {
            unreadBadge.setVisibility(View.GONE);
        }
        state.setVisibility(isGroup ? View.GONE : View.VISIBLE);
        state.setText(Util.statusLabel(online, status));
        int stateColor = Util.statusColor(MainActivity.this, online, status);
        state.setTextColor(stateColor);
        state.setBackground(Util.chipDrawable(MainActivity.this, stateColor));

        String detailText;
        if (isGroup) {
            int memberCount = peer.optInt("memberCount", 0);
            detailText = memberCount > 0 ? "群聊 · " + memberCount + " 人" : "内网通原生群消息";
        } else {
            detailText = Util.joinNonEmpty(" · ",
                    peer.optString("department", ""),
                    peer.optString("company", ""),
                    Util.hostOnly(peer.optString("address", "")));
        }
        if (detailText.isEmpty()) {
            String version = peer.optString("version", "");
            detailText = version.isEmpty() ? "内网通设备" : "内网通 " + version;
        }
        detail.setText(detailText);
        String signText = isGroup ? "" : peer.optString("sign", "");
        if (signText.isEmpty()) {
            String group = peer.optString("group", "");
            if (!group.isEmpty() && !"Default".equalsIgnoreCase(group)) {
                signText = group;
            }
        }
        if (signText.isEmpty()) {
            sign.setVisibility(View.GONE);
        } else {
            sign.setVisibility(View.VISIBLE);
            sign.setText(signText);
        }
        card.setOnClickListener(v -> openChat(peer));
        card.setOnLongClickListener(v -> {
            if (isGroup) {
                showGroupInfo(peer);
            } else {
                showPeerMenu(peer);
            }
            return true;
        });
        return convertView;
    }

    private final class PeerAdapter extends BaseAdapter {
        private final List<JSONObject> data;
        private final LayoutInflater inflater = LayoutInflater.from(MainActivity.this);

        PeerAdapter(List<JSONObject> data) {
            this.data = data;
        }

        @Override
        public int getCount() {
            return data.size();
        }

        @Override
        public Object getItem(int position) {
            return data.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            if (convertView == null || convertView.findViewById(R.id.peerCard) == null) {
                convertView = inflater.inflate(R.layout.item_peer, parent, false);
            }
            convertView.setPadding(Util.dp(MainActivity.this, 14), Util.dp(MainActivity.this, 5),
                    Util.dp(MainActivity.this, 14), Util.dp(MainActivity.this, 5));
            return bindPeerView(convertView, data.get(position));
        }
    }

    private final class ContactTreeAdapter extends BaseAdapter {
        private final LayoutInflater inflater = LayoutInflater.from(MainActivity.this);

        @Override
        public int getCount() {
            return contactRows.size();
        }

        @Override
        public Object getItem(int position) {
            return contactRows.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            final JSONObject row = contactRows.get(position);
            if ("department".equals(row.optString("rowType", ""))) {
                if (convertView == null || convertView.findViewById(R.id.deptRow) == null) {
                    convertView = inflater.inflate(R.layout.item_department, parent, false);
                }
                LinearLayout deptRow = convertView.findViewById(R.id.deptRow);
                ImageView arrow = convertView.findViewById(R.id.deptArrow);
                TextView name = convertView.findViewById(R.id.deptName);
                TextView count = convertView.findViewById(R.id.deptCount);
                int depth = Math.max(0, row.optInt("depth", 0));
                deptRow.setPadding(Util.dp(MainActivity.this, 16 + Math.min(depth, 4) * 14),
                        Util.dp(MainActivity.this, 9),
                        Util.dp(MainActivity.this, 18),
                        Util.dp(MainActivity.this, 5));
                boolean collapsed = row.optBoolean("collapsed", false);
                arrow.setRotation(collapsed ? 0f : 90f);
                name.setText(row.optString("name", "未分组"));
                int total = row.optInt("count", 0);
                count.setText(row.optInt("onlineCount", 0) + " / " + total + " 在线");
                deptRow.setOnClickListener(v -> toggleDepartment(row.optString("key", "")));
                return convertView;
            }
            if (convertView == null || convertView.findViewById(R.id.peerCard) == null) {
                convertView = inflater.inflate(R.layout.item_peer, parent, false);
            }
            int depth = Math.max(0, row.optInt("depth", 0));
            convertView.setPadding(Util.dp(MainActivity.this, 16 + Math.min(depth, 4) * 14),
                    Util.dp(MainActivity.this, 3),
                    Util.dp(MainActivity.this, 14),
                    Util.dp(MainActivity.this, 3));
            return bindPeerView(convertView, row);
        }
    }

    private final class ConversationAdapter extends BaseAdapter {
        private final LayoutInflater inflater = LayoutInflater.from(MainActivity.this);

        @Override
        public int getCount() {
            return chatItems.size();
        }

        @Override
        public Object getItem(int position) {
            return chatItems.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            if (convertView == null) {
                convertView = inflater.inflate(R.layout.item_conversation, parent, false);
            }
            final JSONObject item = chatItems.get(position);
            boolean isGroup = item.optBoolean("isGroup", false);
            String conversationID = item.optString("conversationID",
                    isGroup ? "group:" + item.optString("id", "") : item.optString("id", ""));
            String name = item.optString("name", isGroup ? "群聊" : "内网通用户");
            if (name.trim().isEmpty()) {
                name = isGroup ? "群聊" : "内网通用户";
            }
            int unread = item.optInt("unread", 0);

            LinearLayout card = convertView.findViewById(R.id.conversationCard);
            TextView avatar = convertView.findViewById(R.id.conversationAvatar);
            ImageView avatarImage = convertView.findViewById(R.id.conversationAvatarImage);
            View onlineDot = convertView.findViewById(R.id.conversationOnlineDot);
            TextView nameView = convertView.findViewById(R.id.conversationName);
            TextView timeView = convertView.findViewById(R.id.conversationTime);
            TextView previewView = convertView.findViewById(R.id.conversationPreview);
            TextView unreadView = convertView.findViewById(R.id.conversationUnread);

            avatar.setText(Util.initial(name));
            avatar.setBackground(Util.avatarDrawable(name + conversationID));
            bindAvatarImage(avatarImage, item, 48);
            if (isGroup) {
                onlineDot.setVisibility(View.GONE);
            } else {
                onlineDot.setVisibility(View.VISIBLE);
                onlineDot.setBackgroundResource(dotFor(item.optBoolean("online", false),
                        item.optInt("status", 0)));
            }
            nameView.setText(name);
            timeView.setText(Util.formatConversationTime(item.optLong("lastMessageAt", 0)));
            previewView.setText(conversationPreview(item));
            previewView.setTextColor(getColor(unread > 0 ? R.color.text_primary : R.color.text_secondary));
            if (unread > 0) {
                unreadView.setVisibility(View.VISIBLE);
                unreadView.setText(unread > 99 ? "99+" : String.valueOf(unread));
            } else {
                unreadView.setVisibility(View.GONE);
            }

            card.setOnClickListener(v -> openChat(item));
            card.setOnLongClickListener(v -> {
                if (isGroup) {
                    showGroupInfo(item);
                } else {
                    showPeerMenu(item);
                }
                return true;
            });
            return convertView;
        }
    }
}
