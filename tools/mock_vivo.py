#!/usr/bin/env python3
"""Minimal local mock of the vivo LAN services (:10380 TLS+WSS, :10381 WS, UDP 2200 SSDP).

For protocol/client verification only — no real vivo hardware is involved.
Self-signed cert is generated at runtime into /tmp (never committed).
Usage: python3 tools/mock_vivo.py [--host 127.0.0.1] [--events /tmp/mock_vivo_events.log]
"""
import argparse
import base64
import hashlib
import json
import os
import socket
import ssl
import struct
import subprocess
import threading
import time

WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
LOCK = threading.Lock()


def log(event, **kw):
    line = json.dumps({"t": round(time.time(), 3), "event": event, **kw}, ensure_ascii=False)
    with LOCK:
        print(line, flush=True)
        try:
            with open(ARGS.events, "a", encoding="utf-8") as f:
                f.write(line + "\n")
        except OSError:
            pass


def headers_of(req_text):
    out = {}
    for line in req_text.split("\r\n")[1:]:
        if ":" in line:
            k, v = line.split(":", 1)
            out[k.strip().lower()] = v.strip()
    return out


def read_http_request(conn):
    data = b""
    while b"\r\n\r\n" not in data:
        chunk = conn.recv(4096)
        if not chunk:
            return None, b""
        data += chunk
        if len(data) > 1024 * 1024:
            break
    head, _, body = data.partition(b"\r\n\r\n")
    headers = headers_of(head.decode("utf-8", "replace"))
    try:
        need = int(headers.get("content-length", "0"))
    except ValueError:
        need = 0
    while len(body) < need:
        chunk = conn.recv(4096)
        if not chunk:
            break
        body += chunk
    return head.decode("utf-8", "replace"), body


def ws_handshake(conn, req_text, expected_path):
    headers = headers_of(req_text)
    first = req_text.split("\r\n", 1)[0]
    key = headers.get("sec-websocket-key")
    if not key or not first.startswith("GET " + expected_path + " "):
        conn.sendall(b"HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\n\r\n")
        return False
    accept = base64.b64encode(hashlib.sha1((key + WS_GUID).encode()).digest()).decode()
    offered = [p.strip() for p in headers.get("sec-websocket-protocol", "").split(",") if p.strip()]
    chosen = offered[0] if offered else ""
    resp = ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
            "Sec-WebSocket-Accept: " + accept + "\r\n")
    if chosen:
        resp += "Sec-WebSocket-Protocol: " + chosen + "\r\n"
    conn.sendall((resp + "\r\n").encode())
    log("ws_open", path=expected_path, protocol=chosen, token_prefix=headers.get("token", "")[:8])
    return True


def recv_exact(conn, n):
    buf = b""
    while len(buf) < n:
        chunk = conn.recv(n - len(buf))
        if not chunk:
            return None
        buf += chunk
    return buf


def ws_read_frame(conn):
    h = recv_exact(conn, 2)
    if not h:
        return None
    opcode = h[0] & 0x0F
    masked = bool(h[1] & 0x80)
    length = h[1] & 0x7F
    if length == 126:
        length = struct.unpack("!H", recv_exact(conn, 2))[0]
    elif length == 127:
        length = struct.unpack("!Q", recv_exact(conn, 8))[0]
    mask = recv_exact(conn, 4) if masked else None
    payload = recv_exact(conn, length) if length else b""
    if payload is None:
        return None
    if masked:
        payload = bytes(b ^ mask[i % 4] for i, b in enumerate(payload))
    return opcode, payload


def ws_send(conn, opcode, payload):
    n = len(payload)
    header = bytes([0x80 | opcode])
    if n < 126:
        header += bytes([n])
    elif n < 65536:
        header += bytes([126]) + struct.pack("!H", n)
    else:
        header += bytes([127]) + struct.pack("!Q", n)
    conn.sendall(header + payload)


def listen_tcp(port):
    s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    s.bind((ARGS.host, port))
    s.listen(8)
    return s


SAFE_HEADERS = ("content-type", "accept", "accept-encoding", "newtoken",
                "x-es-http-version", "version", "connection")
REDACT_HEADERS = {"newtoken"}


def handle_10380(conn, ctx):
    try:
        tls = ctx.wrap_socket(conn, server_side=True)
        req, body = read_http_request(tls)
        if not req:
            tls.close()
            return
        first = req.split("\r\n", 1)[0]
        headers = headers_of(req)
        safe = {k: (v[:8] + "…" if k in REDACT_HEADERS else v)
                for k, v in headers.items() if k in SAFE_HEADERS}
        if first.startswith("GET /ws/heart-beat"):
            if ws_handshake(tls, req, "/ws/heart-beat"):
                while True:
                    frame = ws_read_frame(tls)
                    if frame is None:
                        break
                    op, payload = frame
                    if op == 1:
                        log("heartbeat", text=payload.decode("utf-8", "replace"))
                    elif op == 8:
                        break
        elif first.startswith("POST /"):
            path = first.split(" ")[1]
            parsed = json.loads(body.decode("utf-8", "replace")) if body.strip().startswith(b"{") else {}
            if "token" in parsed:
                parsed["token"] = str(parsed["token"])[:8] + "…"
            log("http_post", path=path, headers=safe, body=parsed)
            if path == "/version":
                resp = {"code": "0000", "data": {"pcSuiteVersionCode": 70007}}
            elif path == "/base-info":
                resp = {"code": "0000", "data": {"mobileDeviceName": "Mock Vivo X300",
                                                 "widthPixels": 1260, "heightPixels": 2800,
                                                 "product": "PD2482"}}
            else:
                resp = {"code": "9999", "msg": "unknown path"}
            raw = json.dumps(resp, ensure_ascii=False).encode("utf-8")
            tls.sendall(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: "
                         + str(len(raw)) + "\r\nConnection: close\r\n\r\n").encode() + raw)
        tls.close()
    except Exception as e:
        log("10380_error", error=type(e).__name__ + ": " + str(e))
        try:
            conn.close()
        except OSError:
            pass


def handle_10381(conn):
    try:
        req, _ = read_http_request(conn)
        if not req:
            conn.close()
            return
        first = req.split(" ", 2)[1] if " " in req else ""
        path = first.split("?", 1)[0]
        if path not in ("/mirror/screen", "/mirror/control"):
            conn.sendall(b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n")
            conn.close()
            return
        if not ws_handshake(conn, req, path):
            conn.close()
            return
        is_screen = path == "/mirror/screen"
        if is_screen:
            ws_send(conn, 1, b'DEVICE_INFO:{"video_width":720,"video_height":1280,'
                            b'"device_model":"Mock Vivo X300","sessionId":7}')
            log("mirror_device_info_sent")
        while True:
            frame = ws_read_frame(conn)
            if frame is None:
                break
            op, payload = frame
            if op == 1:
                text = payload.decode("utf-8", "replace")
                log("mirror_text", path=path, text=text[:400])
                if is_screen and text.startswith("SCREEN_START:"):
                    # Synthetic Annex-B NAL units for framing / decoder ingestion tests
                    # (not a real rendered picture).
                    sps = bytes([0x67, 0x42, 0xC0, 0x1E, 0xD9, 0x00, 0xF0, 0x50])
                    pps = bytes([0x68, 0xCE, 0x38, 0x80])
                    idr = bytes([0x65, 0x88, 0x84, 0x00, 0x33, 0xFF])
                    frame_bytes = b"FRAME:" + struct.pack("!Q", int(time.time() * 1000)) \
                        + b"\x00\x00\x00\x01" + sps + b"\x00\x00\x00\x01" + pps \
                        + b"\x00\x00\x00\x01" + idr
                    for _ in range(3):
                        ws_send(conn, 2, frame_bytes)
                        time.sleep(0.2)
                    log("mirror_frames_sent", count=3, bytes=len(frame_bytes))
            elif op == 8:
                break
        conn.close()
    except Exception as e:
        log("10381_error", error=type(e).__name__ + ": " + str(e))
        try:
            conn.close()
        except OSError:
            pass


def ssdp_server():
    try:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        sock.bind(("", 2200))
        mreq = struct.pack("4s4s", socket.inet_aton("239.255.255.250"), socket.inet_aton("0.0.0.0"))
        try:
            sock.setsockopt(socket.IPPROTO_IP, socket.IP_ADD_MEMBERSHIP, mreq)
        except OSError:
            pass
        compat = json.dumps({"deviceId": "mock-vivo-device-01", "deviceName": "Mock Vivo X300",
                             "deviceType": 1, "account": "mock@vivo.local"}, ensure_ascii=False)
        while True:
            data, addr = sock.recvfrom(4096)
            text = data.decode("utf-8", "replace")
            if not text.startswith("M-SEARCH") or "vivo_connect" not in text:
                continue
            device_id = ""
            for line in text.split("\r\n"):
                if line.lower().startswith("deviceid:"):
                    device_id = line.split(":", 1)[1].strip()
            log("ssdp_search", from_ip=addr[0], device_id=device_id)
            resp = ("RESPONSE * HTTP/1.1\r\nNT:vivo_connect\r\n"
                    "USN:00000837-0000-1000-8000-00805F9B34FB\r\n"
                    "devicename:Mock Vivo X300\r\n"
                    "COMPATGSONSTR:" + compat + "\r\n\r\n")
            for _ in range(2):
                sock.sendto(resp.encode("utf-8"), addr)
                time.sleep(0.1)
    except Exception as e:
        log("ssdp_error", error=type(e).__name__ + ": " + str(e))


def main():
    global ARGS
    p = argparse.ArgumentParser()
    p.add_argument("--host", default="127.0.0.1")
    p.add_argument("--events", default="/tmp/mock_vivo_events.log")
    ARGS = p.parse_args()
    if os.path.exists(ARGS.events):
        os.remove(ARGS.events)

    cert, key = "/tmp/mock_vivo_cert.pem", "/tmp/mock_vivo_key.pem"
    subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                    "-keyout", key, "-out", cert, "-days", "1", "-subj", "/CN=vivo-mock-lan"],
                   check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.load_cert_chain(cert, key)

    s80 = listen_tcp(10380)
    s81 = listen_tcp(10381)

    def accept_loop(sock, handler):
        while True:
            try:
                conn, _ = sock.accept()
            except OSError:
                break
            threading.Thread(target=handler, args=(conn,), daemon=True).start()

    threading.Thread(target=accept_loop, args=(s80, lambda c: handle_10380(c, ctx)), daemon=True).start()
    threading.Thread(target=accept_loop, args=(s81, handle_10381), daemon=True).start()
    threading.Thread(target=ssdp_server, daemon=True).start()
    log("mock_ready", host=ARGS.host, ports=[10380, 10381], udp=2200)
    while True:
        try:
            time.sleep(1)
        except KeyboardInterrupt:
            break


if __name__ == "__main__":
    main()
