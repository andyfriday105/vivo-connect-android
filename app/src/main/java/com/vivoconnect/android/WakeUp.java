package com.vivoconnect.android;

import com.vivoconnect.android.protocol.ProtocolUtil;
import com.vivoconnect.android.protocol.SsdpProtocol;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Best-effort wake-up of the usually-sleeping vivo :10380 service before a direct LAN connect.
 * Reference (docs/protocol.md section 3, src/vivo-connector.js:619): all near-field methods
 * exist to obtain the IP and wake 10380; SSDP connectSSDP wakes 10380 and waits for approval.
 */
public final class WakeUp {
    public interface Log {
        void log(String line);
    }

    public static final class TcpResult {
        public final boolean open;
        public final String status;   // OK | REFUSED | TIMEOUT | ERROR
        public final long elapsedMs;
        public final String detail;

        TcpResult(boolean open, String status, long elapsedMs, String detail) {
            this.open = open;
            this.status = status;
            this.elapsedMs = elapsedMs;
            this.detail = detail;
        }

        @Override public String toString() { return status + " (" + elapsedMs + "ms" + (detail.isEmpty() ? "" : ", " + detail) + ")"; }
    }

    private WakeUp() {}

    public static TcpResult probeTcp(String ip, int port, int timeoutMs) {
        long t0 = System.currentTimeMillis();
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(ip, port), timeoutMs);
            return new TcpResult(true, "OK", System.currentTimeMillis() - t0, "");
        } catch (SocketTimeoutException e) {
            return new TcpResult(false, "TIMEOUT", System.currentTimeMillis() - t0, e.getClass().getSimpleName());
        } catch (java.net.ConnectException e) {
            return new TcpResult(false, "REFUSED", System.currentTimeMillis() - t0, e.getClass().getSimpleName());
        } catch (IOException e) {
            return new TcpResult(false, "ERROR", System.currentTimeMillis() - t0, e.getClass().getSimpleName());
        }
    }

    /** TLS handshake probe (trust-all, only for LAN diagnostics). */
    public static String probeTls(String ip, int port, int timeoutMs) {
        long t0 = System.currentTimeMillis();
        try (javax.net.ssl.SSLSocket s = (javax.net.ssl.SSLSocket) TrustAllSsl.socketFactory()
                .createSocket(ip, port)) {
            s.setSoTimeout(timeoutMs);
            s.startHandshake();
            javax.net.ssl.SSLSession session = s.getSession();
            return "TLS 握手成功 (" + (System.currentTimeMillis() - t0) + "ms, "
                + session.getProtocol() + ", " + session.getCipherSuite() + "；"
                + describePeerCertificate(session) + ")";
        } catch (Exception e) {
            return "TLS 握手失败 (" + (System.currentTimeMillis() - t0) + "ms, "
                + e.getClass().getSimpleName() + ": " + e.getMessage() + ")";
        }
    }

    private static String describePeerCertificate(javax.net.ssl.SSLSession session) {
        try {
            Certificate[] chain = session.getPeerCertificates();
            if (chain.length == 0) return "无对等证书";
            X509Certificate cert = (X509Certificate) chain[0];
            String subject = cert.getSubjectX500Principal().getName();
            StringBuilder detail = new StringBuilder("证书主体=").append(subject);
            String sans = subjectAltNames(cert);
            detail.append("；SAN=").append(sans.isEmpty() ? "(空)" : sans);
            String all = (subject + " " + sans).toLowerCase(Locale.ROOT);
            if (!all.contains("vivo") && !all.contains("iqoo")) {
                detail.append("；注意：证书主体/SAN 未见 vivo/iQOO 标识");
            }
            return detail.toString();
        } catch (Exception e) {
            return "证书信息不可用: " + e.getClass().getSimpleName();
        }
    }

    private static String subjectAltNames(X509Certificate cert) {
        try {
            java.util.Collection<List<?>> names = cert.getSubjectAlternativeNames();
            if (names == null || names.isEmpty()) return "";
            StringBuilder sb = new StringBuilder();
            for (List<?> name : names) {
                if (name.size() >= 2 && name.get(1) != null) {
                    if (sb.length() > 0) sb.append(',');
                    sb.append(name.get(1));
                }
            }
            return sb.toString();
        } catch (Exception ignored) {
            return "";
        }
    }

    /** Build the distinct M-SEARCH target addresses for a unicast wake attempt. */
    public static List<String> wakeTargets(String ip) {
        Set<String> out = new LinkedHashSet<>();
        if (ProtocolUtil.isValidIpv4(ip)) out.add(ip);
        out.add(SsdpProtocol.MULTICAST_ADDR);
        out.add("255.255.255.255");
        String local = ProtocolUtil.selectLocalIpForTarget(ip);
        String subnet = ProtocolUtil.subnetBroadcast(local, ip);
        out.add(subnet);
        return new ArrayList<>(out);
    }

    /**
     * Repeatedly send M-SEARCH on unicast/multicast/broadcast targets while polling TCP :10380.
     * The UDP socket is bound to the selected local LAN address so wake traffic follows wlan0.
     */
    public static boolean tryWake(String ip, String pcDeviceId, long timeoutMs, Log log) {
        byte[] payload = SsdpProtocol.buildSearchPacket(pcDeviceId).getBytes(StandardCharsets.UTF_8);
        List<String> targets = wakeTargets(ip);
        String local = ProtocolUtil.selectLocalIpForTarget(ip);
        long deadline = System.currentTimeMillis() + timeoutMs;
        int sent = 0;
        int round = 0;
        long nextSend = 0;
        try (DatagramSocket sock = boundLanSocket(local)) {
            sock.setBroadcast(true);
            while (System.currentTimeMillis() < deadline) {
                long now = System.currentTimeMillis();
                boolean sentRound = false;
                if (now >= nextSend) {
                    round++;
                    sentRound = true;
                    for (String target : targets) {
                        try {
                            sock.send(new DatagramPacket(payload, payload.length,
                                InetAddress.getByName(target), SsdpProtocol.MULTICAST_PORT));
                            sent++;
                        } catch (Exception e) {
                            if (log != null) log.log("唤醒 M-SEARCH 发送失败 " + target + ": " + e.getClass().getSimpleName());
                        }
                    }
                    nextSend = now + 1000;
                }
                TcpResult probe = probeTcp(ip, 10380, 300);
                if (log != null && sentRound) {
                    log.log("唤醒第 " + round + " 轮：已发 " + sent + " 个 M-SEARCH 包（"
                        + targets.size() + " 目标/轮），TCP :10380 " + probe);
                }
                if (probe.open) {
                    if (log != null) log.log("唤醒成功：TCP :10380 已打开（累计发送 " + sent + " 个 M-SEARCH）");
                    return true;
                }
                try { Thread.sleep(250); } catch (InterruptedException e) { return false; }
            }
        } catch (IOException e) {
            if (log != null) log.log("唤醒 UDP 套接字异常: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        TcpResult last = probeTcp(ip, 10380, 400);
        if (log != null) log.log("唤醒结束：累计发送 " + sent + " 个 M-SEARCH，TCP :10380 最终 " + last);
        return last.open;
    }

    private static DatagramSocket boundLanSocket(String localIp) throws SocketException {
        try {
            return new DatagramSocket(new InetSocketAddress(localIp, 0));
        } catch (Exception ignored) {
            return new DatagramSocket();
        }
    }

    /** One bounded SSDP probe round, returning send/receive counts for diagnostics. */
    public static String ssdpProbe(String ip, String pcDeviceId, long durationMs, Log log) {
        byte[] payload = SsdpProtocol.buildSearchPacket(pcDeviceId).getBytes(StandardCharsets.UTF_8);
        List<String> targets = wakeTargets(ip);
        int sent = 0;
        int received = 0;
        int vivo = 0;
        long end = System.currentTimeMillis() + durationMs;
        try (DatagramSocket sock = new DatagramSocket(null)) {
            sock.setReuseAddress(true);
            sock.bind(new InetSocketAddress(0));
            sock.setBroadcast(true);
            for (String target : targets) {
                try {
                    sock.send(new DatagramPacket(payload, payload.length,
                        InetAddress.getByName(target), SsdpProtocol.MULTICAST_PORT));
                    sent++;
                } catch (Exception ignored) {}
            }
            byte[] buf = new byte[4096];
            sock.setSoTimeout(200);
            while (System.currentTimeMillis() < end) {
                try {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    sock.receive(p);
                    received++;
                    String text = new String(p.getData(), p.getOffset(), p.getLength(), StandardCharsets.UTF_8);
                    if (SsdpProtocol.parsePacket(text, p.getAddress().getHostAddress()) != null) vivo++;
                } catch (SocketTimeoutException ignored) {
                }
            }
        } catch (Exception e) {
            if (log != null) log.log("SSDP 探测异常: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        String summary = "UDP SSDP 探测：向 " + targets.size() + " 个目标发送 " + sent
            + " 个 M-SEARCH，收到 " + received + " 包（其中 vivo 有效包 " + vivo + "）";
        if (log != null) log.log(summary);
        return summary;
    }

    public static String formatFailureHint(TcpResult tcp10380) {
        if ("REFUSED".equals(tcp10380.status)) {
            return "TCP 10380 被拒绝：官方 ES-SSDP 设备的 :10380 由电脑端 vivoesService 的 connectSSDP 原生流程拉起；"
                + "本 APK 的原始 M-SEARCH 不能替代该唤醒。请先让电脑端/手机办公套件保持服务活动，再立即用同一 IP 在 APK 重试。";
        }
        if ("TIMEOUT".equals(tcp10380.status)) {
            return "TCP 10380 超时：两端可能不在同一 Wi-Fi、路由器开启了 AP 隔离或 IP 填错。"
                + "请以 vivo「设置 → WLAN → 当前网络」显示的 IP 为准。";
        }
        return "TCP 10380 " + tcp10380.status + "，请检查手机端办公套件服务与网络连接。";
    }
}
