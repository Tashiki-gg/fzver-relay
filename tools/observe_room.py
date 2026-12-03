#!/usr/bin/env python3
"""房间里挂一个只读旁听者，把收到的报文逐条解析打印。

用途：手机说"不同步"时，先分清是
  (a) 空中有报文、手机没渲染   -> App 侧问题
  (b) 空中根本没有报文         -> 设备/手机到服务器这一段断了

它只 join、只听，不发任何数据，所以不会影响房间里的转发。
"""

import argparse
import asyncio
import struct
import sys
import time

import websockets

MAGIC = 0xAA
PKT = 36

CMD_NAME = {
    1: "DRAW",
    2: "CLEAR",
    3: "HEARTBEAT",
    4: "REQ_SYNC",
    5: "SYNC_DATA",
    6: "SYNC_CLEAR",
}


class Stream:
    """按 0xAA + len 分帧，再把载荷切成 36 字节报文"""

    def __init__(self):
        self.buf = bytearray()

    def feed(self, data: bytes):
        self.buf.extend(data)
        out = []
        while True:
            i = self.buf.find(b"\xaa")
            if i < 0:
                self.buf.clear()
                break
            if i:
                del self.buf[:i]
            if len(self.buf) < 3:
                break
            n = self.buf[1] | (self.buf[2] << 8)
            if n == 0 or n > 512:
                del self.buf[:1]
                continue
            if len(self.buf) < 3 + n:
                break
            payload = bytes(self.buf[3:3 + n])
            del self.buf[:3 + n]
            for o in range(0, len(payload) - PKT + 1, PKT):
                out.append(payload[o:o + PKT])
        return out


def describe(p: bytes) -> str:
    cmd = p[0]
    name = CMD_NAME.get(cmd, f"cmd{cmd}")
    sender = p[1:17].split(b"\0")[0].decode("utf-8", "replace")
    x0, y0, x1, y1, col, t = struct.unpack_from("<hhhhHB", p, 18)
    mac = ":".join(f"{b:02X}" for b in p[29:35])
    if cmd in (3, 4, 6):
        return f"{name:<10} sender={sender!r} mac={mac}"
    return (f"{name:<10} sender={sender!r} ({x0},{y0})->({x1},{y1}) "
            f"col={col:#06x} t={t} mac={mac}")


async def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--url", default="ws://127.0.0.1:8080")
    ap.add_argument("--room", default="482913")
    ap.add_argument("--name", default="OBS")
    ap.add_argument("--seconds", type=float, default=120)
    args = ap.parse_args()

    import json

    t0 = time.time()
    stats = {}
    async with websockets.connect(args.url, open_timeout=8) as ws:
        await ws.send(json.dumps({"t": "join", "room": args.room, "name": args.name}))
        print(f"[obs] 已进入房间 {args.room}，共看 {args.seconds:.0f} 秒", flush=True)

        async def reader():
            st = Stream()
            while True:
                msg = await ws.recv()
                if isinstance(msg, str):
                    print(f"[obs] 控制帧 {msg}", flush=True)
                    continue
                for p in st.feed(msg):
                    key = CMD_NAME.get(p[0], str(p[0]))
                    stats[key] = stats.get(key, 0) + 1
                    print(f"[obs] {describe(p)}", flush=True)

        try:
            await asyncio.wait_for(reader(), timeout=args.seconds)
        except asyncio.TimeoutError:
            pass

    print(f"[obs] 结束，用时 {time.time() - t0:.0f}s，统计 {stats}", flush=True)


if __name__ == "__main__":
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        sys.exit(0)
