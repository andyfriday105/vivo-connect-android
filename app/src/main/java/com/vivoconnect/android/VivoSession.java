package com.vivoconnect.android;

import android.os.Handler;
import android.os.Looper;
import android.view.Surface;

import com.vivoconnect.android.protocol.HandshakeMessages;
import com.vivoconnect.android.protocol.Json;
import com.vivoconnect.android.protocol.MirrorProtocol;
import com.vivoconnect.android.protocol.ProtocolUtil;
import com.vivoconnect.android.protocol.VivoWebSocket;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Orchestrates the 10380 handshake, 5s heartbeat, and 10381 mirror/control channels.
 * All network work runs off the main thread; callbacks are marshalled to the UI thread.
 */
public final class VivoSession {
    public interface Ui {
        void log(String line);
        void state(String text);
        void onConnected(String deviceName, int width, int height);
        void onDisconnected(String reason, boolean error);
    }

    private final Ui ui;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final String pcDeviceId;
    private final String localIp;
    private final String connectToken;

    private volatile boolean active;
    private VivoWebSocket heartbeatWs;
    private VivoWebSocket videoWs;
    private VivoWebSocket controlWs;
    private MirrorDecoder decoder;
    private ScheduledExecutorService heartbeatExecutor;
    private Thread connectThread;

    private volatile int sessionId = 0;
    private volatile int deviceWidth = 1260;
    private volatile int deviceHeight = 2800;
    private volatile int frameWidth = 720;
    private volatile int frameHeight = 1280;
    private volatile String orientationMode = MirrorProtocol.ORI_DEFAULT;
    private volatile boolean privacyEnabled = false;

    public VivoSession(String pcDeviceId, Ui ui) {
        this.ui = ui;
        this.pcDeviceId = pcDeviceId;
        this.localIp = ProtocolUtil.firstLocalIp();
        this.connectToken = ProtocolUtil.generateConnectToken(localIp);
    }

    public boolean isActive() { return active; }
    public int getSessionId() { return sessionId; }
    public int getDeviceWidth() { return deviceWidth; }
    public int getDeviceHeight() { return deviceHeight; }
    public int getFrameWidth() { return frameWidth; }
    public int getFrameHeight() { return frameHeight; }
    public String getOrientationMode() { return orientationMode; }
    public boolean isPrivacyEnabled() { return privacyEnabled; }

    public void connect(String ip, Surface surface) {
        disconnect();
        String clean = ProtocolUtil.cleanIp(ip);
        if (!ProtocolUtil.isValidIpv4(clean)) {
            ui.log("错误：IP 格式不正确，请输入 IPv4 地址（例如 192.168.1.23）");
            ui.onDisconnected("IP 格式不正确", true);
            return;
        }
        active = true;
        log("开始连接 " + clean + ":10380（本机 " + localIp + "，connectToken=SHA256(pcIp[0]+4位随机)）");
        ui.state("连接中：" + clean);
        connectThread = new Thread(() -> runConnect(clean, surface), "vivo-session-connect");
        connectThread.setDaemon(true);
        connectThread.start();
    }

    private void runConnect(String ip, Surface surface) {
        try {
            String scheme = handshake(ip);
            if (!active) return;
            connectHeartbeat(ip, scheme);
            if (!active) return;
            connectMirror(ip, surface);
            if (!active) return;
            main.post(() -> {
                ui.state("已连接：" + ip);
                ui.onConnected("vivo 设备", deviceWidth, deviceHeight);
            });
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log("连接失败：" + msg);
            if (active) {
                disconnectInternal(false);
                main.post(() -> {
                    ui.state("连接失败");
                    ui.onDisconnected(msg, true);
                });
            }
        }
    }

    /** Steps 1-3 of the 10380 handshake: /version -> /base-info. */
    private String handshake(String ip) throws IOException {
        Map<String, String> headers = HandshakeMessages.commonHeaders(connectToken);
        String versionBody = HandshakeMessages.buildVersionBody(
            pcDeviceId, pcDeviceId.substring(0, Math.min(8, pcDeviceId.length())),
            connectToken, "android", "14", System.currentTimeMillis());

        HttpResult version = postWithFallback(ip, "/version", headers, versionBody);
        log("POST /version (" + version.scheme + ") HTTP " + version.status + ": " + truncate(version.body, 240));
        Map<String, Object> vJson = HandshakeMessages.parseResponse(version.body);
        if (version.status != 200) throw new IOException("/version HTTP 状态异常: " + version.status);
        String code = HandshakeMessages.responseCode(vJson);
        if (!"0000".equals(code)) {
            throw new IOException(ProtocolUtil.explainBusinessCode(code, "/version 返回: " + truncate(version.body, 160)));
        }

        String baseBody = HandshakeMessages.buildBaseInfoBody(
            "vivo-connect-android", pcDeviceId, pcDeviceId, "", connectToken, 2);
        HttpResult base = post(ip, version.scheme, "/base-info", headers, baseBody, 3000, 4500);
        log("POST /base-info (" + base.scheme + ") HTTP " + base.status + ": " + truncate(base.body, 300));
        if (base.status != 200) throw new IOException("/base-info HTTP 状态异常: " + base.status);
        Map<String, Object> bJson = HandshakeMessages.parseResponse(base.body);
        String bCode = HandshakeMessages.responseCode(bJson);
        if (!"0000".equals(bCode)) {
            throw new IOException(ProtocolUtil.explainBusinessCode(bCode, "/base-info 返回: " + truncate(base.body, 160)));
        }
        Map<String, Object> data = HandshakeMessages.responseData(bJson);
        if (data != null) {
            String name = Json.str(data, "mobileDeviceName");
            int w = Json.num(data, "widthPixels", 0);
            int h = Json.num(data, "heightPixels", 0);
            if (w > 0 && h > 0) {
                deviceWidth = w;
                deviceHeight = h;
            }
            log("设备信息: " + (name == null ? "vivo 设备" : name)
                + (w > 0 ? " (" + w + "x" + h + ")" : "")
                + (data.containsKey("product") ? " product=" + data.get("product") : ""));
        }
        return version.scheme;
    }

    private HttpResult postWithFallback(String ip, String path, Map<String, String> headers, String body) throws IOException {
        IOException first = null;
        for (String scheme : schemesFor(ip, "https", "http")) {
            try {
                return post(ip, scheme, path, headers, body, 2500, 4000);
            } catch (IOException e) {
                if (first == null) first = e;
                log(scheme.toUpperCase() + " " + path + " 失败: " + e.getMessage() + "，尝试备用协议");
            }
        }
        throw new IOException("无法连接 " + ip + ":10380（" + first.getMessage()
            + "）。请确认：同一 Wi-Fi、手机已解锁、vivo 办公套件/互传已开启、IP 正确并在手机上点击允许授权。");
    }

    private static HttpResult post(String ip, String scheme, String path, Map<String, String> headers,
                                   String body, int connectTimeout, int readTimeout) throws IOException {
        URL url = new URL(scheme + "://" + ip + ":10380" + path);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        if (conn instanceof javax.net.ssl.HttpsURLConnection) {
            javax.net.ssl.HttpsURLConnection https = (javax.net.ssl.HttpsURLConnection) conn;
            https.setSSLSocketFactory(TrustAllSsl.socketFactory());
            https.setHostnameVerifier(TrustAllSsl.hostnameVerifier());
        }
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(connectTimeout);
        conn.setReadTimeout(readTimeout);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        for (Map.Entry<String, String> e : headers.entrySet()) conn.setRequestProperty(e.getKey(), e.getValue());
        try {
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }
            int status = conn.getResponseCode();
            InputStream is = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String resp = is == null ? "" : readAll(is);
            return new HttpResult(scheme, status, resp);
        } finally {
            conn.disconnect();
        }
    }

    private static final class HttpResult {
        final String scheme;
        final int status;
        final String body;
        HttpResult(String scheme, int status, String body) {
            this.scheme = scheme;
            this.status = status;
            this.body = body;
        }
    }

    private void connectHeartbeat(String ip, String preferredScheme) throws IOException {
        String wsScheme = "https".equals(preferredScheme) ? "wss" : "ws";
        IOException first = null;
        for (String scheme : schemesFor(ip, wsScheme, wsScheme.equals("wss") ? "ws" : "wss")) {
            try {
                VivoWebSocket ws = openWs(scheme + "://" + ip + ":10380/ws/heart-beat",
                    Arrays.asList(HandshakeMessages.WS_SUBPROTOCOL, connectToken), null);
                heartbeatWs = ws;
                log("/ws/heart-beat 已连接 (" + scheme + ")，协商子协议: "
                    + (ws.getNegotiatedProtocol().isEmpty() ? "(无)" : ws.getNegotiatedProtocol()));
                startHeartbeat();
                return;
            } catch (IOException e) {
                if (first == null) first = e;
                log("/ws/heart-beat " + scheme + " 失败: " + e.getMessage());
            }
        }
        throw new IOException("/ws/heart-beat 握手失败: " + first.getMessage());
    }

    private void startHeartbeat() {
        if (heartbeatExecutor != null) heartbeatExecutor.shutdownNow();
        heartbeatExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "vivo-heartbeat");
            t.setDaemon(true);
            return t;
        });
        heartbeatExecutor.scheduleAtFixedRate(() -> {
            VivoWebSocket ws = heartbeatWs;
            if (!active || ws == null || !ws.isOpen()) return;
            try {
                ws.sendText(HandshakeMessages.heartbeatJson());
            } catch (IOException e) {
                log("心跳发送失败: " + e.getMessage());
            }
        }, 0, 5, TimeUnit.SECONDS);
    }

    private void connectMirror(String ip, Surface surface) throws IOException {
        decoder = new MirrorDecoder(surface, new MirrorDecoder.Callback() {
            @Override public void onLog(String line) { log(line); }
            @Override public void onResolution(int w, int h) {
                frameWidth = w;
                frameHeight = h;
                main.post(() -> ui.state("投屏中 " + w + "x" + h));
            }
            @Override public void onNeedKeyFrame() {
                sendControl(MirrorProtocol.buildRequestKeyframe());
                log("等待关键帧，已发送关键帧请求（若设备支持）");
            }
        });
        decoder.setVideoSize(deviceWidth > 0 ? Math.min(deviceWidth, 1920) : 720,
                             deviceHeight > 0 ? Math.min(deviceHeight, 2560) : 1280);
        decoder.start();

        String primary = "127.0.0.1".equals(ip) ? "ws" : "wss";
        String mirrorScheme = null;
        IOException first = null;
        for (String s : schemesFor(ip, primary, primary.equals("wss") ? "ws" : "wss")) {
            try {
                VivoWebSocket ws = openWs(s + "://" + ip + ":10381/mirror/screen",
                    Collections.singletonList(HandshakeMessages.WS_SUBPROTOCOL),
                    Collections.singletonMap("token", connectToken));
                videoWs = ws;
                mirrorScheme = s;
                ws.sendText(MirrorProtocol.buildScreenStart(2, 2336, 60, privacyEnabled, "41"));
                log("/mirror/screen 已连接 (" + s + ")，已发送 SCREEN_START");
                break;
            } catch (IOException e) {
                if (first == null) first = e;
                log("/mirror/screen " + s + " 失败: " + e.getMessage());
            }
        }
        if (videoWs == null) {
            throw new IOException("无法连接 " + ip + ":10381/mirror/screen（" + first.getMessage()
                + "）。vivo 平板通常无 10381 服务；请确保手机端投屏服务已唤醒且已授权。");
        }

        try {
            controlWs = openWs((mirrorScheme == null ? "wss" : mirrorScheme) + "://" + ip + ":10381/mirror/control",
                Collections.singletonList(HandshakeMessages.WS_SUBPROTOCOL),
                Collections.singletonMap("token", connectToken));
            log("/mirror/control 已连接");
        } catch (IOException e) {
            log("控制信道 /mirror/control 建立失败（仅视频模式）: " + e.getMessage());
            controlWs = null;
        }
    }

    private VivoWebSocket openWs(String url, java.util.List<String> protocols,
                                 Map<String, String> headers) throws IOException {
        Map<String, String> h = headers == null ? new LinkedHashMap<>() : new LinkedHashMap<>(headers);
        VivoWebSocket ws = new VivoWebSocket(url, protocols, h, true, 3500, new VivoWebSocket.Listener() {
            @Override public void onOpen(String negotiated) {}
            @Override public void onText(String text) {
                if (text == null) return;
                if (text.startsWith("DEVICE_INFO:")) {
                    Map<String, Object> info = MirrorProtocol.parseDeviceInfo(text);
                    int w = Json.num(info, "video_width", 0);
                    int h2 = Json.num(info, "video_height", 0);
                    int sid = Json.num(info, "sessionId", 0);
                    if (sid > 0) sessionId = sid;
                    if (w > 0 && h2 > 0) {
                        frameWidth = w;
                        frameHeight = h2;
                        if (decoder != null) decoder.setVideoSize(w, h2);
                    }
                    log("投屏设备信息: " + truncate(text, 220));
                } else if (text.startsWith("PHONE_SCREENSHOT_NOTIFY:") || text.startsWith("BG_CAST:")) {
                    log("设备通知: " + truncate(text, 180));
                } else {
                    log("通道文本: " + truncate(text, 180));
                }
            }
            @Override public void onBinary(byte[] data) {
                if (decoder != null) decoder.offer(data);
            }
            @Override public void onClosed(String reason) {
                log("WebSocket 关闭: " + reason);
            }
        });
        ws.connect();
        return ws;
    }

    public void sendControl(String line) {
        VivoWebSocket ws = controlWs;
        if (ws == null || !ws.isOpen()) {
            log("控制通道未就绪，无法发送控制指令");
            return;
        }
        try {
            ws.sendText(line);
        } catch (IOException e) {
            log("控制指令发送失败: " + e.getMessage());
        }
    }

    public void tapKey(int keycode) {
        sendControl(MirrorProtocol.buildKeycodeEvent(0, keycode, 0, sessionId));
        sendControl(MirrorProtocol.buildKeycodeEvent(1, keycode, 0, sessionId));
        log("发送按键 keycode=" + keycode);
    }

    public void sendTouch(int action, double relX, double relY) {
        sendControl(MirrorProtocol.buildTouchAction(action, relX, relY,
            frameWidth, frameHeight, deviceWidth, deviceHeight, orientationMode, sessionId));
    }

    public void togglePrivacy() {
        privacyEnabled = !privacyEnabled;
        sendControl(MirrorProtocol.buildPcMirrorConfig(privacyEnabled, sessionId));
        log("切换投屏隐私保护: " + (privacyEnabled ? "开" : "关") + "（需 OriginOS :10381 支持）");
    }

    public void disconnect() {
        disconnectInternal(true);
    }

    private void disconnectInternal(boolean notifyUi) {
        active = false;
        if (heartbeatExecutor != null) {
            heartbeatExecutor.shutdownNow();
            heartbeatExecutor = null;
        }
        closeWs(controlWs); controlWs = null;
        closeWs(videoWs); videoWs = null;
        closeWs(heartbeatWs); heartbeatWs = null;
        if (decoder != null) {
            decoder.stop();
            decoder = null;
        }
        if (notifyUi) {
            main.post(() -> {
                ui.state("未连接");
                ui.onDisconnected("已断开", false);
            });
        }
    }

    private static void closeWs(VivoWebSocket ws) {
        if (ws != null) ws.close();
    }

    private static java.util.List<String> schemesFor(String ip, String primary, String alternate) {
        return "127.0.0.1".equals(ip) ? Arrays.asList(alternate, primary) : Arrays.asList(primary, alternate);
    }

    private void log(String line) {
        String msg = "[" + java.time.LocalTime.now().withNano(0) + "] " + line;
        main.post(() -> ui.log(msg));
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private static String readAll(InputStream is) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = is.read(buf)) != -1) out.write(buf, 0, n);
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
}
