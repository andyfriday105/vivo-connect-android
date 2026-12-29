package com.vivoconnect.android.protocol;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/** Pure-JVM unit tests for protocol builders, frame parsing, coordinate mapping and SSDP. */
public class ProtocolTest {
    private static byte[] start(int n) {
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) b[i] = (byte) (0x20 + i);
        return b;
    }

    private static byte[] concat(byte[]... parts) {
        int len = 0;
        for (byte[] p : parts) len += p.length;
        byte[] out = new byte[len];
        int o = 0;
        for (byte[] p : parts) { System.arraycopy(p, 0, out, o, p.length); o += p.length; }
        return out;
    }

    @Test public void connectTokenIsSha256Hex64() {
        String expected = ProtocolUtil.sha256Hex("192.168.1.5Ab12");
        assertEquals(expected, ProtocolUtil.computeConnectToken("192.168.1.5", "Ab12"));
        assertEquals(64, expected.length());
        assertTrue(expected.matches("[0-9a-f]{64}"));
    }

    @Test public void connectTokenRandomAlnumLength4() {
        String tok = ProtocolUtil.generateConnectToken("10.0.0.8");
        assertEquals(64, tok.length());
        assertTrue(tok.matches("[0-9a-f]{64}"));
    }

    @Test public void ipv4ValidationAndCleaning() {
        assertTrue(ProtocolUtil.isValidIpv4("192.168.1.23"));
        assertFalse(ProtocolUtil.isValidIpv4("192.168.1.256"));
        assertFalse(ProtocolUtil.isValidIpv4("vivo.local"));
        assertEquals("192.168.6.215", ProtocolUtil.cleanIp("192.168.6.215,"));
        assertEquals("10.0.0.2", ProtocolUtil.cleanIp("http://10.0.0.2:10380/"));
    }

    @Test public void businessErrorHints() {
        assertTrue(ProtocolUtil.explainBusinessCode("0016", "").contains("允许"));
        assertTrue(ProtocolUtil.explainBusinessCode("0007", "").contains("锁屏"));
        assertTrue(ProtocolUtil.explainBusinessCode("9999", "fallback").contains("fallback"));
    }

    @Test public void versionBodyHasRequiredFields() {
        String body = HandshakeMessages.buildVersionBody("PCID", "CONN", "TOK", "android", "14", 123456L);
        Map<String, Object> m = Json.parseObject(body);
        assertEquals("7.0.6", Json.str(m, "version"));
        assertEquals(1155, ((Number) m.get("connBaseVersionCode")).intValue());
        assertEquals("TOK", Json.str(m, "token"));
        assertEquals("PCID", Json.str(m, "pcDeviceId"));
        assertEquals("android", Json.str(m, "pcOsType"));
        assertEquals(false, m.get("isAutoConnect"));
    }

    @Test public void baseInfoBodyAndHeaders() {
        String body = HandshakeMessages.buildBaseInfoBody("my-phone", "PCID", "BLEID", "", "TOK", 2);
        Map<String, Object> m = Json.parseObject(body);
        assertEquals("my-phone", Json.str(m, "pc_name"));
        assertEquals("BLEID", Json.str(m, "pcBleId"));
        assertEquals(false, m.get("isLogin"));
        assertEquals("TOK", Json.str(m, "token"));
        Map<String, String> h = HandshakeMessages.commonHeaders("TOK");
        assertEquals("TOK", h.get("newToken"));
        assertEquals("1", h.get("X-ES-HTTP-VERSION"));
        assertEquals("{\"state\":\"normal\"}", HandshakeMessages.heartbeatJson());
    }

    @Test public void screenStartFieldsAndBooleanPrivacy() {
        String msg = MirrorProtocol.buildScreenStart(2, 2336, 60, true, "41");
        assertTrue(msg.startsWith("SCREEN_START:"));
        Map<String, Object> m = Json.parseObject(msg.substring("SCREEN_START:".length()));
        assertEquals("mirror", Json.str(m, "app_package_name"));
        assertEquals("video/avc", Json.str(m, "mime_type"));
        assertEquals(Boolean.TRUE, m.get("screenPrivacy"));
        assertEquals(Boolean.TRUE, m.get("frame_with_time"));
        assertEquals(Boolean.TRUE, m.get("need_open_file"));
        assertEquals(Boolean.TRUE, m.get("no_audio"));
        assertEquals("41", Json.str(m, "winId"));
        assertEquals(60, ((Number) m.get("refresh_rate")).intValue());
        @SuppressWarnings("unchecked") List<Object> mime2 = (List<Object>) m.get("mime_type2");
        assertEquals(Arrays.asList("h264MP", "h264BP"), mime2);
        @SuppressWarnings("unchecked") Map<String, Object> hw = (Map<String, Object>) m.get("hardware_decode_support");
        assertEquals(Boolean.FALSE, hw.get("h264MP"));
    }

    @Test public void pcMirrorConfigUsesStringPrivacy() {
        String msg = MirrorProtocol.buildPcMirrorConfig(true, 7);
        assertTrue(msg.startsWith("PC_MIRROR_CONFIG:"));
        Map<String, Object> m = Json.parseObject(msg.substring("PC_MIRROR_CONFIG:".length()));
        assertEquals("true", Json.str(m, "screenPrivacy"));
        assertEquals(7, ((Number) m.get("sessionId")).intValue());
        String off = MirrorProtocol.buildPcMirrorConfig(false, 7);
        assertEquals("false", Json.str(Json.parseObject(off.substring("PC_MIRROR_CONFIG:".length())), "screenPrivacy"));
    }

    @Test public void mouseEventDownMoveUpCoordinates() {
        String down = MirrorProtocol.buildMouseEvent(0, 1, 0, 100, 200, 1260, 2800, 5);
        assertTrue(down.startsWith("MOUSE_EVENT:"));
        Map<String, Object> m = Json.parseObject(down.substring("MOUSE_EVENT:".length()));
        assertEquals(0, ((Number) m.get("action")).intValue());
        assertEquals(1, ((Number) m.get("buttons")).intValue());
        assertEquals(5, ((Number) m.get("sessionId")).intValue());
        @SuppressWarnings("unchecked") Map<String, Object> pos = (Map<String, Object>) m.get("position");
        assertEquals(100, ((Number) pos.get("point_x")).intValue());
        assertEquals(200, ((Number) pos.get("point_y")).intValue());
        assertEquals(1260, ((Number) pos.get("screen_width")).intValue());
        assertEquals(2800, ((Number) pos.get("screen_height")).intValue());
        Map<String, Object> up = Json.parseObject(
            MirrorProtocol.buildMouseEvent(1, 0, 0, 101, 201, 1260, 2800, 5).substring("MOUSE_EVENT:".length()));
        assertEquals(1, ((Number) up.get("action")).intValue());
        assertEquals(0, ((Number) up.get("buttons")).intValue());
    }

    @Test public void keycodeAndOtherControlMessages() {
        String k = MirrorProtocol.buildKeycodeEvent(0, MirrorProtocol.KEYCODE_BACK, 0, 3);
        assertTrue(k.startsWith("KEYCODE_EVENT:"));
        Map<String, Object> m = Json.parseObject(k.substring("KEYCODE_EVENT:".length()));
        assertEquals(0, ((Number) m.get("action")).intValue());
        assertEquals(4, ((Number) m.get("keycode")).intValue());
        assertEquals(3, ((Number) m.get("sessionId")).intValue());
        assertTrue(MirrorProtocol.tapKeycode(MirrorProtocol.KEYCODE_HOME, 3)
            .contains("\"keycode\":3"));
        assertTrue(MirrorProtocol.buildScrollEvent(0, -3, 1, 10, 20, 1260, 2800, 3).startsWith("SCROLL_EVENT:"));
        assertTrue(MirrorProtocol.buildTextEvent("你好", 3).contains("\"text\":\"你好\""));
        assertTrue(MirrorProtocol.buildResolutionSettings(2, 3).startsWith("RESOLUTION_SETTINGS:"));
        assertTrue(MirrorProtocol.buildPhoneScreenshot(3).startsWith("PHONE_SCREENSHOT:"));
    }

    @Test public void extractAnnexBHandlesFramePrefixAndRaw() {
        byte[] annex = concat(new byte[]{0,0,0,1, 0x67, 0x42, 0x00, 0x1e}, new byte[]{0,0,1, 0x65, (byte)0x88});
        byte[] framed = concat("FRAME:".getBytes(StandardCharsets.ISO_8859_1),
            new byte[]{0,0,1,90, 0,0,0,10, 0x12,0x34}, annex);
        assertArrayEquals(annex, MirrorProtocol.extractAnnexBPayload(framed));
        assertArrayEquals(annex, MirrorProtocol.extractAnnexBPayload(annex));
        assertNull(MirrorProtocol.extractAnnexBPayload(new byte[]{1,2,3,4,5,6,7,8}));
    }

    @Test public void parseH264NalusFindsSpsPpsIdr() {
        byte[] annex = concat(
            new byte[]{0,0,0,1, 0x67, 0x42, (byte)0xc0, 0x1e},
            new byte[]{0,0,0,1, 0x68, (byte)0xce, 0x38, (byte)0x80},
            new byte[]{0,0,0,1, 0x65, (byte)0x88, (byte)0x84, 0x21});
        MirrorProtocol.NaluInfo info = MirrorProtocol.parseNalus(annex, MirrorProtocol.CODEC_AVC);
        assertEquals(3, info.units.size());
        assertEquals(7, info.units.get(0).type);
        assertEquals(8, info.units.get(1).type);
        assertEquals(5, info.units.get(2).type);
        assertNotNull(info.sps);
        assertNotNull(info.pps);
        assertTrue(info.hasIdr);
        assertTrue(info.hasVcl);
        assertEquals(MirrorProtocol.CODEC_AVC, info.codec);
    }

    @Test public void parseHevcNalusDetectsVpsSpsPps() {
        byte[] annex = concat(
            new byte[]{0,0,0,1, 0x40, 0x01, 0x0c, 0x01}, // VPS nal_unit_type=32
            new byte[]{0,0,0,1, 0x42, 0x01, 0x01, 0x01, 0x60, 0x00, 0x00, 0x03, (byte)0x90, 0x00, 0x00, 0x03, 0x00, 0x00, 0x03, 0x00, 0x00, 0x03, 0x00, 0x78, (byte)0x95, (byte)0x98, 0x09},
            new byte[]{0,0,0,1, 0x44, 0x01, (byte)0xc0, 0x72, (byte)0xb6, 0x62, 0x40}, // PPS=34
            new byte[]{0,0,0,1, 0x26, 0x01, (byte)0xae, 0x00}); // IDR_W_RADL=19
        MirrorProtocol.NaluInfo info = MirrorProtocol.parseNalus(annex, null);
        assertEquals(MirrorProtocol.CODEC_HEVC, info.codec);
        assertNotNull(info.vps);
        assertNotNull(info.sps);
        assertNotNull(info.pps);
        assertTrue(info.hasIdr);
        assertNotNull(MirrorProtocol.buildHvcC(info.vps, info.sps, info.pps));
    }

    @Test public void buildAvcCContainsSpsAndPps() {
        byte[] sps = {(byte)0x67, 0x42, (byte)0xc0, 0x1e};
        byte[] pps = {(byte)0x68, (byte)0xce, 0x38, (byte)0x80};
        byte[] csd = MirrorProtocol.buildAvcC(sps, pps);
        assertNotNull(csd);
        assertEquals(1, csd[0]);
        assertEquals(0x42, csd[1] & 0xff);
        assertEquals(0xc0, csd[2] & 0xff);
        assertEquals(0x1e, csd[3] & 0xff);
        assertEquals(0xff, csd[4] & 0xff);
        assertEquals(0xe1, csd[5] & 0xff);
        assertEquals(4, ((csd[6] & 0xff) << 8) | (csd[7] & 0xff));
        assertArrayEquals(sps, Arrays.copyOfRange(csd, 8, 12));
        assertEquals(1, csd[12] & 0xff);
        assertArrayEquals(pps, Arrays.copyOfRange(csd, 15, 19));
    }

    @Test public void coordinateMappingPortraitAndRotation() {
        int[] p = MirrorProtocol.mapToDeviceCoords(0.25, 0.5, 720, 1600, 1260, 2800, "default");
        assertArrayEquals(new int[]{315, 1400, 1260, 2800}, p);
        double[] left = MirrorProtocol.mapNormalizedOrientationCoords(0.2, 0.8, "left");
        assertEquals(0.2, left[0], 0.0001);
        assertEquals(0.2, left[1], 0.0001);
        double[] right = MirrorProtocol.mapNormalizedOrientationCoords(0.2, 0.8, "right");
        assertEquals(0.8, right[0], 0.0001);
        assertEquals(0.8, right[1], 0.0001);
        // Frame landscape but device portrait => swap device W/H (mirror.html:2277-2283)
        int[] swapped = MirrorProtocol.mapToDeviceCoords(1.0, 1.0, 1600, 720, 1260, 2800, "default");
        assertArrayEquals(new int[]{2800, 1260, 2800, 1260}, swapped);
    }

    @Test public void touchActionBuildsExpectedPoint() {
        String msg = MirrorProtocol.buildTouchAction(0, 0.5, 0.25,
            720, 1280, 1080, 2400, MirrorProtocol.ORI_DEFAULT, 9);
        Map<String, Object> m = Json.parseObject(msg.substring("MOUSE_EVENT:".length()));
        @SuppressWarnings("unchecked") Map<String, Object> pos = (Map<String, Object>) m.get("position");
        assertEquals(540, ((Number) pos.get("point_x")).intValue());
        assertEquals(600, ((Number) pos.get("point_y")).intValue());
        assertEquals(9, ((Number) m.get("sessionId")).intValue());
    }

    @Test public void ssdpSearchPacketAndParseNotify() {
        String req = SsdpProtocol.buildSearchPacket("DEV-1");
        assertTrue(req.startsWith("M-SEARCH * HTTP/1.1\r\n"));
        assertTrue(req.contains("ST:vivo_connect"));
        assertTrue(req.contains("deviceId:DEV-1"));
        assertTrue(req.contains("Service:com.vivo.share.CONNECT_PC"));
        assertNull(SsdpProtocol.parsePacket(req, "192.168.1.9"));

        String notify = "NOTIFY * HTTP/1.1\r\nNT:vivo_connect\r\nUSN:00000837-0000-1000-8000-00805F9B34FB\r\n"
            + "devicename:Vivo X200\r\nCOMPATGSONSTR:{\"deviceId\":\"abc\",\"deviceName\":\"Vivo X200\",\"deviceType\":1}\r\n\r\n";
        SsdpProtocol.Device d = SsdpProtocol.parsePacket(notify, "192.168.1.42");
        assertNotNull(d);
        assertEquals("192.168.1.42", d.ip);
        assertEquals("abc", d.deviceId);
        assertEquals("Vivo X200", d.deviceName);
        assertEquals("phone", d.deviceType);
        assertNull(SsdpProtocol.parsePacket("NOTIFY * HTTP/1.1\r\nNT:upnp:rootdevice\r\n\r\n", "1.2.3.4"));
    }

    @Test public void webSocketFrameMaskingRoundTrip() {
        byte[] payload = "SCREEN_START:{}".getBytes(StandardCharsets.UTF_8);
        int mask = 0x12345678;
        byte[] frame = VivoWebSocket.buildClientFrame(VivoWebSocket.OP_TEXT, payload, mask);
        assertEquals((byte) 0x81, frame[0]);
        assertEquals((byte) (0x80 | payload.length), frame[1]);
        for (int i = 0; i < 4; i++) {
            assertEquals((byte) ((mask >>> (24 - 8 * i)) & 0xff), frame[2 + i]);
        }
        byte[] decoded = Arrays.copyOfRange(frame, 6, 6 + payload.length);
        for (int i = 0; i < decoded.length; i++) decoded[i] ^= (byte) ((mask >>> (24 - 8 * (i % 4))) & 0xff);
        assertArrayEquals(payload, decoded);
    }

    @Test public void webSocketFrameDecoderHandlesSplitAndFragmentation() {
        byte[] p1 = "DEVICE_INFO:".getBytes(StandardCharsets.UTF_8);
        byte[] p2 = "{\"video_width\":720}".getBytes(StandardCharsets.UTF_8);
        byte[] f1 = concat(new byte[]{(byte) 0x01, (byte) p1.length}, p1); // text, FIN=0
        byte[] f2 = concat(new byte[]{(byte) 0x80, (byte) p2.length}, p2); // continuation, FIN=1
        byte[] all = concat(f1, f2);
        VivoWebSocket.FrameDecoder dec = new VivoWebSocket.FrameDecoder();
        List<VivoWebSocket.Frame> frames = new java.util.ArrayList<>();
        for (int i = 0; i < all.length; i += 3) {
            frames.addAll(dec.feed(Arrays.copyOfRange(all, i, Math.min(i + 3, all.length))));
        }
        assertEquals(1, frames.size());
        assertEquals(VivoWebSocket.OP_TEXT, frames.get(0).opcode);
        assertEquals("DEVICE_INFO:{\"video_width\":720}", new String(frames.get(0).payload, StandardCharsets.UTF_8));
    }

    @Test public void webSocketFrameDecoderHandlesExtendedLengthAndPing() {
        byte[] payload = start(300);
        byte[] frame = new byte[4 + 300];
        frame[0] = (byte) 0x82;
        frame[1] = 126;
        frame[2] = (byte) (300 >>> 8);
        frame[3] = (byte) (300 & 0xff);
        System.arraycopy(payload, 0, frame, 4, 300);
        byte[] ping = new byte[]{(byte)0x89, 0x02, 'h', 'i'};
        VivoWebSocket.FrameDecoder dec = new VivoWebSocket.FrameDecoder();
        List<VivoWebSocket.Frame> out = dec.feed(concat(frame, ping));
        assertEquals(2, out.size());
        assertEquals(VivoWebSocket.OP_BINARY, out.get(0).opcode);
        assertArrayEquals(payload, out.get(0).payload);
        assertEquals(VivoWebSocket.OP_PING, out.get(1).opcode);
        assertEquals("hi", new String(out.get(1).payload, StandardCharsets.UTF_8));
    }

    @Test public void jsonRoundTripEscapesAndNumbers() {
        String s = Json.obj("a", "中文\"\\", "b", 42, "c", true);
        Map<String, Object> m = Json.parseObject(s);
        assertEquals("中文\"\\", Json.str(m, "a"));
        assertEquals(42, Json.num(m, "b", -1));
        assertEquals(Boolean.TRUE, m.get("c"));
    }
}
