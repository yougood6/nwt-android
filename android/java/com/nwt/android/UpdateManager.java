package com.nwt.android;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.text.TextUtils;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collection;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

final class UpdateManager {
    private static final String TAG = "NwtUpdate";
    static final String APP_ID = "com.nwt.android";
    static final int HTTP_PORT = 59888;
    static final int DISCOVERY_PORT = 59887;
    static final String MANIFEST_PATH = "/android-update.json";
    static final String APK_PATH = "/NwtAndroid.apk";
    private static final long PROBE_INTERVAL_MS = 30_000L;

    static final class Candidate {
        final int versionCode;
        final String versionName;
        final String host;
        final int port;
        final long apkSize;
        final String apkSha256;
        final String apkPath;

        Candidate(int versionCode, String versionName, String host, int port,
                  long apkSize, String apkSha256, String apkPath) {
            this.versionCode = versionCode;
            this.versionName = TextUtils.isEmpty(versionName) ? String.valueOf(versionCode) : versionName;
            this.host = host;
            this.port = port;
            this.apkSize = apkSize;
            this.apkSha256 = apkSha256 == null ? "" : apkSha256;
            this.apkPath = TextUtils.isEmpty(apkPath) ? APK_PATH : apkPath;
        }
    }

    interface Listener {
        void onUpdateAvailable(Candidate candidate);
    }

    interface ProgressListener {
        void onProgress(int percent, long done, long total);
    }

    private static final Object LOCK = new Object();
    private static Context appContext;
    private static Listener listener;
    private static Candidate bestCandidate;
    private static volatile boolean running;
    private static volatile int boundHttpPort = HTTP_PORT;
    private static ServerSocket httpServer;
    private static DatagramSocket udpSocket;
    private static DatagramSocket advertiseSocket;
    private static Thread acceptThread;
    private static Thread udpThread;
    private static Thread advertiseThread;
    private static ExecutorService probePool;
    private static final Map<String, Long> lastProbed = new ConcurrentHashMap<>();
    private static String cachedSha;
    private static String cachedShaKey = "";
    private static String pendingApkPath;

    private UpdateManager() {
    }

    static void start(Context context, Listener updateListener) {
        synchronized (LOCK) {
            if (running) {
                listener = updateListener;
                return;
            }
            appContext = context.getApplicationContext();
            listener = updateListener;
            running = true;
            bestCandidate = null;
            lastProbed.clear();
            probePool = Executors.newFixedThreadPool(4, new ThreadFactory() {
                @Override
                public Thread newThread(Runnable runnable) {
                    Thread thread = new Thread(runnable, "nwt-update-probe");
                    thread.setDaemon(true);
                    return thread;
                }
            });
            startHttpServer();
            startUdpDiscovery();
            startAdvertiser();
        }
    }

    static void stop() {
        ServerSocket server;
        DatagramSocket udp;
        DatagramSocket advertiser;
        ExecutorService pool;
        synchronized (LOCK) {
            running = false;
            server = httpServer;
            udp = udpSocket;
            advertiser = advertiseSocket;
            pool = probePool;
            httpServer = null;
            udpSocket = null;
            advertiseSocket = null;
            probePool = null;
            acceptThread = null;
            udpThread = null;
            advertiseThread = null;
            listener = null;
            bestCandidate = null;
            lastProbed.clear();
        }
        closeQuietly(server);
        if (udp != null) {
            udp.close();
        }
        if (advertiser != null) {
            advertiser.close();
        }
        if (pool != null) {
            pool.shutdownNow();
        }
    }

    static Candidate getBestCandidate() {
        synchronized (LOCK) {
            return bestCandidate;
        }
    }

    static int localVersionCode(Context context) {
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            if (Build.VERSION.SDK_INT >= 28) {
                return (int) info.getLongVersionCode();
            }
            //noinspection deprecation
            return info.versionCode;
        } catch (Throwable t) {
            return 0;
        }
    }

    static String localVersionName(Context context) {
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            return info.versionName == null ? "" : info.versionName;
        } catch (Throwable t) {
            return "";
        }
    }

    static void setPendingApk(String path) {
        synchronized (LOCK) {
            pendingApkPath = path;
        }
    }

    static String getPendingApk() {
        synchronized (LOCK) {
            return pendingApkPath;
        }
    }

    static void clearPendingApk() {
        synchronized (LOCK) {
            pendingApkPath = null;
        }
    }

    static void checkHosts(Collection<String> hosts, boolean force) {
        if (hosts == null || hosts.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        for (String raw : hosts) {
            final String host = raw == null ? "" : raw.trim();
            if (host.isEmpty() || "127.0.0.1".equals(host)) {
                continue;
            }
            Long last = lastProbed.get(host);
            if (!force && last != null && now - last < PROBE_INTERVAL_MS) {
                continue;
            }
            lastProbed.put(host, now);
            ExecutorService pool;
            synchronized (LOCK) {
                pool = probePool;
            }
            if (pool != null && !pool.isShutdown()) {
                pool.execute(() -> probeHost(host, HTTP_PORT));
            }
        }
    }

    private static void startHttpServer() {
        try {
            ServerSocket server = new ServerSocket();
            server.setReuseAddress(true);
            try {
                server.bind(new InetSocketAddress(HTTP_PORT));
                boundHttpPort = HTTP_PORT;
            } catch (IOException fixedPortError) {
                if (!server.isClosed()) {
                    server.close();
                }
                server = new ServerSocket();
                server.setReuseAddress(true);
                server.bind(new InetSocketAddress(0));
                boundHttpPort = server.getLocalPort();
            }
            httpServer = server;
        } catch (Throwable t) {
            Log.w(TAG, "http server", t);
            return;
        }
        acceptThread = new Thread(() -> {
            while (running) {
                try {
                    final Socket client = httpServer.accept();
                    ExecutorService pool;
                    synchronized (LOCK) {
                        pool = probePool;
                    }
                    if (pool != null && !pool.isShutdown()) {
                        pool.execute(() -> serveHttpClient(client));
                    } else {
                        closeQuietly(client);
                    }
                } catch (Throwable t) {
                    if (running) {
                        Log.w(TAG, "http accept", t);
                    }
                }
            }
        }, "nwt-update-http");
        acceptThread.setDaemon(true);
        acceptThread.start();
        Log.i(TAG, "LAN update HTTP server on port " + boundHttpPort);
    }

    private static void startUdpDiscovery() {
        try {
            udpSocket = new DatagramSocket(null);
            udpSocket.setReuseAddress(true);
            udpSocket.setBroadcast(true);
            udpSocket.bind(new InetSocketAddress(DISCOVERY_PORT));
        } catch (Throwable t) {
            Log.w(TAG, "udp discovery", t);
            return;
        }
        udpThread = new Thread(() -> {
            byte[] buffer = new byte[2048];
            while (running) {
                try {
                    DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                    udpSocket.receive(packet);
                    String text = new String(packet.getData(), packet.getOffset(), packet.getLength(),
                            StandardCharsets.UTF_8);
                    JSONObject json = new JSONObject(text);
                    if (!APP_ID.equals(json.optString("app", ""))) {
                        continue;
                    }
                    int code = json.optInt("versionCode", 0);
                    if (code <= localVersionCode(appContext)) {
                        continue;
                    }
                    String host = packet.getAddress().getHostAddress();
                    int port = json.optInt("httpPort", HTTP_PORT);
                    String name = json.optString("versionName", String.valueOf(code));
                    considerCandidate(new Candidate(code, name, host, port, 0, "", APK_PATH));
                    ExecutorService pool;
                    synchronized (LOCK) {
                        pool = probePool;
                    }
                    if (pool != null && !pool.isShutdown()) {
                        pool.execute(() -> probeHost(host, port));
                    }
                } catch (Throwable t) {
                    if (running) {
                        Log.w(TAG, "udp receive", t);
                    }
                }
            }
        }, "nwt-update-udp");
        udpThread.setDaemon(true);
        udpThread.start();
    }

    private static void startAdvertiser() {
        try {
            advertiseSocket = new DatagramSocket();
            advertiseSocket.setBroadcast(true);
        } catch (Throwable t) {
            Log.w(TAG, "advertise socket", t);
            return;
        }
        advertiseThread = new Thread(() -> {
            while (running) {
                try {
                    JSONObject json = new JSONObject();
                    json.put("app", APP_ID);
                    json.put("versionCode", localVersionCode(appContext));
                    json.put("versionName", localVersionName(appContext));
                    json.put("httpPort", boundHttpPort);
                    byte[] payload = json.toString().getBytes(StandardCharsets.UTF_8);
                    InetAddress broadcast = InetAddress.getByName("255.255.255.255");
                    advertiseSocket.send(new DatagramPacket(payload, payload.length, broadcast, DISCOVERY_PORT));
                } catch (Throwable t) {
                    if (running) {
                        Log.w(TAG, "udp advertise", t);
                    }
                }
                try {
                    Thread.sleep(8000L);
                } catch (InterruptedException e) {
                    break;
                }
            }
        }, "nwt-update-advertise");
        advertiseThread.setDaemon(true);
        advertiseThread.start();
    }

    private static void probeHost(String host, int port) {
        Candidate candidate = fetchManifest(host, port);
        if (candidate != null) {
            considerCandidate(candidate);
        }
    }

    private static Candidate fetchManifest(String host, int port) {
        HttpURLConnection connection = null;
        try {
            URL url = new URL("http://" + host + ":" + port + MANIFEST_PATH);
            connection = (HttpURLConnection) url.openConnection();
            connection.setConnectTimeout(1500);
            connection.setReadTimeout(2500);
            connection.setUseCaches(false);
            connection.setRequestProperty("Connection", "close");
            if (connection.getResponseCode() != 200) {
                return null;
            }
            try (InputStream in = connection.getInputStream();
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[4096];
                int read;
                int total = 0;
                while ((read = in.read(buffer)) > 0) {
                    total += read;
                    if (total > 64 * 1024) {
                        return null;
                    }
                    out.write(buffer, 0, read);
                }
                JSONObject json = new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
                if (!APP_ID.equals(json.optString("app", ""))) {
                    return null;
                }
                int local = localVersionCode(appContext);
                int code = json.optInt("versionCode", 0);
                if (appContext == null || code <= local) {
                    return null;
                }
                return new Candidate(code, json.optString("versionName", String.valueOf(code)),
                        host, port, json.optLong("apkSize", 0),
                        json.optString("apkSha256", ""), json.optString("apkPath", APK_PATH));
            }
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static void considerCandidate(Candidate candidate) {
        if (candidate == null || appContext == null
                || candidate.versionCode <= localVersionCode(appContext)) {
            return;
        }
        Candidate notify = null;
        synchronized (LOCK) {
            Candidate current = bestCandidate;
            boolean better = current == null
                    || candidate.versionCode > current.versionCode
                    || candidate.versionCode == current.versionCode
                    && current.apkSha256.isEmpty() && !candidate.apkSha256.isEmpty();
            if (better) {
                bestCandidate = candidate;
                notify = candidate;
            }
        }
        if (notify != null) {
            Listener currentListener = listener;
            if (currentListener != null) {
                currentListener.onUpdateAvailable(notify);
            }
        }
    }

    private static void serveHttpClient(Socket socket) {
        try (Socket client = socket) {
            client.setSoTimeout(5000);
            BufferedInputStream in = new BufferedInputStream(client.getInputStream());
            ByteArrayOutputStream header = new ByteArrayOutputStream();
            int matched = 0;
            int value;
            while (header.size() < 8192 && (value = in.read()) >= 0) {
                header.write(value);
                if ((matched == 0 || matched == 2) && value == '\r'
                        || (matched == 1 || matched == 3) && value == '\n') {
                    matched++;
                    if (matched == 4) {
                        break;
                    }
                } else {
                    matched = value == '\r' ? 1 : 0;
                }
            }
            String request = new String(header.toByteArray(), StandardCharsets.ISO_8859_1);
            String firstLine = request.split("\r\n", 2)[0];
            String[] pieces = firstLine.split(" ");
            if (pieces.length < 2) {
                return;
            }
            String method = pieces[0];
            String path = pieces[1];
            int query = path.indexOf('?');
            if (query >= 0) {
                path = path.substring(0, query);
            }
            OutputStream out = new BufferedOutputStream(client.getOutputStream());
            if (MANIFEST_PATH.equals(path) || "/".equals(path)) {
                byte[] body = buildLocalManifest().toString().getBytes(StandardCharsets.UTF_8);
                writeHeaders(out, "200 OK", "application/json; charset=utf-8", body.length);
                if (!"HEAD".equals(method)) {
                    out.write(body);
                }
                out.flush();
                return;
            }
            if (APK_PATH.equals(path) || "/app.apk".equals(path)) {
                File apk = new File(appContext.getApplicationInfo().sourceDir);
                if (!apk.isFile()) {
                    writeHeaders(out, "404 Not Found", "text/plain", 0);
                    out.flush();
                    return;
                }
                writeHeaders(out, "200 OK", "application/vnd.android.package-archive", apk.length());
                if (!"HEAD".equals(method)) {
                    try (InputStream apkIn = new FileInputStream(apk)) {
                        byte[] buffer = new byte[64 * 1024];
                        int read;
                        while ((read = apkIn.read(buffer)) > 0) {
                            out.write(buffer, 0, read);
                        }
                    }
                }
                out.flush();
                return;
            }
            byte[] notFound = "not found".getBytes(StandardCharsets.UTF_8);
            writeHeaders(out, "404 Not Found", "text/plain; charset=utf-8", notFound.length);
            if (!"HEAD".equals(method)) {
                out.write(notFound);
            }
            out.flush();
        } catch (Throwable t) {
            Log.w(TAG, "http client", t);
        }
    }

    private static void writeHeaders(OutputStream out, String status, String type, long length)
            throws IOException {
        String headers = "HTTP/1.1 " + status + "\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(headers.getBytes(StandardCharsets.ISO_8859_1));
    }

    private static JSONObject buildLocalManifest() throws Exception {
        File apk = new File(appContext.getApplicationInfo().sourceDir);
        JSONObject json = new JSONObject();
        int code = localVersionCode(appContext);
        json.put("app", APP_ID);
        json.put("versionCode", code);
        json.put("versionName", localVersionName(appContext));
        json.put("apkName", "NwtAndroid-" + localVersionName(appContext) + ".apk");
        json.put("apkSize", apk.length());
        json.put("apkSha256", localApkSha256(apk, code));
        json.put("apkPath", APK_PATH);
        json.put("httpPort", boundHttpPort);
        return json;
    }

    private static String localApkSha256(File apk, int versionCode) throws Exception {
        String key = apk.getAbsolutePath() + "|" + apk.length() + "|" + apk.lastModified() + "|" + versionCode;
        synchronized (LOCK) {
            if (key.equals(cachedShaKey) && cachedSha != null) {
                return cachedSha;
            }
        }
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(apk)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) {
                digest.update(buffer, 0, read);
            }
        }
        String value = hex(digest.digest());
        synchronized (LOCK) {
            cachedShaKey = key;
            cachedSha = value;
        }
        return value;
    }

    static File downloadApk(Context context, Candidate candidate, ProgressListener progress)
            throws IOException {
        Candidate source = candidate;
        if (source == null || source.versionCode <= localVersionCode(context)) {
            throw new IOException("没有可用更新");
        }
        if (source.apkSha256.isEmpty() || source.apkSize <= 0) {
            Candidate full = fetchManifest(source.host, source.port);
            if (full != null && full.versionCode == source.versionCode) {
                source = full;
            }
        }
        HttpURLConnection connection = null;
        File temp = null;
        File dest = null;
        try {
            URL url = new URL("http://" + source.host + ":" + source.port + source.apkPath);
            connection = (HttpURLConnection) url.openConnection();
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(30000);
            connection.setUseCaches(false);
            connection.setRequestProperty("Connection", "close");
            if (connection.getResponseCode() != 200) {
                throw new IOException("更新服务器返回 " + connection.getResponseCode());
            }
            File dir = new File(context.getFilesDir(), "updates");
            if (!dir.exists() && !dir.mkdirs()) {
                throw new IOException("无法创建更新目录");
            }
            dest = new File(dir, "NwtAndroid-" + source.versionCode + ".apk");
            temp = new File(dir, dest.getName() + ".part");
            if (temp.exists() && !temp.delete()) {
                throw new IOException("无法清理旧下载文件");
            }
            long total = connection.getContentLengthLong();
            if (total <= 0) {
                total = source.apkSize;
            }
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long done = 0;
            long lastNotify = 0;
            try (InputStream in = connection.getInputStream();
                 FileOutputStream out = new FileOutputStream(temp)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) > 0) {
                    out.write(buffer, 0, read);
                    digest.update(buffer, 0, read);
                    done += read;
                    long now = System.currentTimeMillis();
                    if (progress != null && (now - lastNotify >= 200 || done == total)) {
                        lastNotify = now;
                        int percent = total > 0 ? (int) Math.min(100, done * 100 / total) : 0;
                        progress.onProgress(percent, done, total);
                    }
                }
            }
            if (source.apkSize > 0 && done != source.apkSize) {
                throw new IOException("更新包大小不正确：" + done + "/" + source.apkSize);
            }
            String actualSha = hex(digest.digest());
            if (!source.apkSha256.isEmpty() && !source.apkSha256.equalsIgnoreCase(actualSha)) {
                throw new IOException("更新包校验失败");
            }
            if (dest.exists() && !dest.delete()) {
                throw new IOException("无法覆盖已下载更新");
            }
            if (!temp.renameTo(dest)) {
                throw new IOException("无法保存更新包");
            }
            temp = null;
            return dest;
        } catch (Exception e) {
            if (e instanceof IOException) {
                throw (IOException) e;
            }
            throw new IOException("下载更新失败：" + e.getMessage(), e);
        } finally {
            if (temp != null && temp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                temp.delete();
            }
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static String hex(byte[] data) {
        StringBuilder builder = new StringBuilder(data.length * 2);
        for (byte value : data) {
            builder.append(String.format(Locale.US, "%02x", value & 0xff));
        }
        return builder.toString();
    }

    private static void closeQuietly(ServerSocket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void closeQuietly(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
