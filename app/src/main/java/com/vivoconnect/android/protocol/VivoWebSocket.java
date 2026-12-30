package com.vivoconnect.android.protocol;

import com.vivoconnect.android.TrustAllSsl;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Minimal RFC 6455 WebSocket client over java.net.Socket / SSLSocket.
 * No third-party dependency. Client frames are always masked; server frames
 * are accepted unmasked (or masked, defensively).
 *
 * Subprotocol/token upgrade matches src/ws-client.js, src/vivo-connector.js and
 * src/web-mirror.js of HanTangQWQ/vivo-connect (MIT).
 */
public final class VivoWebSocket {
    public static final int OP_CONT = 0x0;
    public static final int OP_TEXT = 0x1;
    public static final int OP_BINARY = 0x2;
    public static final int OP_CLOSE = 0x8;
    public static final int OP_PING = 0x9;
    public static final int OP_PONG = 0xA;

    private static final SecureRandom RNG = new SecureRandom();

    public interface Listener {
        void onOpen(String negotiatedProtocol);
        void onText(String text);
        void onBinary(byte[] data);
        void onClosed(String reason);
    }

    public static final class Frame {
        public final int opcode;
        public final boolean fin;
        public final byte[] payload;

        public Frame(int opcode, boolean fin, byte[] payload) {
            this.opcode = opcode;
            this.fin = fin;
            this.payload = payload;
        }
    }

    /** Incremental RFC 6455 server-frame decoder with fragmentation support. */
    public static final class FrameDecoder {
        private final ByteArrayOutputStream pending = new ByteArrayOutputStream();
        private final ByteArrayOutputStream fragment = new ByteArrayOutputStream();
        private int fragmentOpcode = 0;

        public List<Frame> feed(byte[] chunk) {
            if (chunk == null || chunk.length == 0) return Collections.emptyList();
            byte[] all;
            synchronized (pending) {
                pending.write(chunk, 0, chunk.length);
                all = pending.toByteArray();
                pending.reset();
            }
            List<Frame> out = new ArrayList<>();
            int pos = 0;
            while (all.length - pos >= 2) {
                int b0 = all[pos] & 0xff;
                int b1 = all[pos + 1] & 0xff;
                boolean fin = (b0 & 0x80) != 0;
                int opcode = b0 & 0x0f;
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7f;
                int off = pos + 2;
                if (len == 126) {
                    if (all.length - off < 2) break;
                    len = ((all[off] & 0xffL) << 8) | (all[off + 1] & 0xffL);
                    off += 2;
                } else if (len == 127) {
                    if (all.length - off < 8) break;
                    len = 0;
                    for (int i = 0; i < 8; i++) len = (len << 8) | (all[off + i] & 0xffL);
                    off += 8;
                }
                if (len > 32L * 1024 * 1024) {
                    throw new IllegalStateException("WebSocket frame too large: " + len);
                }
                int maskLen = masked ? 4 : 0;
                if (all.length - off < maskLen + len) break;
                byte[] mask = null;
                if (masked) {
                    mask = new byte[4];
                    System.arraycopy(all, off, mask, 0, 4);
                    off += 4;
                }
                byte[] payload = new byte[(int) len];
                System.arraycopy(all, off, payload, 0, payload.length);
                if (mask != null) {
                    for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i % 4];
                }
                pos = off + payload.length;

                if (opcode == OP_CLOSE || opcode == OP_PING || opcode == OP_PONG) {
                    out.add(new Frame(opcode, true, payload));
                    continue;
                }
                if (opcode == OP_TEXT || opcode == OP_BINARY) {
                    if (fin) {
                        out.add(new Frame(opcode, true, payload));
                    } else {
                        fragmentOpcode = opcode;
                        fragment.reset();
                        fragment.write(payload, 0, payload.length);
                    }
                } else if (opcode == OP_CONT) {
                    fragment.write(payload, 0, payload.length);
                    if (fin) {
                        out.add(new Frame(fragmentOpcode, true, fragment.toByteArray()));
                        fragment.reset();
                        fragmentOpcode = 0;
                    }
                }
            }
            if (pos < all.length) {
                synchronized (pending) {
                    pending.write(all, pos, all.length - pos);
                }
            }
            return out;
        }
    }

    /** Build a masked client-to-server RFC 6455 frame. */
    public static byte[] buildClientFrame(int opcode, byte[] payload, int maskKey) {
        byte[] data = payload == null ? new byte[0] : payload;
        int headerLen = 2 + (data.length < 126 ? 0 : data.length <= 65535 ? 2 : 8) + 4;
        byte[] frame = new byte[headerLen + data.length];
        frame[0] = (byte) (0x80 | (opcode & 0x0f));
        if (data.length < 126) {
            frame[1] = (byte) (0x80 | data.length);
        } else if (data.length <= 65535) {
            frame[1] = (byte) (0x80 | 126);
            frame[2] = (byte) ((data.length >>> 8) & 0xff);
            frame[3] = (byte) (data.length & 0xff);
        } else {
            frame[1] = (byte) (0x80 | 127);
            long len = data.length;
            for (int i = 0; i < 8; i++) frame[2 + i] = (byte) ((len >>> (56 - 8 * i)) & 0xff);
        }
        int keyOff = headerLen - 4;
        for (int i = 0; i < 4; i++) frame[keyOff + i] = (byte) ((maskKey >>> (24 - 8 * i)) & 0xff);
        for (int i = 0; i < data.length; i++) frame[headerLen + i] = (byte) (data[i] ^ ((maskKey >>> (24 - 8 * (i % 4))) & 0xff));
        return frame;
    }

    private final String url;
    private final List<String> protocols;
    private final Map<String, String> extraHeaders;
    private final boolean trustAllTls;
    private final int connectTimeoutMs;
    private final Listener listener;

    private volatile Socket socket;
    private volatile OutputStream out;
    private volatile boolean open;
    private volatile String negotiatedProtocol = "";
    private final Object sendLock = new Object();
    private Thread reader;

    public VivoWebSocket(String url, List<String> protocols, Map<String, String> extraHeaders,
                         boolean trustAllTls, int connectTimeoutMs, Listener listener) {
        this.url = url;
        this.protocols = protocols == null ? Collections.emptyList() : protocols;
        this.extraHeaders = extraHeaders == null ? Collections.emptyMap() : extraHeaders;
        this.trustAllTls = trustAllTls;
        this.connectTimeoutMs = connectTimeoutMs;
        this.listener = listener;
    }

    public boolean isOpen() { return open; }

    public String getNegotiatedProtocol() { return negotiatedProtocol; }

    public void connect() throws IOException {
        URI uri = URI.create(url);
        if (!"ws".equalsIgnoreCase(uri.getScheme()) && !"wss".equalsIgnoreCase(uri.getScheme())) {
            throw new IOException("Unsupported WebSocket scheme: " + uri.getScheme());
        }
        boolean secure = "wss".equalsIgnoreCase(uri.getScheme());
        String host = uri.getHost();
        int port = uri.getPort() > 0 ? uri.getPort() : (secure ? 443 : 80);
        String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
        if (uri.getRawQuery() != null) path += "?" + uri.getRawQuery();

        Socket s;
        if (secure) {
            javax.net.ssl.SSLSocketFactory sf = trustAllTls
                ? TrustAllSsl.socketFactory()
                : (javax.net.ssl.SSLSocketFactory) javax.net.ssl.SSLSocketFactory.getDefault();
            s = sf.createSocket();
        } else {
            s = new Socket();
        }
        try {
            s.connect(new InetSocketAddress(host, port), connectTimeoutMs);
            // Bound the TLS handshake / HTTP upgrade too, not only the TCP connect.
            s.setSoTimeout(connectTimeoutMs);
            if (s instanceof javax.net.ssl.SSLSocket) {
                javax.net.ssl.SSLSocket ssl = (javax.net.ssl.SSLSocket) s;
                // Endpoint identification is disabled by TrustAllSsl.socketFactory()
                // because vivo's LAN certificate is self-signed with a non-matching CN.
                ssl.startHandshake();
            }
            InputStream in = s.getInputStream();
            OutputStream output = s.getOutputStream();

            byte[] nonce = new byte[16];
            RNG.nextBytes(nonce);
            String wsKey = Base64.getEncoder().encodeToString(nonce);
            StringBuilder req = new StringBuilder();
            req.append("GET ").append(path).append(" HTTP/1.1\r\n");
            req.append("Host: ").append(host).append(':').append(port).append("\r\n");
            req.append("Upgrade: websocket\r\n");
            req.append("Connection: Upgrade\r\n");
            req.append("Sec-WebSocket-Key: ").append(wsKey).append("\r\n");
            req.append("Sec-WebSocket-Version: 13\r\n");
            if (!protocols.isEmpty()) {
                req.append("Sec-WebSocket-Protocol: ").append(String.join(", ", protocols)).append("\r\n");
            }
            for (Map.Entry<String, String> e : extraHeaders.entrySet()) {
                req.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
            req.append("\r\n");
            output.write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
            output.flush();

            String statusLine = readLine(in, 8192);
            if (statusLine == null || !statusLine.toUpperCase(Locale.ROOT).contains(" 101")) {
                throw new IOException("WebSocket 升级失败: " + (statusLine == null ? "(无响应)" : statusLine));
            }
            Map<String, String> headers = new LinkedHashMap<>();
            String line;
            while ((line = readLine(in, 8192)) != null && !line.isEmpty()) {
                int idx = line.indexOf(':');
                if (idx > 0) headers.put(line.substring(0, idx).trim().toLowerCase(Locale.ROOT), line.substring(idx + 1).trim());
            }
            negotiatedProtocol = headers.getOrDefault("sec-websocket-protocol", "");
            s.setSoTimeout(0);
            this.socket = s;
            this.out = output;
            this.open = true;
            listener.onOpen(negotiatedProtocol);
            reader = new Thread(this::readLoop, "vivo-ws-reader");
            reader.setDaemon(true);
            reader.start();
        } catch (IOException | RuntimeException e) {
            try { s.close(); } catch (IOException ignored) {}
            throw e;
        }
    }

    private static String readLine(InputStream in, int maxLen) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') {
                if (buf.size() >= maxLen) throw new IOException("HTTP header line too long");
                buf.write(c);
            }
        }
        if (c == -1 && buf.size() == 0) return null;
        return buf.toString(StandardCharsets.ISO_8859_1.name());
    }

    public void sendText(String text) throws IOException {
        send(OP_TEXT, text.getBytes(StandardCharsets.UTF_8));
    }

    public void sendBinary(byte[] data) throws IOException {
        send(OP_BINARY, data);
    }

    private void send(int opcode, byte[] payload) throws IOException {
        OutputStream o = out;
        if (!open || o == null) throw new IOException("WebSocket 未连接");
        byte[] frame = buildClientFrame(opcode, payload, RNG.nextInt());
        synchronized (sendLock) {
            o.write(frame);
            o.flush();
        }
    }

    public void close() {
        if (!open) return;
        boolean mainThread;
        try {
            mainThread = android.os.Looper.myLooper() != null
                && android.os.Looper.myLooper() == android.os.Looper.getMainLooper();
        } catch (Throwable t) {
            mainThread = false;
        }
        if (!mainThread) {
            try {
                send(OP_CLOSE, new byte[0]);
            } catch (Exception ignored) {
                // socket may already be broken
            }
        }
        open = false;
        Socket s = socket;
        if (s != null) {
            try { s.close(); } catch (Exception ignored) {}
        }
        listener.onClosed("主动断开");
    }

    private void readLoop() {
        FrameDecoder decoder = new FrameDecoder();
        byte[] buf = new byte[32768];
        try {
            InputStream in = socket.getInputStream();
            int n;
            while (open && (n = in.read(buf)) != -1) {
                for (Frame f : decoder.feed(java.util.Arrays.copyOf(buf, n))) {
                    if (f.opcode == OP_PING) {
                        try { send(OP_PONG, f.payload); } catch (IOException ignored) {}
                    } else if (f.opcode == OP_CLOSE) {
                        open = false;
                        String reason = new String(f.payload, StandardCharsets.UTF_8);
                        listener.onClosed("对端关闭 " + reason);
                        return;
                    } else if (f.opcode == OP_TEXT) {
                        listener.onText(new String(f.payload, StandardCharsets.UTF_8));
                    } else if (f.opcode == OP_BINARY) {
                        listener.onBinary(f.payload);
                    }
                }
            }
            if (open) {
                open = false;
                listener.onClosed("连接已断开");
            }
        } catch (IOException e) {
            if (open) {
                open = false;
                listener.onClosed("WebSocket 读取异常: " + e.getMessage());
            }
        } finally {
            Socket s = socket;
            if (s != null) {
                try { s.close(); } catch (IOException ignored) {}
            }
        }
    }
}
