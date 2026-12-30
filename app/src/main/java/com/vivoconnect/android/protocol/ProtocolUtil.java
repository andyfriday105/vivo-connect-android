package com.vivoconnect.android.protocol;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Shared pure-Java helpers for the vivo 10380 / 10381 LAN protocol. */
public final class ProtocolUtil {
    private static final String ALNUM = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    private static final SecureRandom RNG = new SecureRandom();

    /** Device-side business error codes observed in POST /version and /base-info. */
    private static final Map<String, String> ERROR_HINTS = Map.ofEntries(
        Map.entry("0004", "手机端拒绝了本次连接请求，请在手机上重新允许授权"),
        Map.entry("0007", "手机当前处于锁屏状态，请先解锁手机后重试"),
        Map.entry("0009", "手机正在忙或已连接其他电脑，请先断开后重试"),
        Map.entry("0010", "手机端未同意隐私协议或授权弹窗被拒绝"),
        Map.entry("0016", "手机端确认授权超时，请在手机屏幕上点击「允许」"),
        Map.entry("0020", "手机传输通道正被占用")
    );

    private ProtocolUtil() {}

    /** A local IPv4 address plus its interface name, used for token/IP selection. */
    public static final class IpCandidate {
        public final String ip;
        public final String iface;
        public final boolean virtual;

        public IpCandidate(String ip, String iface, boolean virtual) {
            this.ip = ip;
            this.iface = iface == null ? "" : iface;
            this.virtual = virtual;
        }

        @Override public String toString() { return iface + ":" + ip; }
    }

    public static String randomAlnum(int len) {
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) sb.append(ALNUM.charAt(RNG.nextInt(ALNUM.length())));
        return sb.toString();
    }

    /** SHA-256 lowercase hex of input (UTF-8). */
    public static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) sb.append(String.format("%02x", b & 0xff));
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /**
     * Android-side equivalent of the reference fallback pcDeviceId (16 lowercase hex chars).
     * Must be identical for the SSDP deviceId header and the /version + /base-info body.
     */
    public static String buildPcDeviceId(String androidId) {
        return sha256Hex("vivo-connect-android:" + (androidId == null ? "unknown" : androidId))
            .substring(0, 16);
    }

    /** Reference connectionId format: `${randomAlnum(4)}_${timestamp}` (vivo-connector.js:382). */
    public static String generateConnectionId() {
        return generateConnectionId(System.currentTimeMillis());
    }

    public static String generateConnectionId(long timestampMs) {
        return randomAlnum(4) + "_" + timestampMs;
    }

    /**
     * Reference formula (src/vivo-connector.js: generateToken):
     * connectToken = SHA256(pcIp[0] + randomStr(4)) — lowercase 64-char hex.
     */
    public static String computeConnectToken(String localIp, String random4) {
        if (random4 == null || random4.length() != 4) {
            throw new IllegalArgumentException("random4 must be exactly 4 characters");
        }
        return sha256Hex((localIp == null || localIp.isEmpty() ? "127.0.0.1" : localIp) + random4);
    }

    public static String generateConnectToken(String localIp) {
        return computeConnectToken(localIp, randomAlnum(4));
    }

    /** Map a numeric vivo business code to a Chinese, user-actionable hint. */
    public static String explainBusinessCode(String code, String fallback) {
        String hint = ERROR_HINTS.get(code == null ? "" : code.trim());
        if (hint != null) return hint;
        return fallback != null && !fallback.isEmpty() ? fallback : "设备返回业务码 " + code + "，请检查手机端办公套件状态与授权";
    }

    /** Validate a plain IPv4 literal (no hostname resolution for LAN direct connect). */
    public static boolean isValidIpv4(String ip) {
        if (ip == null) return false;
        String[] parts = ip.trim().split("\\.", -1);
        if (parts.length != 4) return false;
        for (String p : parts) {
            if (p.isEmpty() || p.length() > 3) return false;
            for (int i = 0; i < p.length(); i++) {
                if (p.charAt(i) < '0' || p.charAt(i) > '9') return false;
            }
            int v = Integer.parseInt(p);
            if (v > 255) return false;
        }
        return true;
    }

    /** Full-width ASCII + common Chinese punctuation -> half-width ASCII. */
    public static String normalizeFullWidth(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\u3000') {
                sb.append(' ');
            } else if (c == '\u3002' || c == '\uff0e' || c == '\uFF61') {
                sb.append('.');
            } else if (c == '\uff0c' || c == '\uff64') {
                sb.append(',');
            } else if (c == '\uff1a') {
                sb.append(':');
            } else if (c == '\uff1b') {
                sb.append(';');
            } else if (c == '\uff0f') {
                sb.append('/');
            } else if (c >= '\uff01' && c <= '\uff5e') {
                sb.append((char) (c - 0xfee0));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /** Clean pasted IP: full-width chars, Chinese punctuation, trailing comma, URL scheme, path and port. */
    public static String cleanIp(String raw) {
        String s = normalizeFullWidth(raw).trim()
            .replace(",", ".").replace(";", "").replace(" ", "")
            .replace("\t", "").replace("\n", "");
        if (s.toLowerCase(Locale.ROOT).startsWith("http://")) s = s.substring(7);
        if (s.toLowerCase(Locale.ROOT).startsWith("https://")) s = s.substring(8);
        int slash = s.indexOf('/');
        if (slash > 0) s = s.substring(0, slash);
        int colon = s.indexOf(':');
        if (colon > 0) s = s.substring(0, colon);
        while (s.endsWith(".")) s = s.substring(0, s.length() - 1);
        return s.toLowerCase(Locale.ROOT);
    }

    /** Exclude CGNAT (100.64/10), benchmark TUN (198.18/15), link-local and bad interface names. */
    public static boolean isBlockedLocalIp(String ip, String iface) {
        if (!isValidIpv4(ip)) return true;
        String n = iface == null ? "" : iface.toLowerCase(Locale.ROOT);
        if (n.contains("rmnet") || n.contains("ccmn") || n.contains("p2p")
            || n.contains("tun") || n.contains("ppp") || n.contains("sit") || n.contains("gre")
            || n.startsWith("br") || n.startsWith("veth") || n.startsWith("docker")
            || n.startsWith("ds-") || n.contains("bridge")) {
            return true;
        }
        String[] p = ip.split("\\.");
        int a = Integer.parseInt(p[0]);
        int b = Integer.parseInt(p[1]);
        if (a == 100 && b >= 64 && b <= 127) return true;   // 100.64.0.0/10 CGNAT (Tailscale)
        if (a == 198 && (b == 18 || b == 19)) return true;  // 198.18.0.0/15 benchmark TUN
        if (a == 169 && b == 254) return true;              // link-local
        if (a == 127) return true;                          // loopback
        return false;
    }

    /** Enumerate preferrable local IPv4 candidates (Wi-Fi / Ethernet before VPN / cellular). */
    public static List<IpCandidate> getLocalIpCandidates() {
        List<IpCandidate> out = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress addr : Collections.list(ni.getInetAddresses())) {
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress() && !addr.isLinkLocalAddress()) {
                        String ip = addr.getHostAddress();
                        if (!isBlockedLocalIp(ip, ni.getName())) {
                            out.add(new IpCandidate(ip, ni.getName(), ni.isVirtual()));
                        }
                    }
                }
            }
        } catch (Exception ignored) { /* best effort */ }
        Collections.sort(out, (x, y) -> x.ip.compareTo(y.ip));
        return out;
    }

    /** Active non-internal IPv4 addresses (legacy helper; now excludes CGNAT/TUN/cellular). */
    public static List<String> getLocalIpv4s() {
        List<String> out = new ArrayList<>();
        for (IpCandidate c : getLocalIpCandidates()) out.add(c.ip);
        return out;
    }

    public static String firstLocalIp() {
        List<String> ips = getLocalIpv4s();
        return ips.isEmpty() ? "127.0.0.1" : ips.get(0);
    }

    /**
     * Choose the local IP for connectToken: same /24 (or /16) as the target first,
     * then Wi-Fi/Ethernet interfaces, excluding CGNAT / TUN / cellular addresses.
     */
    public static String selectLocalIpForTarget(String targetIp) {
        return selectLocalIpForTarget(targetIp, getLocalIpCandidates());
    }

    /** Pure selection logic (unit-testable without real network interfaces). */
    public static String selectLocalIpForTarget(String targetIp, List<IpCandidate> candidates) {
        if (candidates == null || candidates.isEmpty()) return "127.0.0.1";
        String target = cleanIp(targetIp);
        int best = Integer.MIN_VALUE;
        String chosen = null;
        for (IpCandidate c : candidates) {
            if (c == null || c.ip == null || isBlockedLocalIp(c.ip, c.iface)) continue;
            int score = 0;
            if (isValidIpv4(target)) {
                String[] t = target.split("\\.");
                String[] l = c.ip.split("\\.");
                if (t[0].equals(l[0]) && t[1].equals(l[1]) && t[2].equals(l[2])) score += 1000;
                else if (t[0].equals(l[0]) && t[1].equals(l[1])) score += 400;
            }
            String n = c.iface.toLowerCase(Locale.ROOT);
            if (n.startsWith("wlan") || n.startsWith("eth")) score += 200;
            if (!c.virtual) score += 50;
            if (score > best) {
                best = score;
                chosen = c.ip;
            }
        }
        return chosen == null ? "127.0.0.1" : chosen;
    }

    /** Subnet broadcast address for a target/local pair (assuming /24, else /16). */
    public static String subnetBroadcast(String localIp, String targetIp) {
        if (!isValidIpv4(targetIp)) return "255.255.255.255";
        String[] t = targetIp.split("\\.");
        String[] l = isValidIpv4(localIp) ? localIp.split("\\.") : null;
        if (l != null && l[0].equals(t[0]) && l[1].equals(t[1]) && l[2].equals(t[2])) {
            return t[0] + "." + t[1] + "." + t[2] + ".255";
        }
        if (l != null && l[0].equals(t[0]) && l[1].equals(t[1])) {
            return t[0] + "." + t[1] + ".255.255";
        }
        return "255.255.255.255";
    }

    /** Reference isTlsFallbackError: only TLS/protocol errors allow HTTPS -> HTTP fallback. */
    public static boolean isTlsFallbackError(Throwable e) {
        if (e == null) return false;
        String name = e.getClass().getName();
        String msg = String.valueOf(e.getMessage());
        if (name.contains("SSL") || name.contains("Certificate")) return true;
        return isTlsFallbackError(msg);
    }

    public static boolean isTlsFallbackError(String msg) {
        if (msg == null) return false;
        return msg.matches("(?i).*(WRONG_VERSION_NUMBER|EPROTO|ECONNRESET|ERR_SSL|SSL|TLS|"
            + "Unrecognized SSL|socket hang up|packet length too long|Certificate|handshake).*");
    }

    /** Mask connectToken/newToken in a handshake JSON or header snapshot copied to the diagnostic log. */
    public static String maskSecrets(String text) {
        if (text == null || text.isEmpty()) return "";
        return text.replaceAll("\"(token|newToken)\"\\s*:\\s*\"[^\"]*\"", "\"$1\":\"…\"");
    }

    /** Human-readable, stage-specific diagnosis of a socket / TLS failure. */
    public static String explainConnectFailure(String stage, Throwable e) {
        String name = e == null ? "unknown" : e.getClass().getSimpleName();
        String msg = e == null ? "" : e.getMessage() == null ? "" : e.getMessage();
        String detail = name + (msg.isEmpty() ? "" : ": " + msg);
        if (e instanceof java.net.ConnectException || msg.toLowerCase(Locale.ROOT).contains("refused")) {
            return "[" + stage + "] TCP 连接被拒绝 (" + detail + ")：目标 :10380 服务处于休眠或未开启，"
                + "请先在 vivo 手机打开「办公套件/互传」并允许局域网连接，再点连接；"
                + "或在 vivo 办公套件连接页发起连接以唤醒 10380";
        }
        String lowerMsg = msg.toLowerCase(Locale.ROOT);
        boolean connectStage = e instanceof java.net.SocketTimeoutException
            && (lowerMsg.contains("failed to connect") || lowerMsg.contains("connect to /"));
        if (connectStage) {
            return "[" + stage + "] TCP 连接超时 (" + detail + ")：:10380 端口未开放或被防火墙丢弃；"
                + "请先解锁手机、打开办公套件/互传并在连接电脑页唤醒服务，再确认使用的是 SSDP 发现的 IP";
        }
        if (e instanceof java.net.SocketTimeoutException || lowerMsg.contains("timed out")) {
            return "[" + stage + "] 等待手机响应超时 (" + detail + ")：TCP/TLS 已建立但手机未在超时时间内回复 HTTP；"
                + "请确认当前 IP 就是 SSDP 发现的 vivo 设备（避免连接到旧 IP），手机已解锁、办公套件/互传已开启";
        }
        if (isTlsFallbackError(e)) {
            return "[" + stage + "] TLS 握手失败 (" + detail + ")：设备证书为自签或协议不匹配，已尝试降级明文";
        }
        return "[" + stage + "] " + detail;
    }
}
