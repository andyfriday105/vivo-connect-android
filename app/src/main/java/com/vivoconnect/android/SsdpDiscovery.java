package com.vivoconnect.android;

import android.content.Context;
import android.net.wifi.WifiManager;

import com.vivoconnect.android.protocol.ProtocolUtil;
import com.vivoconnect.android.protocol.SsdpProtocol;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Bounded, per-interface SSDP discovery on UDP 239.255.255.250:2200 (NT:vivo_connect).
 * Rewritten against src/ssdp-scanner.js: passive 2200 listener + per-NIC ephemeral
 * active M-SEARCH sockets (3 probes), broadcast fallback, local-packet filtering
 * and send/receive counters for diagnostics.
 */
public final class SsdpDiscovery {
    public interface Log {
        void log(String line);
    }

    private SsdpDiscovery() {}

    public static List<SsdpProtocol.Device> scan(Context ctx, String clientDeviceId,
                                                 long durationMs, Log log) {
        Map<String, SsdpProtocol.Device> found = new LinkedHashMap<>();
        WifiManager wifi = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        WifiManager.MulticastLock lock = null;
        if (wifi != null) {
            try {
                lock = wifi.createMulticastLock("vivo-connect-android");
                lock.setReferenceCounted(true);
                lock.acquire();
                logIf(log, "已获取 Wi-Fi MulticastLock");
            } catch (Exception e) {
                logIf(log, "获取 Wi-Fi 组播锁失败（忽略）: " + e.getMessage());
            }
        }
        try {
            byte[] payload = SsdpProtocol.buildSearchPacket(clientDeviceId).getBytes(StandardCharsets.UTF_8);
            InetAddress group = InetAddress.getByName(SsdpProtocol.MULTICAST_ADDR);
            List<NetworkInterface> ifaces = activeInterfaces();
            Set<String> localIps = localIpSet(ifaces);
            List<DatagramSocket> sockets = new ArrayList<>();
            int sentMulticast = 0;
            int sentBroadcast = 0;
            int received = 0;
            int ignoredNonVivo = 0;
            int ignoredLocal = 0;
            long deadline = System.currentTimeMillis() + durationMs;
            Map<DatagramSocket, Integer> recvBySocket = new HashMap<>();

            try {
                // 1) Passive listener bound to 2200 with reuseAddr, joined on every LAN NIC.
                MulticastSocket passive = null;
                try {
                    passive = new MulticastSocket(null);
                    passive.setReuseAddress(true);
                    passive.bind(new InetSocketAddress(SsdpProtocol.MULTICAST_PORT));
                    passive.setSoTimeout(200);
                    for (NetworkInterface ni : ifaces) {
                        try {
                            passive.joinGroup(new InetSocketAddress(group, SsdpProtocol.MULTICAST_PORT), ni);
                            logIf(log, "被动监听 2200 已加入组播网卡 " + ni.getName());
                        } catch (Exception ignored) {}
                    }
                    sockets.add(passive);
                } catch (Exception e) {
                    logIf(log, "被动 2200 监听不可用（忽略）: " + e.getMessage());
                    if (passive != null) try { passive.close(); } catch (Exception ignored) {}
                }

                // 2) Per-NIC ephemeral active sockets with TTL/loopback/interface set.
                List<ActiveNic> active = new ArrayList<>();
                for (NetworkInterface ni : ifaces) {
                    String ip = firstIpv4(ni);
                    if (ip == null) continue;
                    try {
                        MulticastSocket s = new MulticastSocket(null);
                        s.setReuseAddress(true);
                        s.bind(new InetSocketAddress(ip, 0));
                        s.setBroadcast(true);
                        s.setTimeToLive(4);             // Java equivalent of multicast TTL 4
                        s.setLoopbackMode(true);        // true == disable multicast loopback
                        s.setNetworkInterface(ni);
                        s.setSoTimeout(200);
                        sockets.add(s);
                        active.add(new ActiveNic(ni.getName(), ip, s));
                        logIf(log, "主动探针网卡 " + ni.getName() + " (" + ip + ") 就绪（本地临时端口 " + s.getLocalPort() + "）");
                    } catch (Exception e) {
                        logIf(log, "主动探针网卡 " + ni.getName() + " (" + ip + ") 跳过: " + e.getClass().getSimpleName());
                    }
                }

                // Broadcast fallback socket (255.255.255.255 + subnet broadcast).
                DatagramSocket bcast = null;
                try {
                    bcast = new DatagramSocket(null);
                    bcast.setReuseAddress(true);
                    bcast.bind(new InetSocketAddress(0));
                    bcast.setBroadcast(true);
                    bcast.setSoTimeout(200);
                    sockets.add(bcast);
                } catch (Exception e) {
                    logIf(log, "广播兜底套接字不可用: " + e.getMessage());
                }

                long start = System.currentTimeMillis();
                long[] rounds = {0L, 800L, 1700L};
                for (int r = 0; r < rounds.length && System.currentTimeMillis() < deadline; r++) {
                    long wait = start + rounds[r] - System.currentTimeMillis();
                    if (wait > 0) {
                        try { Thread.sleep(Math.min(wait, 200)); } catch (InterruptedException e) { break; }
                    }
                    for (ActiveNic a : active) {
                        try {
                            a.socket.send(new DatagramPacket(payload, payload.length,
                                group, SsdpProtocol.MULTICAST_PORT));
                            sentMulticast++;
                            a.sent++;
                        } catch (Exception e) {
                            logIf(log, "网卡 " + a.name + " 发送 M-SEARCH 失败: " + e.getClass().getSimpleName());
                        }
                    }
                    if (bcast != null) {
                        for (String target : broadcastTargets(ifaces)) {
                            try {
                                bcast.send(new DatagramPacket(payload, payload.length,
                                    InetAddress.getByName(target), SsdpProtocol.MULTICAST_PORT));
                                sentBroadcast++;
                            } catch (Exception ignored) {}
                        }
                    }
                    logIf(log, "M-SEARCH 第 " + (r + 1) + "/3 轮发送完成（deviceId=" + clientDeviceId
                        + "，累计组播 " + sentMulticast + " / 广播 " + sentBroadcast + " 包）");
                }

                logIf(log, "等待 SSDP 响应 " + durationMs + "ms（组播 " + sentMulticast
                    + " 包，广播 " + sentBroadcast + " 包，监听套接字 " + sockets.size() + " 个）…");
                byte[] buf = new byte[4096];
                while (System.currentTimeMillis() < deadline) {
                    for (DatagramSocket s : sockets) {
                        try {
                            DatagramPacket p = new DatagramPacket(buf, buf.length);
                            s.receive(p);
                            received++;
                            recvBySocket.merge(s, 1, Integer::sum);
                            String src = p.getAddress().getHostAddress();
                            if (localIps.contains(src) || "127.0.0.1".equals(src)) {
                                ignoredLocal++;
                                continue;
                            }
                            String text = new String(p.getData(), p.getOffset(), p.getLength(), StandardCharsets.UTF_8);
                            SsdpProtocol.Device d = SsdpProtocol.parsePacket(text, src);
                            if (d == null) {
                                ignoredNonVivo++;
                                continue;
                            }
                            String key = d.ip + "|" + d.deviceId;
                            if (!found.containsKey(key)) {
                                found.put(key, d);
                                logIf(log, "发现设备: " + d.deviceName + " (" + d.ip + ", " + d.deviceType
                                    + ", deviceId=" + d.deviceId + ", account=" + (d.account == null ? "" : d.account) + ")");
                            }
                        } catch (java.net.SocketTimeoutException ignored) {
                            // expected poll timeout
                        } catch (Exception ignored) {
                            // socket closed or bad packet
                        }
                    }
                }
                logIf(log, "SSDP 结束：发包 " + (sentMulticast + sentBroadcast) + "，收包 " + received
                    + "（本机回包过滤 " + ignoredLocal + "，非 vivo 包过滤 " + ignoredNonVivo
                    + "，发现 vivo 设备 " + found.size() + "）");
                for (ActiveNic a : active) {
                    logIf(log, "网卡 " + a.name + " (" + a.ip + ") 统计：发送 " + a.sent
                        + " 包，收到 " + recvBySocket.getOrDefault(a.socket, 0) + " 包");
                }
            } finally {
                for (DatagramSocket s : sockets) {
                    try { s.close(); } catch (Exception ignored) {}
                }
            }
        } catch (Exception e) {
            logIf(log, "SSDP 扫描异常: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        } finally {
            if (lock != null) {
                try { lock.release(); } catch (Exception ignored) {}
            }
        }
        return new ArrayList<>(found.values());
    }

    private static final class ActiveNic {
        final String name;
        final String ip;
        final MulticastSocket socket;
        int sent;
        ActiveNic(String name, String ip, MulticastSocket socket) {
            this.name = name;
            this.ip = ip;
            this.socket = socket;
        }
    }

    private static void logIf(Log log, String line) {
        if (log != null) log.log(line);
    }

    private static Set<String> localIpSet(List<NetworkInterface> ifaces) {
        Set<String> out = new HashSet<>();
        out.add("127.0.0.1");
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    out.add(a.getHostAddress());
                }
            }
        } catch (Exception ignored) {}
        return out;
    }

    private static List<String> broadcastTargets(List<NetworkInterface> ifaces) {
        Set<String> out = new LinkedHashSet<>();
        out.add("255.255.255.255");
        for (NetworkInterface ni : ifaces) {
            String ip = firstIpv4(ni);
            if (ip != null && ProtocolUtil.isValidIpv4(ip)) {
                String[] p = ip.split("\\.");
                out.add(p[0] + "." + p[1] + "." + p[2] + ".255");
            }
        }
        return new ArrayList<>(out);
    }

    private static String firstIpv4(NetworkInterface ni) {
        for (InetAddress a : Collections.list(ni.getInetAddresses())) {
            String ip = a.getHostAddress();
            if (ProtocolUtil.isValidIpv4(ip) && !ip.startsWith("169.254.") && !ip.startsWith("198.18.")) {
                return ip;
            }
        }
        return null;
    }

    /**
     * Prefer wlan/eth LAN interfaces; do not exclude ni.isVirtual() because some ROMs
     * mark wlan0 as virtual. Exclude VPN / cellular / TUN / P2P names and CGNAT IPs.
     */
    private static List<NetworkInterface> activeInterfaces() {
        List<NetworkInterface> out = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                String name = ni.getName().toLowerCase(Locale.ROOT);
                if (name.contains("tun") || name.contains("rmnet") || name.contains("ccmn")
                    || name.contains("p2p") || name.contains("ppp") || name.startsWith("v4-")
                    || name.contains("dummy") || name.contains("sit") || name.contains("gre")
                    || name.startsWith("br") || name.startsWith("veth") || name.startsWith("docker")
                    || name.startsWith("ds-") || name.contains("bridge")) continue;
                if (firstIpv4(ni) == null) continue;
                out.add(ni);
            }
        } catch (Exception ignored) {}
        return out;
    }
}
