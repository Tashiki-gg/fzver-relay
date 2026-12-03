#!/usr/bin/env python3
"""向房间发一个 REQ_SYNC 报文，用于验证 服务器→设备 下行链路。

设备收到 REQ_SYNC 后会回 SYNC_CLEAR(+历史)，中继端上行计数会随之变化。
用法：python tools/test_downlink.py [--room 482913] [--server ws://127.0.0.1:8080]
"""
import argparse
import asyncio

PKT = 36
MAGIC = 0xAA
CMD_REQ_SYNC = 4


def frame(packets: bytes) -> bytes:
    return bytes([MAGIC, len(packets) & 0xFF, len(packets) >> 8]) + packets


def build_req_sync() -> bytes:
    p = bytearray(PKT)
    p[0] = CMD_REQ_SYNC
    return bytes(p)


async def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--server", default="ws://127.0.0.1:8080")
    ap.add_argument("--room", default="482913")
    ap.add_argument("--name", default="PC02")
    args = ap.parse_args()

    import websockets
    async with websockets.connect(args.server, ping_interval=20) as ws:
        await ws.send('{"t":"join","room":"%s","name":"%s"}' % (args.room, args.name))
        hello = await asyncio.wait_for(ws.recv(), timeout=5)
        print("服务器:", hello)

        f = frame(build_req_sync())
        await ws.send(f)
        print(f"已发送 REQ_SYNC 帧 {len(f)} 字节")
        await asyncio.sleep(3)


if __name__ == "__main__":
    asyncio.run(main())
