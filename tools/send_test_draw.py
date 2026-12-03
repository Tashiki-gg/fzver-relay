#!/usr/bin/env python3
"""向房间广播一个明显的图形，用于验证"多块屏同时同步显示"。

用法：python tools/send_test_draw.py [--room 482913] [--name TESTER]
"""
import argparse
import asyncio
import struct

PKT = 36
MAGIC = 0xAA
CMD_DRAW = 1


def make_pkt(x0, y0, x1, y1, color, t, sender=b"TESTER"):
    p = bytearray(PKT)
    p[0] = CMD_DRAW
    name = sender[:15]
    p[1:1 + len(name)] = name
    # 布局：x0@18 y0@20 x1@22 y1@24 color@26(2B) t@28(1B)
    struct.pack_into("<hhhhHB", p, 18, x0, y0, x1, y1, color, t)
    return bytes(p)


def frame(payload: bytes) -> bytes:
    return bytes([MAGIC, len(payload) & 0xFF, len(payload) >> 8]) + payload


def build_shape():
    RED = 0xF800
    GREEN = 0x07E0
    BLUE = 0x001F
    segs = []

    def line(x0, y0, x1, y1, color, t=2, step=28):
        # 长线段拆成短段，保证每段都在画板范围内且被逐段绘制
        dx, dy = x1 - x0, y1 - y0
        n = max(1, int(max(abs(dx), abs(dy)) / step))
        for i in range(n):
            ax = x0 + dx * i // n
            ay = y0 + dy * i // n
            bx = x0 + dx * (i + 1) // n
            by = y0 + dy * (i + 1) // n
            segs.append(make_pkt(ax, ay, bx, by, color, t))

    # 外框（红色）
    line(30, 50, 290, 50, RED, 3)
    line(290, 50, 290, 180, RED, 3)
    line(290, 180, 30, 180, RED, 3)
    line(30, 180, 30, 50, RED, 3)
    # 对角线（绿/蓝）
    line(30, 50, 290, 180, GREEN, 2)
    line(290, 50, 30, 180, BLUE, 2)
    return segs


async def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--server", default="ws://127.0.0.1:8080")
    ap.add_argument("--room", default="482913")
    ap.add_argument("--name", default="TESTER")
    args = ap.parse_args()

    import websockets
    async with websockets.connect(args.server, ping_interval=20) as ws:
        await ws.send('{"t":"join","room":"%s","name":"%s"}' % (args.room, args.name))
        hello = await asyncio.wait_for(ws.recv(), timeout=5)
        print("服务器:", hello)

        segs = build_shape()
        per = 240 // PKT
        sent = 0
        for i in range(0, len(segs), per):
            chunk = b"".join(segs[i:i + per])
            await ws.send(frame(chunk))
            sent += len(chunk) // PKT
            await asyncio.sleep(0.04)   # 给设备端 16ms/帧 的发送节奏留点余量
        print(f"已广播 {sent} 条线段（红框 + 绿蓝对角线）")
        await asyncio.sleep(2)


if __name__ == "__main__":
    asyncio.run(main())
