# -*- coding: utf-8 -*-
"""合成数据服务器：只用于在真机上核对音乐页 / 游戏页的渲染。

不是 MonitorX 的正式服务端（正式的是 server-cs 的 MonitorX.exe），它只实现
客户端真正依赖的最小子集：
  HTTP 8135  GET /api/lyrics   逐字歌词
  WS   8136  每 200ms 推一包 state，内容按 _tools/fake_mode.txt 里的字母切换
             g = 游戏模式（fps/1% low/帧时间/本局时长）
             m = 有歌在放（music 对象 + 播放进度）
             s = 两者都没有（面板）

用法：python fake_server.py            # 后台常驻，改 fake_mode.txt 即时生效
"""
import base64
import json
import os
import socket
import struct
import threading
import time

HTTP_PORT = 8135
WS_PORT = 8136
HERE = os.path.dirname(os.path.abspath(__file__))
MODE_FILE = os.path.join(HERE, "fake_mode.txt")

GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

LYRICS = {
    "lrc": [[0.5, "Cautionary tales resonating"],
            [4.2, "The consequences of your actions"],
            [8.0, "are catching up to you"],
            [12.5, "So here we go again"],
            [16.0, "Suffocating, everything's broken"]],
    "w": [["So", "here", "we", "go", "a", "gain"],
          ["Suf", "fo", "ca", "ting", "ev", "'ry", "thing's", "bro", "ken"]],
    "wd": [[0.3, 0.35, 0.3, 0.4, 0.35, 0.45],
           [0.4, 0.35, 0.4, 0.35, 0.3, 0.3, 0.4, 0.35, 0.5]],
}


def now_mode():
    try:
        with open(MODE_FILE) as f:
            return (f.read().strip() or "g")[0].lower()
    except Exception:
        return "g"


def packet():
    m = now_mode()
    t = time.time()
    p = {
        "mode": "gaming" if m == "g" else "normal",
        "cpu_percent": 18 + 6 * abs(hash(str(int(t))) % 10) / 10.0,
        "cpu_temp": 61.5, "cpu_power_w": 44.2, "cpu_clock_mhz": 4275.0, "cpu_volt_v": 1.31,
        "gpu_temp": 58.0, "gpu_load": 93.0,
        "gpu_mem_used_gb": 3.1, "gpu_mem_total_gb": 8.0,
        "ram_used_gb": 9.4, "ram_total_gb": 15.9, "ram_percent": 59.0, "swap_percent": 3.2,
        "net_down_mbps": 12.4, "net_up_mbps": 1.8,
        "cpu_per_core": [72, 65, 80, 58, 77, 61, 69, 74, 55, 83, 62, 70],
        "disks": [{"mount": "C:", "used_gb": 445.9, "total_gb": 464.7, "percent": 96,
                   "read_mbps": 1.2, "write_mbps": 0.4},
                  {"mount": "D:", "used_gb": 924.9, "total_gb": 953.9, "percent": 97,
                   "read_mbps": 0.0, "write_mbps": 2.1}],
        "hostname": "DESKTOP-RNSJQ60", "age": 3600,
        "spec": [abs(int(128 * (0.5 + 0.5 * _sin(i * 0.4 + t * 3)))) for i in range(64)],
    }
    if m == "g":
        p.update({
            "game_name": "英雄联盟", "game_exe": "League of Legends.exe",
            "game_pid": 12044, "game_start": t - 742,
            "fps": 148 + 12 * _sin(t * 1.7), "fps_1low": 96.0 + 8 * _sin(t),
            "frame_ms": 6.7 + 0.6 * _sin(t * 2.3),
        })
    if m == "m":
        pos = (t - int(t // 180) * 180) % 180
        p["music"] = {
            "title": "In The End", "artist": "Linkin Park",
            "playing": True, "hold": False,
            "pos": pos, "dur": 180.0, "age": 0.2,
            "idx": min(1, int(pos // 12)), "nl": 5, "lrev": 1,
        }
    return p


def _sin(x):
    import math
    return math.sin(x)


def ws_frame(data):
    b = data.encode("utf-8")
    if len(b) < 126:
        return struct.pack(">BB", 0x81, len(b)) + b
    if len(b) < 65536:
        return struct.pack(">BBH", 0x81, 126, len(b)) + b
    return struct.pack(">BBQ", 0x81, 127, len(b)) + b


def http_handler(conn):
    try:
        head = conn.recv(4096).decode("latin1")
        path = head.split(" ")[1] if len(head.split(" ")) > 1 else "/"
        if path.startswith("/api/lyrics"):
            body = json.dumps(LYRICS).encode("utf-8")
        else:
            body = json.dumps(packet()).encode("utf-8")
        conn.sendall(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                      "Content-Length: %d\r\nConnection: close\r\n\r\n" % len(body)).encode()
                     + body)
    except Exception:
        pass
    finally:
        conn.close()


def ws_handler(conn, addr):
    try:
        head = conn.recv(4096).decode("latin1")
        key = ""
        for ln in head.split("\r\n"):
            if ln.lower().startswith("sec-websocket-key:"):
                key = ln.split(":", 1)[1].strip()
        if not key:
            conn.close()
            return
        accept = base64.b64encode((key + GUID).encode()).decode()
        conn.sendall(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n"
                      "Connection: Upgrade\r\nSec-WebSocket-Accept: %s\r\n\r\n" % accept).encode())
        conn.settimeout(0.2)
        last = 0.0
        while True:
            try:
                conn.recv(64)        # 客户端 ping / close，这里不解析内容
            except socket.timeout:
                pass
            except Exception:
                break
            t = time.time()
            if t - last >= 0.2:
                last = t
                conn.sendall(ws_frame(json.dumps(packet())))
    except Exception:
        pass
    finally:
        try:
            conn.close()
        except Exception:
            pass


def serve(port, handler, threaded):
    s = socket.socket()
    s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    s.bind(("0.0.0.0", port))
    s.listen(16)
    while True:
        c, a = s.accept()
        if threaded:
            threading.Thread(target=handler, args=(c, a), daemon=True).start()
        else:
            threading.Thread(target=handler, args=(c,), daemon=True).start()


def main():
    print("fake server: HTTP %d  WS %d  mode=%s" % (HTTP_PORT, WS_PORT, now_mode()))
    threading.Thread(target=serve, args=(HTTP_PORT, http_handler, False), daemon=True).start()
    serve(WS_PORT, ws_handler, True)


if __name__ == "__main__":
    main()
