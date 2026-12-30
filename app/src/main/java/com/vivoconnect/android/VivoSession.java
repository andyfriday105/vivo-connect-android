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
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Orchestrates the 10380 handshake, 5s heartbeat, and 10381 mirror/control channels.
 * All network work runs off the main thread; callbacks are marshalled to the UI thread.
 * Port 10380 is normally asleep on real phones, so every connect starts with a wake-up probe.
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
    private final String pcOsType;
    private final String pcOsVersion;

    private volatile String localIp = "127.0.0.1";
    private volatile String connectToken = "";
    private volatile Surface surfaceRef;
    private volatile boolean active;
    private VivoWebSocket heartbeatWs;
    private VivoWebSocket videoWs;
    private VivoWebSocket controlWs;
    private MirrorDecoder decoder;
    private ScheduledExecutorService heartbeatExecutor;
    private final java.util.concurrent.ExecutorService controlExecutor =
        Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "vivo-control");
            t.setDaemon(true);
            return t;
        });
    private Thread connectThread;

    private volatile int sessionId = 0;
    private volatile java.util.concurrent.CountDownLatch authLatch = new java.util.concurrent.CountDownLatch(1);
    private volatile Boolean authGranted;
    private volatile int deviceWidth = 1260;
    private volatile int deviceHeight = 2800;
    private volatile int frameWidth = 720;
    private volatile int frameHeight = 1280;
    private volatile String orientationMode = MirrorProtocol.ORI_DEFAULT;
    private volatile boolean privacyEnabled = false;

    public VivoSession(String pcDeviceId, Ui ui) {
        this.ui = ui;
        this.pcDeviceId = pcDeviceId;
        // Replicate the desktop Node peer: win32 platform plus a Windows release string.
        this.pcOsType = HandshakeMessages.PC_OS_TYPE;
        this.pcOsVersion = HandshakeMessages.PC_OS_VERSION_DESKTOP;
    }

    public boolean isActive() { return active; }
    public int getSessionId() { return sessionId; }
    public int getDeviceWidth() { return deviceWidth; }
    public int getDeviceHeight() { return deviceHeight; }
    public int getFrameWidth() { return frameWidth; }
    public int getFrameHeight() { return frameHeight; }
    public String getOrientationMode() { return orientationMode; }
    public boolean isPrivacyEnabled() { return privacyEnabled; }
    public String getPcDeviceId() { return pcDeviceId; }

    /** Called on SurfaceHolder callbacks (including rotation / full-screen enter/exit). */
    public void updateSurface(Surface surface) {
        if (surface == null || !surface.isValid()) return;
        surfaceRef = surface;
        MirrorDecoder d = decoder;
        if (d != null && surface != null) {
            d.replaceSurface(surface);
            sendControl(MirrorProtocol.buildRequestKeyframe());
            log("Surface 已重建/替换，解码器重新配置并请求关键帧");
        }
    }

    /** Called from SurfaceHolder.surfaceDestroyed during rotation / leaving full-screen. */
    public void clearSurface() {
        surfaceRef = null;
        MirrorDecoder d = decoder;
        if (d != null) d.detachSurface();
    }

    public void connect(String ip, Surface surface) {
        disconnectInternal(false);
        String clean = ProtocolUtil.cleanIp(ip);
        if (!ProtocolUtil.isValidIpv4(clean)) {
            ui.log("错误：IP 格式不正确，请输入 IPv4 地址（例如 192.168.1.23）");
            ui.onDisconnected("IP 格式不正确", true);
            return;
        }
        // Token/localIp must be chosen against the target every connect, not frozen at onCreate.
        localIp = ProtocolUtil.selectLocalIpForTarget(clean);
        connectToken = ProtocolUtil.generateConnectToken(localIp);
        surfaceRef = surface;
        active = true;
        authGranted = null;
        authLatch = new java.util.concurrent.CountDownLatch(1);
        log("开始连接 " + clean + ":10380（本机 " + localIp
            + "，connectToken=SHA256(pcIp+4位随机)=" + connectToken.substring(0, 8) + "…）");
        ui.state("连接中：" + clean);
        connectThread = new Thread(() -> runConnect(clean), "vivo-session-connect");
        connectThread.setDaemon(true);
        connectThread.start();
    }

    private void runConnect(String ip) {
        try {
            String scheme = handshake(ip);
            if (!active) return;
            connectHeartbeat(ip, scheme);
            if (!active) return;
            connectMirror(ip);
            if (!active) return;
            main.post(() -> {
                ui.state("已连接：" + ip);
                ui.onConnected("vivo 设备", deviceWidth, deviceHeight);
            });
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log("连接失败：" + msg);
            for (String line : ConnectionDiagnostics.CHECKLIST) log(line);
            if (active) {
                disconnectInternal(false);
                main.post(() -> {
                    ui.state("连接失败");
                    ui.onDisconnected(msg, true);
                });
            }
        }
    }

    /** Steps [1/6]..[4/6]: wake -> TLS -> /version -> /base-info. */
    private String handshake(String ip) throws IOException {
        // [1/6] wake sleeping 10380
        log("[1/6] 唤醒/TCP 10380：向单播/组播/广播发送 M-SEARCH（deviceId=" + pcDeviceId + "），并轮询 TCP 端口…");
        WakeUp.TcpResult probe = WakeUp.probeTcp(ip, 10380, 600);
        boolean tcpOpen = probe.open;
        if (!probe.open) {
            tcpOpen = WakeUp.tryWake(ip, pcDeviceId, 12000, this::log);
        } else {
            log("[1/6] TCP :10380 已开放 (" + probe + ")，跳过唤醒等待");
        }

        // [2/6] TLS / protocol selection
        String transport = "127.0.0.1".equals(ip) ? "http" : "https";
        if (tcpOpen) {
            String tls = WakeUp.probeTls(ip, 10380, 3000);
            log("[2/6] TLS 探测：" + tls + "；优先 " + transport.toUpperCase(Locale.ROOT)
                + "（自签证书跳过校验；仅 TLS 类错误才降级 HTTP）");
        } else {
            log("[2/6] TLS 探测：跳过（TCP :10380 未开放），后续仍优先 "
                + transport.toUpperCase(Locale.ROOT) + "（自签证书跳过校验；仅 TLS 类错误才降级 HTTP）");
        }

        // [3/6] POST /version with 3 retries (5000ms each, 1200ms gap)
        log("[3/6] POST /version：最多 3 次，每次 5000ms，间隔 1200ms");
        String connectionId = ProtocolUtil.generateConnectionId();
        String versionBody = HandshakeMessages.buildVersionBody(
            pcDeviceId, connectionId, connectToken, pcOsType, pcOsVersion, System.currentTimeMillis());
        Map<String, String> versionHeaders = HandshakeMessages.commonHeaders(connectToken);
        log("[3/6] /version 请求头: version=" + versionHeaders.get("version")
            + ", newToken=…, X-ES-HTTP-VERSION=" + versionHeaders.get(HandshakeMessages.HTTP_VERSION_HEADER)
            + ", Connection=" + versionHeaders.get("Connection"));
        log("[3/6] /version 请求体（token 已脱敏）: " + ProtocolUtil.maskSecrets(versionBody));
        HttpResult version = postVersionWithRetry(ip, versionBody);
        log("[3/6] POST /version (" + version.scheme + ") HTTP " + version.status
            + ": " + truncate(version.body, 240));
        Map<String, Object> vJson = HandshakeMessages.parseResponse(version.body);
        if (version.status != 200) throw new IOException("/version HTTP 状态异常: " + version.status);
        String code = HandshakeMessages.responseCode(vJson);
        if (!"0000".equals(code)) {
            throw new IOException(ProtocolUtil.explainBusinessCode(code, "/version 返回: " + truncate(version.body, 160)));
        }

        // [4/6] POST /base-info — wait up to 45s for the user to tap "允许" on the vivo phone.
        log("[4/6] POST /base-info：请看 vivo 手机屏幕点「允许 / 信任此设备」（最长等待 45 秒）");
        String baseBody = HandshakeMessages.buildBaseInfoBody(
            "vivo-connect-android", pcDeviceId, pcDeviceId, "", connectToken,
            HandshakeMessages.PC_SYSTEM_TYPE_ANDROID);
        HttpResult base = post(ip, version.scheme, "/base-info",
            HandshakeMessages.baseInfoHeaders(connectToken), baseBody, 8000, 45000);
        log("[4/6] POST /base-info (" + base.scheme + ") HTTP " + base.status
            + ": " + truncate(base.body, 300));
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

    private HttpResult postVersionWithRetry(String ip, String body) throws IOException {
        String primary = "127.0.0.1".equals(ip) ? "http" : "https";
        String alternate = primary.equals("https") ? "http" : "https";
        IOException last = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                return post(ip, primary, "/version", HandshakeMessages.commonHeaders(connectToken), body, 5000, 5000);
            } catch (IOException e) {
                last = e;
                log("[3/6] /version 第 " + attempt + "/3 次 (" + primary.toUpperCase(Locale.ROOT) + ") 失败: "
                    + ProtocolUtil.explainConnectFailure("/version", e));
                // Also fall back to plain HTTP on read timeouts/reset, not only TLS handshake errors:
                // a TLS listener that never answers the HTTP request leaves the primary scheme hanging.
                try {
                    HttpResult fallback = post(ip, alternate, "/version",
                        HandshakeMessages.commonHeaders(connectToken), body, 5000, 5000);
                    log("[3/6] " + alternate.toUpperCase(Locale.ROOT) + " 降级成功");
                    return fallback;
                } catch (IOException fe) {
                    last = fe;
                    log("[3/6] " + alternate.toUpperCase(Locale.ROOT) + " 降级失败: "
                        + fe.getClass().getSimpleName() + ": " + fe.getMessage());
                }
                if (attempt < 3) {
                    try { Thread.sleep(1200); } catch (InterruptedException ie) { throw new IOException("连接被取消", ie); }
                }
            }
        }
        if (last instanceof java.net.ConnectException) {
            throw new IOException("[3/6] " + ProtocolUtil.explainConnectFailure("/version", last));
        }
        throw new IOException("[3/6] /version 三次尝试均失败: " + ProtocolUtil.explainConnectFailure("/version", last));
    }

    private static HttpResult post(String ip, String scheme, String path, Map<String, String> headers,
                                   String body, int connectTimeout, int readTimeout) throws IOException {
        URL url = new URL(scheme + "://" + ip + ":10380" + path);
        // Bypass the device's system Wi-Fi/VPN proxy: raw socket probes do, but HttpURLConnection
        // otherwise honors it and a proxy can hang the POST after TCP/TLS have already succeeded.
        HttpURLConnection conn = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
        if (conn instanceof javax.net.ssl.HttpsURLConnection) {
            javax.net.ssl.HttpsURLConnection https = (javax.net.ssl.HttpsURLConnection) conn;
            https.setSSLSocketFactory(TrustAllSsl.socketFactory());
            https.setHostnameVerifier(TrustAllSsl.hostnameVerifier());
        }
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(connectTimeout);
        conn.setReadTimeout(readTimeout);
        conn.setDoOutput(true);
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        conn.setRequestProperty("Accept", "application/json, text/plain, */*");
        // The reference Node client sends no Accept-Encoding header; do not add one.
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("Content-Length", String.valueOf(bytes.length));
        // Match the reference Node client: no explicit User-Agent header is sent.
        for (Map.Entry<String, String> e : headers.entrySet()) conn.setRequestProperty(e.getKey(), e.getValue());
        try {
            try (OutputStream os = conn.getOutputStream()) {
                os.write(bytes);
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

    /** [5/6] WSS /ws/heart-beat */
    private void connectHeartbeat(String ip, String preferredScheme) throws IOException {
        String wsScheme = "https".equals(preferredScheme) ? "wss" : "ws";
        IOException first = null;
        for (String scheme : schemesFor(ip, wsScheme, wsScheme.equals("wss") ? "ws" : "wss")) {
            try {
                VivoWebSocket ws = openWs(scheme + "://" + ip + ":10380/ws/heart-beat",
                    Arrays.asList(HandshakeMessages.WS_SUBPROTOCOL, connectToken), null);
                heartbeatWs = ws;
                log("[5/6] 心跳 /ws/heart-beat 已连接 (" + scheme + ")，协商子协议: "
                    + (ws.getNegotiatedProtocol().isEmpty() ? "(无)" : ws.getNegotiatedProtocol()));
                startHeartbeat();
                ws.sendText("req_authrity");
                log("已发送 req_authrity，等待手机投屏授权响应（最长 8 秒）");
                try {
                    if (!authLatch.await(8, TimeUnit.SECONDS)) {
                        log("授权响应超时，继续尝试投屏");
                    } else if (Boolean.FALSE.equals(authGranted)) {
                        throw new IOException("手机端未授权或已取消投屏 (auth=0)");
                    } else if (authGranted != null && !authGranted) {
                        throw new IOException("手机端投屏授权失败 (auth=2)");
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException("连接被取消", ie);
                }
                return;
            } catch (IOException e) {
                if (first == null) first = e;
                log("[5/6] /ws/heart-beat " + scheme + " 失败: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        }
        throw new IOException("[5/6] /ws/heart-beat 握手失败: " + first.getMessage());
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
                log("心跳发送失败: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        }, 0, 5, TimeUnit.SECONDS);
    }

    /** [6/6] 10381 /mirror/screen + /mirror/control */
    private void connectMirror(String ip) throws IOException {
        Surface initial = surfaceRef;
        decoder = new MirrorDecoder(initial, new MirrorDecoder.Callback() {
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
        // Real-device finding (vivo X50 / PD2001 / Android 13): after res_authrity auth=1 the
        // phone starts :10381 with a short delay (sub-second to a few seconds). Reference
        // web-mirror.js polls GET /QueryPortStatus?port=10381 before opening the mirror
        // sockets; we retry the connect itself within a bounded budget (same semantics).
        final int maxAttempts = 20;
        for (int attempt = 1; videoWs == null && attempt <= maxAttempts; attempt++) {
            for (String s : schemesFor(ip, primary, primary.equals("wss") ? "ws" : "wss")) {
                try {
                    VivoWebSocket ws = openWs(s + "://" + ip + ":10381/mirror/screen",
                        Collections.singletonList(HandshakeMessages.WS_SUBPROTOCOL),
                        Collections.singletonMap("token", connectToken));
                    videoWs = ws;
                    mirrorScheme = s;
                    ws.sendText(MirrorProtocol.buildScreenStart(2, 2336, 60, privacyEnabled, "41"));
                    log("[6/6] /mirror/screen 已连接 (" + s + ")，已发送 SCREEN_START");
                    break;
                } catch (IOException e) {
                    if (first == null) first = e;
                    if (attempt == 1 || attempt == maxAttempts) {
                        log("[6/6] /mirror/screen " + s + " 失败: " + e.getClass().getSimpleName() + ": " + e.getMessage());
                    }
                    // Reference web-mirror.js: ECONNREFUSED should not be masked by a fallback retry.
                    if (e instanceof java.net.ConnectException) break;
                }
            }
            if (videoWs != null || !(first instanceof java.net.ConnectException)) break;
            if (attempt == 1 || attempt % 4 == 0) {
                log("[6/6] 10381 尚未就绪（授权后手机端投屏服务有启动延迟），等待重试 "
                    + attempt + "/" + maxAttempts);
            }
            if (attempt < maxAttempts) {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        if (videoWs == null) {
            throw new IOException("[6/6] 无法连接 " + ip + ":10381/mirror/screen（"
                + (first == null ? "unknown" : first.getClass().getSimpleName() + ": " + first.getMessage())
                + "）。vivo 平板通常无 10381 服务；请确保手机端投屏服务已唤醒且已授权。");
        }

        try {
            controlWs = openWs((mirrorScheme == null ? "wss" : mirrorScheme) + "://" + ip + ":10381/mirror/control",
                Collections.singletonList(HandshakeMessages.WS_SUBPROTOCOL),
                Collections.singletonMap("token", connectToken));
            log("[6/6] /mirror/control 已连接");
        } catch (IOException e) {
            log("[6/6] 控制信道 /mirror/control 建立失败（仅视频模式）: "
                + e.getClass().getSimpleName() + ": " + e.getMessage());
            controlWs = null;
        }
    }

    private VivoWebSocket openWs(String url, java.util.List<String> protocols,
                                 Map<String, String> headers) throws IOException {
        Map<String, String> h = headers == null ? new LinkedHashMap<>() : new LinkedHashMap<>(headers);
        VivoWebSocket ws = new VivoWebSocket(url, protocols, h, true, 8000, new VivoWebSocket.Listener() {
            @Override public void onOpen(String negotiated) {}
            @Override public void onText(String text) {
                if (text == null) return;
                if (text.startsWith("res_authrity")) {
                    String body = text.substring("res_authrity".length());
                    if (body.startsWith(":")) body = body.substring(1);
                    Map<String, Object> parsed = HandshakeMessages.parseResponse(body.trim());
                    if (parsed != null && parsed.containsKey("auth")) {
                        int code = Json.num(parsed, "auth", -1);
                        authGranted = code == 1;
                        log("投屏授权响应 res_authrity: auth=" + code);
                    } else {
                        authGranted = true;
                        log("投屏授权响应 res_authrity（无 auth 字段，按已授权处理）");
                    }
                    authLatch.countDown();
                    return;
                }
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
                        main.post(() -> ui.state("投屏中 " + w + "x" + h2));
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
        final VivoWebSocket ws = controlWs;
        if (ws == null || !ws.isOpen()) {
            log("控制通道未就绪，无法发送控制指令");
            return;
        }
        // Never block / perform socket writes on the UI thread (NetworkOnMainThreadException).
        controlExecutor.execute(() -> {
            try {
                ws.sendText(line);
            } catch (Exception e) {
                log("控制指令发送失败: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        });
    }

    public void tapKey(int keycode) {
        sendControl(MirrorProtocol.buildKeycodeEvent(0, keycode, 0, sessionId));
        sendControl(MirrorProtocol.buildKeycodeEvent(1, keycode, 0, sessionId));
        log("发送按键 keycode=" + keycode);
    }

    /** relX/relY are already normalized to the fitted video rect (letterbox subtracted). */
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
        return Arrays.asList(primary, alternate);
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
