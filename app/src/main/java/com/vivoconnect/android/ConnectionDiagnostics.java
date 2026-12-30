package com.vivoconnect.android;

import android.os.Build;

import com.vivoconnect.android.protocol.HandshakeMessages;
import com.vivoconnect.android.protocol.Json;
import com.vivoconnect.android.protocol.ProtocolUtil;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/** Actionable, step-by-step connection diagnostics for real-device feedback. */
public final class ConnectionDiagnostics {
    public interface Log {
        void log(String line);
    }

    private ConnectionDiagnostics() {}

    public static final String[] CHECKLIST = {
        "排查清单：1) 两端连同一个 Wi-Fi 且同频段（2.4G/5G），关闭路由器 AP 隔离/访客网",
        "排查清单：2) vivo 手机已解锁屏幕，办公套件/互传已开启并登录同一 vivo 账号",
        "排查清单：3) IP 以 vivo「设置 → WLAN → 当前网络」显示为准，不是网关或平板 IP",
        "排查清单：4) 先在 vivo 办公套件里点「连接电脑」，唤醒平时休眠的 :10380 服务",
        "排查清单：5) 授权弹窗出现时立即点「允许 / 信任此设备」",
        "排查清单：6) vivo 平板通常没有 :10381 投屏服务；部分 ROM 需 ACCESS_FINE_LOCATION 才提供 Wi-Fi 信息（本应用无需定位权限）"
    };

    public static void run(String rawIp, String pcDeviceId, Log log) {
        String ip = ProtocolUtil.cleanIp(rawIp);
        log.log("===== 连接诊断开始 =====");
        if (!ProtocolUtil.isValidIpv4(ip)) {
            log.log("诊断中止：IP 格式不正确（输入：" + String.valueOf(rawIp) + "）");
            return;
        }
        String localIp = ProtocolUtil.selectLocalIpForTarget(ip);
        String token = ProtocolUtil.generateConnectToken(localIp);
        log.log("目标 " + ip + "，本机所选 IP=" + localIp + "，token=" + token.substring(0, 8) + "…（已脱敏）");
        String proxyHost = System.getProperty("http.proxyHost", "");
        if (proxyHost != null && !proxyHost.isEmpty()) {
            log.log("注意：系统 HTTP 代理=" + proxyHost + ":" + System.getProperty("http.proxyPort", ""));
        }

        WakeUp.TcpResult t80 = WakeUp.probeTcp(ip, 10380, 2000);
        WakeUp.TcpResult t81 = WakeUp.probeTcp(ip, 10381, 2000);
        log.log("TCP :10380 → " + t80);
        log.log("TCP :10381 → " + t81);
        if (t80.open) {
            log.log("TLS :10380 → " + WakeUp.probeTls(ip, 10380, 3000));
        } else {
            log.log("TLS :10380 → 跳过（TCP 未开放）");
        }

        String versionBody = HandshakeMessages.buildVersionBody(
            pcDeviceId, ProtocolUtil.generateConnectionId(), token,
            "android", Build.VERSION.RELEASE == null ? String.valueOf(Build.VERSION.SDK_INT) : Build.VERSION.RELEASE,
            System.currentTimeMillis());
        String scheme = "127.0.0.1".equals(ip) ? "http" : "https";
        try {
            HttpResult r = post(ip, scheme, "/version", HandshakeMessages.commonHeaders(token), versionBody, 3000, 4000);
            log.log("POST /version (" + scheme + ") HTTP " + r.status + " body=" + truncate(r.body, 220));
            Map<String, Object> j = HandshakeMessages.parseResponse(r.body);
            String code = HandshakeMessages.responseCode(j);
            if (code != null) log.log("/version 业务码=" + code + "（" + ProtocolUtil.explainBusinessCode(code, "正常") + "）");
        } catch (Exception e) {
            log.log("POST /version (" + scheme + ") 失败: " + ProtocolUtil.explainConnectFailure("/version", e));
            String alternate = "https".equals(scheme) ? "http" : "https";
            try {
                HttpResult r = post(ip, alternate, "/version", HandshakeMessages.commonHeaders(token), versionBody, 3000, 4000);
                log.log("POST /version (" + alternate + ") HTTP " + r.status + " body=" + truncate(r.body, 220));
            } catch (Exception fe) {
                log.log("POST /version (" + alternate + ") 失败: " + ProtocolUtil.explainConnectFailure("/version", fe));
            }
        }

        WakeUp.ssdpProbe(ip, pcDeviceId, 1200, log::log);
        if (!t80.open) log.log("结论：" + WakeUp.formatFailureHint(t80));
        else if (!t81.open) log.log("结论：10380 可达但 10381 未开放；需先在 vivo 端授权投屏，平板可能无 10381");
        else log.log("结论：10380/10381 TCP 均可达，可尝试连接并观察手机端授权弹窗");
        for (String line : CHECKLIST) log.log(line);
        log.log("===== 连接诊断结束 =====");
    }

    private static final String USER_AGENT = "vivo-connect-android/0.1.2";

    private static HttpResult post(String ip, String scheme, String path, Map<String, String> headers,
                                   String body, int connectTimeout, int readTimeout) throws Exception {
        URL url = new URL(scheme + "://" + ip + ":10380" + path);
        // Bypass the device system proxy; raw TCP/TLS probes already do, HttpURLConnection otherwise honors it.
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
        conn.setRequestProperty("Accept", "application/json, text/plain, */*");
        conn.setRequestProperty("Accept-Encoding", "identity");
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("Content-Length", String.valueOf(body.getBytes(StandardCharsets.UTF_8).length));
        conn.setRequestProperty("User-Agent", USER_AGENT);
        for (Map.Entry<String, String> e : headers.entrySet()) conn.setRequestProperty(e.getKey(), e.getValue());
        try {
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }
            int status = conn.getResponseCode();
            InputStream is = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            return new HttpResult(status, is == null ? "" : readAll(is));
        } finally {
            conn.disconnect();
        }
    }

    private static final class HttpResult {
        final int status;
        final String body;
        HttpResult(int status, String body) { this.status = status; this.body = body; }
    }

    private static String readAll(InputStream is) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = is.read(buf)) != -1) out.write(buf, 0, n);
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
