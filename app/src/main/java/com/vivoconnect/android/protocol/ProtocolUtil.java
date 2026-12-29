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

    /** Active non-internal IPv4 addresses, LAN first (skip link-local and 198.18.* TUN). */
    public static List<String> getLocalIpv4s() {
        List<String> out = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback() || ni.isVirtual()) continue;
                for (InetAddress addr : Collections.list(ni.getInetAddresses())) {
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress() && !addr.isLinkLocalAddress()) {
                        String ip = addr.getHostAddress();
                        if (!ip.startsWith("198.18.")) out.add(ip);
                    }
                }
            }
        } catch (Exception ignored) { /* best effort */ }
        Collections.sort(out);
        return out;
    }

    public static String firstLocalIp() {
        List<String> ips = getLocalIpv4s();
        return ips.isEmpty() ? "127.0.0.1" : ips.get(0);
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

    public static String cleanIp(String raw) {
        if (raw == null) return "";
        String s = raw.trim().replace(",", "").replace(" ", "");
        if (s.startsWith("http://")) s = s.substring(7);
        if (s.startsWith("https://")) s = s.substring(8);
        int slash = s.indexOf('/');
        if (slash > 0) s = s.substring(0, slash);
        int colon = s.indexOf(':');
        if (colon > 0) s = s.substring(0, colon);
        return s.toLowerCase(Locale.ROOT);
    }
}
