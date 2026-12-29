package com.vivoconnect.android;

import android.content.Context;
import android.net.wifi.WifiManager;

import com.vivoconnect.android.protocol.SsdpProtocol;

import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Bounded SSDP multicast scan on 239.255.255.250:2200 (vivo private NT:vivo_connect). */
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
            } catch (Exception e) {
                if (log != null) log.log("获取 Wi-Fi 组播锁失败（忽略）: " + e.getMessage());
            }
        }
        try {
            byte[] payload = SsdpProtocol.buildSearchPacket(clientDeviceId).getBytes(StandardCharsets.UTF_8);
            InetAddress group = InetAddress.getByName(SsdpProtocol.MULTICAST_ADDR);
            List<NetworkInterface> ifaces = activeInterfaces();
            List<MulticastSocket> sockets = new ArrayList<>();

            try {
                for (NetworkInterface ni : ifaces) {
                    try {
                        MulticastSocket s = new MulticastSocket(null);
                        s.setReuseAddress(true);
                        s.bind(new java.net.InetSocketAddress(SsdpProtocol.MULTICAST_PORT));
                        s.setNetworkInterface(ni);
                        s.setSoTimeout(500);
                        sockets.add(s);
                    } catch (Exception ignored) {
                        // interface may not support multicast
                    }
                }
                if (sockets.isEmpty()) {
                    MulticastSocket s = new MulticastSocket(SsdpProtocol.MULTICAST_PORT);
                    s.setSoTimeout(500);
                    sockets.add(s);
                }
                for (MulticastSocket s : sockets) {
                    s.joinGroup(group);
                }
                for (MulticastSocket s : sockets) {
                    s.send(new DatagramPacket(payload, payload.length, group, SsdpProtocol.MULTICAST_PORT));
                }
                if (log != null) log.log("已向 " + SsdpProtocol.MULTICAST_ADDR + ":" + SsdpProtocol.MULTICAST_PORT
                    + " 发送 M-SEARCH（ST:" + SsdpProtocol.NT_VIVO + "），等待 " + (durationMs / 1000) + " 秒…");

                long deadline = System.currentTimeMillis() + durationMs;
                byte[] buf = new byte[4096];
                while (System.currentTimeMillis() < deadline) {
                    for (MulticastSocket s : sockets) {
                        try {
                            DatagramPacket p = new DatagramPacket(buf, buf.length);
                            s.receive(p);
                            String text = new String(p.getData(), p.getOffset(), p.getLength(), StandardCharsets.UTF_8);
                            SsdpProtocol.Device d = SsdpProtocol.parsePacket(text, p.getAddress().getHostAddress());
                            if (d == null) continue;
                            String key = d.ip + "|" + d.deviceId;
                            if (!found.containsKey(key)) {
                                found.put(key, d);
                                if (log != null) log.log("发现设备: " + d.deviceName + " (" + d.ip + ", " + d.deviceType + ")");
                            }
                        } catch (java.net.SocketTimeoutException ignored) {
                            // expected
                        }
                    }
                }
            } finally {
                for (MulticastSocket s : sockets) {
                    try { s.leaveGroup(group); } catch (Exception ignored) {}
                    try { s.close(); } catch (Exception ignored) {}
                }
            }
        } catch (Exception e) {
            if (log != null) log.log("SSDP 扫描异常: " + e.getMessage());
        } finally {
            if (lock != null) {
                try { lock.release(); } catch (Exception ignored) {}
            }
        }
        return new ArrayList<>(found.values());
    }

    private static List<NetworkInterface> activeInterfaces() {
        List<NetworkInterface> out = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (ni.isUp() && !ni.isLoopback() && !ni.isVirtual()
                        && ni.supportsMulticast() && ni.getInetAddresses().hasMoreElements()) {
                    out.add(ni);
                }
            }
        } catch (Exception ignored) {}
        return out;
    }
}
