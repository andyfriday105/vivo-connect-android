package com.vivoconnect.android.protocol;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Port 10381 screen-mirror framing and control-message builders.
 *
 * Protocol source (MIT, HanTangQWQ/vivo-connect-A-lightweight-client-for-vivo-Office-Kit):
 *   src/web-mirror.js lines 41-82 (extractAnnexBPayload), 292-335 (WS connect),
 *   897-922 (SCREEN_START), 1315-1335 & 1723-1837 (control messages),
 *   public/mirror.html lines 1150-1156, 2268-2290, 2328-2408, 2429-2442, 2572-2594,
 *   docs/protocol.md lines 94-98, 114-117.
 *
 * Re-implemented from the documented wire format in Java; no code is copied verbatim.
 */
public final class MirrorProtocol {
    public static final int MOUSE_DOWN = 0;
    public static final int MOUSE_UP = 1;
    public static final int MOUSE_MOVE = 2;

    public static final int KEYCODE_HOME = 3;
    public static final int KEYCODE_BACK = 4;
    public static final int KEYCODE_DPAD_UP = 19;
    public static final int KEYCODE_DPAD_DOWN = 20;
    public static final int KEYCODE_DPAD_LEFT = 21;
    public static final int KEYCODE_DPAD_RIGHT = 22;
    public static final int KEYCODE_VOLUME_UP = 24;
    public static final int KEYCODE_VOLUME_DOWN = 25;
    public static final int KEYCODE_POWER = 26;
    public static final int KEYCODE_ENTER = 66;
    public static final int KEYCODE_RECENTS = 187;

    public static final String CODEC_AVC = "video/avc";
    public static final String CODEC_HEVC = "video/hevc";
    public static final String ORI_DEFAULT = "default";
    public static final String ORI_LEFT = "left";
    public static final String ORI_RIGHT = "right";

    private MirrorProtocol() {}

    private static String tagged(String prefix, String json) {
        return prefix + ":" + json;
    }

    /** SCREEN_START text message sent on /mirror/screen right after WS upgrade. */
    public static String buildScreenStart(int imageQuality, int maxSize, int fps,
                                          boolean screenPrivacy, String winId) {
        String body = Json.obj(
            "app_package_name", "mirror",
            "device_type", 1,
            "first_file_open", true,
            "frame_with_time", true,
            "hardware_decode_support", Json.raw(Json.obj("h264MP", false)),
            "image_quality", imageQuality,
            "max_size", maxSize,
            "mime_type", CODEC_AVC,
            "mime_type2", Json.raw(Json.arr(Arrays.asList("h264MP", "h264BP"))),
            "mirror_type", 0,
            "msg_send_key_mode", "0",
            "need_open_file", true,
            "no_audio", true,
            "pc_version", "703",
            "refresh_rate", fps,
            "screenOffMirroringEnabled", false,
            "screenPrivacy", screenPrivacy, // JSON boolean in SCREEN_START
            "show_touch_spot", false,
            "split_frame", false,
            "support_drag", true,
            "video_height", 800,
            "video_width", 360,
            "winId", winId == null ? "41" : winId
        );
        return tagged("SCREEN_START", body);
    }

    /** MOUSE_EVENT: action 0=down, 2=move, 1=up; buttons 1 while pressed, 0 on release. */
    public static String buildMouseEvent(int action, int buttons, int id,
                                         int pointX, int pointY, int screenW, int screenH, int sessionId) {
        return tagged("MOUSE_EVENT", Json.obj(
            "action", action,
            "buttons", buttons,
            "id", id,
            "position", Json.raw(Json.obj(
                "point_x", pointX,
                "point_y", pointY,
                "screen_width", screenW,
                "screen_height", screenH
            )),
            "sessionId", sessionId
        ));
    }

    public static String buildScrollEvent(int hscroll, int vscroll, int wheelRatio,
                                          int pointX, int pointY, int screenW, int screenH, int sessionId) {
        return tagged("SCROLL_EVENT", Json.obj(
            "hscroll", hscroll,
            "vscroll", vscroll,
            "wheel_ratio", wheelRatio,
            "position", Json.raw(Json.obj(
                "point_x", pointX,
                "point_y", pointY,
                "screen_width", screenW,
                "screen_height", screenH
            )),
            "sessionId", sessionId
        ));
    }

    /** KEYCODE_EVENT: action 0=down, 1=up (Android keycodes, e.g. 4=BACK, 3=HOME, 187=RECENTS). */
    public static String buildKeycodeEvent(int action, int keycode, int metastate, int sessionId) {
        return tagged("KEYCODE_EVENT", Json.obj(
            "action", action,
            "keycode", keycode,
            "metastate", metastate,
            "sessionId", sessionId
        ));
    }

    public static String buildTextEvent(String text, int sessionId) {
        return tagged("TEXT_EVENT", Json.obj(
            "newCursorPosition", 1,
            "textEventType", 0,
            "text", text,
            "sessionId", sessionId
        ));
    }

    public static String buildResolutionSettings(int pixels, int sessionId) {
        return tagged("RESOLUTION_SETTINGS", Json.obj("pixels", pixels, "sessionId", sessionId));
    }

    /** Runtime privacy toggle: string "true"/"false" (unlike SCREEN_START boolean!). */
    public static String buildPcMirrorConfig(boolean screenPrivacy, int sessionId) {
        return tagged("PC_MIRROR_CONFIG", Json.obj(
            "screenPrivacy", screenPrivacy ? "true" : "false",
            "sessionId", sessionId
        ));
    }

    public static String buildPhoneScreenshot(int sessionId) {
        return tagged("PHONE_SCREENSHOT", Json.obj("sessionId", sessionId));
    }

    /** Viewer-side keyframe request (best effort; not confirmed for phone /mirror/control). */
    public static String buildRequestKeyframe() {
        return Json.obj("type", "request_keyframe");
    }

    public static Map<String, Object> parseDeviceInfo(String text) {
        if (text == null || !text.startsWith("DEVICE_INFO:")) return null;
        return Json.parseObject(text.substring("DEVICE_INFO:".length()).trim());
    }

    public static String[] splitTag(String text) {
        if (text == null) return null;
        int idx = text.indexOf(':');
        if (idx <= 0) return null;
        return new String[]{text.substring(0, idx), text.substring(idx + 1).trim()};
    }

    // ------------------------------------------------------------------
    // Video frame extraction (adapted conceptually from extractAnnexBPayload)
    // ------------------------------------------------------------------

    public static boolean isStartCode(byte[] b, int i, boolean fourByte) {
        if (b == null) return false;
        if (fourByte) {
            return i >= 0 && i + 3 < b.length && b[i] == 0 && b[i + 1] == 0 && b[i + 2] == 0 && b[i + 3] == 1;
        }
        return i >= 0 && i + 2 < b.length && b[i] == 0 && b[i + 1] == 0 && b[i + 2] == 1;
    }

    public static int findStartCode(byte[] b, int from, int maxOffset, boolean prefer4Byte) {
        if (b == null) return -1;
        int end = Math.min(b.length - 3, maxOffset);
        for (int i = Math.max(0, from); i <= end; i++) {
            if (isStartCode(b, i, true)) return i;
            if (!prefer4Byte && isStartCode(b, i, false)) return i;
        }
        if (prefer4Byte) {
            for (int i = Math.max(0, from); i <= end; i++) {
                if (isStartCode(b, i, false)) return i;
            }
        }
        return -1;
    }

    /**
     * Strip framing before the first H.264/H.265 Annex-B start code.
     * Observed wire formats: "FRAME:" (6B) + optional 8B timestamp + optional 2B meta + Annex-B,
     * or a short binary header (<=64B) directly followed by Annex-B.
     */
    public static byte[] extractAnnexBPayload(byte[] buf) {
        if (buf == null || buf.length < 4) return null;
        if (buf.length >= 6 && new String(buf, 0, 6, java.nio.charset.StandardCharsets.ISO_8859_1).equals("FRAME:")) {
            if (buf.length > 10 && isStartCode(buf, 6, true)) return Arrays.copyOfRange(buf, 6, buf.length);
            if (buf.length > 20 && (isStartCode(buf, 16, true) || isStartCode(buf, 16, false))) {
                return Arrays.copyOfRange(buf, 16, buf.length);
            }
            if (buf.length > 18 && (isStartCode(buf, 14, true) || isStartCode(buf, 14, false))) {
                return Arrays.copyOfRange(buf, 14, buf.length);
            }
            int idx4 = findStartCode(buf, 6, buf.length - 4, true);
            if (idx4 >= 0) return Arrays.copyOfRange(buf, idx4, buf.length);
            int idx3 = findStartCode(buf, 16, buf.length - 3, false);
            if (idx3 >= 0) return Arrays.copyOfRange(buf, idx3, buf.length);
            return buf.length > 16 ? Arrays.copyOfRange(buf, 16, buf.length) : null;
        }
        int idx4 = findStartCode(buf, 0, Math.min(64, buf.length - 3), true);
        if (idx4 >= 0) return Arrays.copyOfRange(buf, idx4, buf.length);
        return null;
    }

    public static final class NalUnit {
        public final int type;
        public final byte[] data;

        public NalUnit(int type, byte[] data) {
            this.type = type;
            this.data = data;
        }
    }

    public static final class NaluInfo {
        public final List<NalUnit> units = new ArrayList<>();
        public byte[] sps;
        public byte[] pps;
        public byte[] vps;
        public boolean hasIdr;
        public boolean hasVcl;
        public String codec = CODEC_AVC;
    }

    /** Split an Annex-B byte array into NAL units and identify SPS/PPS/VPS/IDR. */
    public static NaluInfo parseNalus(byte[] annexB, String codecHint) {
        NaluInfo info = new NaluInfo();
        if (annexB == null || annexB.length < 4) return info;
        boolean hevcHint = CODEC_HEVC.equals(codecHint);
        int cur = findStartCode(annexB, 0, annexB.length - 3, true);
        if (cur < 0) cur = findStartCode(annexB, 0, annexB.length - 3, false);
        if (cur < 0) return info;
        while (cur >= 0 && cur + 2 < annexB.length) {
            int headerLen = isStartCode(annexB, cur, true) ? 4 : 3;
            int start = cur + headerLen;
            int next = findStartCode(annexB, start, annexB.length - 3, true);
            if (next < 0) next = findStartCode(annexB, start, annexB.length - 3, false);
            int end = next < 0 ? annexB.length : next;
            while (end > start && annexB[end - 1] == 0) end--;
            if (end > start) {
                byte[] nal = Arrays.copyOfRange(annexB, start, end);
                int h264Type = nal[0] & 0x1f;
                int hevcType = (nal[0] >> 1) & 0x3f;
                boolean hevc = hevcHint || CODEC_HEVC.equals(info.codec);
                if (hevcType == 32 || hevcType == 33 || hevcType == 34) hevc = true;
                int type = hevc ? hevcType : h264Type;
                info.units.add(new NalUnit(type, nal));
                if (hevc) {
                    info.codec = CODEC_HEVC;
                    if (type == 32) info.vps = nal;
                    else if (type == 33) info.sps = nal;
                    else if (type == 34) info.pps = nal;
                    else if (type == 19 || type == 20) info.hasIdr = true;
                    if (type >= 19 && type <= 21) info.hasVcl = true;
                } else {
                    info.codec = CODEC_AVC;
                    if (type == 7) info.sps = nal;
                    else if (type == 8) info.pps = nal;
                    else if (type == 5) info.hasIdr = true;
                    if (type >= 1 && type <= 5) info.hasVcl = true;
                }
            }
            cur = next;
        }
        return info;
    }

    /** AVCDecoderConfigurationRecord (avcC) for MediaCodec KEY_CSD_AVC. */
    public static byte[] buildAvcC(byte[] sps, byte[] pps) {
        if (sps == null || pps == null || sps.length < 4 || pps.length < 1) return null;
        ByteArrayOutputStream out = new ByteArrayOutputStream(sps.length + pps.length + 11);
        out.write(1);                 // configurationVersion
        out.write(sps[1] & 0xff);     // AVCProfileIndication
        out.write(sps[2] & 0xff);     // profile_compatibility
        out.write(sps[3] & 0xff);     // AVCLevelIndication
        out.write(0xff);              // 6 reserved bits = 1, lengthSizeMinusOne = 3 (4-byte NAL len)
        out.write(0xe1);              // 3 reserved bits = 1, numOfSequenceParameterSets = 1
        out.write((sps.length >>> 8) & 0xff);
        out.write(sps.length & 0xff);
        out.write(sps, 0, sps.length);
        out.write(1);                 // numOfPictureParameterSets = 1
        out.write((pps.length >>> 8) & 0xff);
        out.write(pps.length & 0xff);
        out.write(pps, 0, pps.length);
        return out.toByteArray();
    }

    /** Minimal HEVCDecoderConfigurationRecord (hvcC) for MediaCodec KEY_CSD_HEVC. */
    public static byte[] buildHvcC(byte[] vps, byte[] sps, byte[] pps) {
        if (vps == null || sps == null || pps == null || sps.length < 7) return null;
        ByteArrayOutputStream out = new ByteArrayOutputStream(vps.length + sps.length + pps.length + 32);
        out.write(1);
        out.write(sps[1] & 0xff);     // profileSpace/tier/profileIdc (approximate from SPS)
        out.write(sps[2] & 0xff);     // general_profile_compatibility_flags
        out.write(sps[3] & 0xff);
        out.write(sps[4] & 0xff);
        out.write(sps[5] & 0xff);
        out.write(0); out.write(0); out.write(0); out.write(0); out.write(0); out.write(0); // constraints
        out.write(sps[6] & 0x1f);     // general_level_idc
        out.write(0x00); out.write(0x0f); // min_spatial_segmentation
        out.write(0);                 // parallelismType
        out.write(1);                 // chroma_format_idc = 1 (4:2:0)
        out.write(0);                 // bit_depth_luma_minus8
        out.write(0);                 // bit_depth_chroma_minus8
        out.write(0);                 // avgFrameRate
        out.write(0x4f);              // constFrameRate=1, numTemporalLayers=1, temporalIdNested=1, lengthSizeMinusOne=3
        out.write(3);                 // numOfArrays = VPS, SPS, PPS
        writeHvcArray(out, 32, vps);
        writeHvcArray(out, 33, sps);
        writeHvcArray(out, 34, pps);
        return out.toByteArray();
    }

    private static void writeHvcArray(ByteArrayOutputStream out, int nalType, byte[] nal) {
        out.write(nalType & 0x3f); // completeness=1, reserved=0, nal_unit_type
        out.write(0);
        out.write(1);              // numNalus = 1
        out.write((nal.length >>> 8) & 0xff);
        out.write(nal.length & 0xff);
        out.write(nal, 0, nal.length);
    }

    /** Normalized orientation transform, mirrors mapNormalizedOrientationCoords(). */
    public static double[] mapNormalizedOrientationCoords(double relX, double relY, String mode) {
        double rx = Math.max(0.0, Math.min(1.0, relX));
        double ry = Math.max(0.0, Math.min(1.0, relY));
        if (ORI_LEFT.equals(mode)) return new double[]{1.0 - ry, rx};
        if (ORI_RIGHT.equals(mode)) return new double[]{ry, 1.0 - rx};
        return new double[]{rx, ry};
    }

    /**
     * Convert a normalized touch on the displayed mirror surface into vivo screen coordinates.
     * Returns {point_x, point_y, screen_width, screen_height} (mirror.html:2268-2290).
     */
    public static int[] mapToDeviceCoords(double relX, double relY,
                                          int frameW, int frameH,
                                          int deviceW, int deviceH,
                                          String orientationMode) {
        double[] m = mapNormalizedOrientationCoords(relX, relY, orientationMode);
        int srcW = frameW > 0 ? frameW : 1260;
        int srcH = frameH > 0 ? frameH : 2800;
        int w = deviceW > 0 ? deviceW : srcW;
        int h = deviceH > 0 ? deviceH : srcH;
        boolean frameLandscape = srcW > srcH;
        boolean deviceLandscape = w > h;
        if (frameLandscape != deviceLandscape) {
            int t = w; w = h; h = t;
        }
        int px = (int) Math.round(m[0] * w);
        int py = (int) Math.round(m[1] * h);
        return new int[]{px, py, w, h};
    }

    /** Convenience: one mouse action at the given normalized coordinates. */
    public static String buildTouchAction(int action, double relX, double relY,
                                          int frameW, int frameH,
                                          int deviceW, int deviceH,
                                          String orientationMode, int sessionId) {
        int[] p = mapToDeviceCoords(relX, relY, frameW, frameH, deviceW, deviceH, orientationMode);
        return buildMouseEvent(action, action == MOUSE_UP ? 0 : 1, 0, p[0], p[1], p[2], p[3], sessionId);
    }

    public static String tapKeycode(int keycode, int sessionId) {
        return buildKeycodeEvent(0, keycode, 0, sessionId) + "\n" + buildKeycodeEvent(1, keycode, 0, sessionId);
    }

    /** Parse DEVICE_INFO / status text payloads for width/height/sessionId. */
    public static Map<String, Object> parseInfoJson(String text) {
        if (text == null) return new LinkedHashMap<>();
        int colon = text.indexOf(':');
        String candidate = colon > 0 ? text.substring(colon + 1).trim() : text.trim();
        Map<String, Object> m = Json.parseObject(candidate);
        return m == null ? new LinkedHashMap<>() : m;
    }
}
