package com.vivoconnect.android.protocol;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Port 10380 three-step handshake messages.
 * Adapted from the documented protocol in HanTangQWQ/vivo-connect-A-lightweight-client-for-vivo-Office-Kit
 * (docs/protocol.md section 1.4, src/vivo-connector.js lines 565-731; MIT license).
 */
public final class HandshakeMessages {
    public static final String SUITE_VERSION = "7.0.6";
    public static final int CONN_BASE_VERSION_CODE = 1155;
    public static final int PC_SUITE_VERSION_CODE = 70007;
    public static final String WS_SUBPROTOCOL = "v1.hc.vivo.com.cn";
    public static final String HTTP_VERSION_HEADER = "X-ES-HTTP-VERSION";
    /** Reference: '1' for non-macOS (win32/linux), '2' for darwin. Android uses '1'. */
    public static final String PC_SYSTEM_TYPE_ANDROID = "1";
    /**
     * The LAN service identifies the peer as a PC client; report the tested desktop
     * platform string rather than "android", which the phone may treat as a mobile peer.
     */
    public static final String PC_OS_TYPE = "win32";
    /** Match a desktop Windows release string sent by the reference Node client. */
    public static final String PC_OS_VERSION_DESKTOP = "10.0.19045";

    private HandshakeMessages() {}

    /** Headers for POST /version (vivo-connector.js:586-590). */
    public static Map<String, String> commonHeaders(String connectToken) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("version", SUITE_VERSION);
        h.put("newToken", connectToken);
        h.put(HTTP_VERSION_HEADER, "1");
        h.put("Connection", "keep-alive");
        return h;
    }

    /** Headers for POST /base-info: no `version` header (vivo-connector.js:687-692). */
    public static Map<String, String> baseInfoHeaders(String connectToken) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("newToken", connectToken);
        h.put(HTTP_VERSION_HEADER, "1");
        h.put("Connection", "keep-alive");
        return h;
    }

    public static String buildVersionBody(String pcDeviceId, String connectionId, String token,
                                          String pcOsType, String pcOsVersion, long timestamp) {
        return Json.obj(
            "version", SUITE_VERSION,
            "connBaseVersionCode", CONN_BASE_VERSION_CODE,
            "pcSuiteVersionCode", PC_SUITE_VERSION_CODE,
            "timestamp", timestamp,
            "connectionId", connectionId,
            "pcDeviceId", pcDeviceId,
            "isAutoConnect", false,
            "token", token,
            "isOversea", false,
            "pcOsType", pcOsType,
            "pcOsVersion", pcOsVersion
        );
    }

    public static String buildBaseInfoBody(String pcName, String pcDeviceId, String pcBleId,
                                           String openid, String token, String pcSystemType) {
        boolean isLogin = openid != null && !openid.isEmpty();
        return Json.obj(
            "pc_name", pcName,
            "pcDeviceId", pcDeviceId,
            "isLogin", isLogin,
            "openid", openid == null ? "" : openid,
            "pcLoginAccount", "",
            "isAutoConnect", false,
            "pcSystemType", pcSystemType,
            "isSupVdfs", false,
            "token", token,
            "isPcOsSupportExtScreen", true,
            "pcBleId", pcBleId == null || pcBleId.isEmpty() ? pcDeviceId : pcBleId,
            "deviceAvatarUri", ""
        );
    }

    public static String heartbeatJson() {
        return "{\"state\":\"normal\"}";
    }

    /** Extract code/data from a 10380 JSON response; returns null on malformed input. */
    public static Map<String, Object> parseResponse(String body) {
        return Json.parseObject(body);
    }

    public static String responseCode(Map<String, Object> response) {
        if (response == null) return null;
        return Json.str(response, "code");
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> responseData(Map<String, Object> response) {
        if (response == null) return null;
        Object d = response.get("data");
        return d instanceof Map ? (Map<String, Object>) d : null;
    }
}
