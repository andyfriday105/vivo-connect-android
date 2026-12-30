package com.vivoconnect.android.protocol;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * vivo private SSDP discovery datagram format (UDP 239.255.255.250:2200).
 * Reference: src/ssdp-scanner.js lines 7-8, 43-106, 123-137 (MIT), cross-checked
 * against the vivoesService_x64.exe string table (SSDPSocket::parserSSDPData /
 * parserResponseData / parserOldResponseData); see docs/ssdp-reverse.md.
 */
public final class SsdpProtocol {
    public static final String MULTICAST_ADDR = "239.255.255.250";
    public static final int MULTICAST_PORT = 2200;
    public static final String NT_VIVO = "vivo_connect";
    public static final String USN_VIVO = "00000837-0000-1000-8000-00805F9B34FB";

    private SsdpProtocol() {}

    public static String buildSearchPacket(String deviceId) {
        return String.join("\r\n",
            "M-SEARCH * HTTP/1.1",
            "Host:" + MULTICAST_ADDR + ":" + MULTICAST_PORT,
            "Man:\"ssdp:discover\"",
            "MX:5",
            "ST:" + NT_VIVO,
            "deviceId:" + (deviceId == null ? "vivo-connect-android" : deviceId),
            "openId:",
            "Service:com.vivo.share.CONNECT_PC",
            "",
            "") + "\r\n";
    }

    public static final class Device {
        public final String ip;
        public final String deviceId;
        public final String deviceName;
        public final String deviceType;
        public final String account;
        public final Map<String, String> headers;

        public Device(String ip, String deviceId, String deviceName, String deviceType,
                      String account, Map<String, String> headers) {
            this.ip = ip;
            this.deviceId = deviceId;
            this.deviceName = deviceName;
            this.deviceType = deviceType;
            this.account = account;
            this.headers = headers;
        }
    }

    /** Parse a NOTIFY / HTTP response datagram; returns null for unrelated or M-SEARCH packets. */
    public static Device parsePacket(String rawText, String sourceIp) {
        if (rawText == null) return null;
        String trimmed = rawText.trim();
        if (trimmed.isEmpty() || trimmed.toUpperCase(Locale.ROOT).startsWith("M-SEARCH")) return null;
        String[] lines = trimmed.split("\\r?\\n");
        String start = lines[0].toUpperCase(Locale.ROOT);
        if (!(start.startsWith("NOTIFY") || start.startsWith("RESPONSE") || start.startsWith("HTTP/1."))) return null;

        Map<String, String> h = new LinkedHashMap<>();
        for (int i = 1; i < lines.length; i++) {
            int idx = lines[i].indexOf(':');
            if (idx > 0) {
                h.put(lines[i].substring(0, idx).trim().toLowerCase(Locale.ROOT),
                      lines[i].substring(idx + 1).trim());
            }
        }
        String nt = h.get("nt");
        String st = h.get("st");
        String usn = h.get("usn");
        String compat = h.get("compatgsonstr");
        String service = h.get("service");
        // Old phone firmware answers with header-style fields only (native
        // SSDPSocket::parserOldResponseData): deviceName/account/openId/
        // pcCustomizedData/deviceId/deviceType, no NT/ST/USN/Service.
        boolean oldFormat = h.get("deviceid") != null && (h.get("devicename") != null
            || h.get("devicetype") != null || h.get("account") != null
            || h.get("openid") != null || h.get("pccustomizeddata") != null);
        boolean isVivo = (nt != null && nt.contains(NT_VIVO))
            || (st != null && st.contains(NT_VIVO))
            || (usn != null && usn.toUpperCase(Locale.ROOT).contains(USN_VIVO))
            || compat != null
            || (service != null && service.contains("com.vivo"))
            || oldFormat;
        if (!isVivo) return null;

        Map<String, Object> extra = null;
        if (compat != null) {
            try { extra = Json.parseObject(compat); } catch (Exception ignored) { extra = null; }
        }
        String deviceId = (extra != null && (extra.get("deviceId") != null || extra.get("bleId") != null))
            ? String.valueOf(extra.get("deviceId") != null ? extra.get("deviceId") : extra.get("bleId"))
            : h.getOrDefault("deviceid", sourceIp == null ? "" : sourceIp);
        String deviceName = (extra != null && (extra.get("deviceName") != null || extra.get("marketName") != null || extra.get("model") != null))
            ? String.valueOf(extra.get("deviceName") != null ? extra.get("deviceName")
                : extra.get("marketName") != null ? extra.get("marketName") : extra.get("model"))
            : h.getOrDefault("devicename", "vivo (" + sourceIp + ")");
        String deviceType = "phone";
        String rawType = (extra != null && extra.get("deviceType") != null)
            ? String.valueOf(extra.get("deviceType")) : h.get("devicetype");
        if (rawType != null && ("2".equals(rawType) || "pad".equalsIgnoreCase(rawType))) {
            deviceType = "pad";
        }
        String account = (extra != null && extra.get("account") != null)
            ? String.valueOf(extra.get("account"))
            : h.get("account") != null ? h.get("account") : h.getOrDefault("openid", "");
        return new Device(sourceIp == null ? "" : sourceIp, deviceId, deviceName, deviceType, account, h);
    }
}
