#!/usr/bin/env python3
"""
PC 端 BLE 中继（模拟手机），用于不插手机就验证「设备 ↔ 服务器」整条链路。

用法：
    python tools/ble_bridge.py --room 482913 --name PC01 [--server ws://127.0.0.1:8080]
    python tools/ble_bridge.py --scan           # 只扫描附近的 KingVer-XXXX

依赖：pip install bleak websockets
"""
import argparse
import asyncio
import sys
import time

from bleak import BleakClient, BleakScanner

SVC = "6e400001-b5a3-f393-e0a9-e50e24dcca9e"
RX = "6e400002-b5a3-f393-e0a9-e50e24dcca9e"   # 写：PC → 设备
TX = "6e400003-b5a3-f393-e0a9-e50e24dcca9e"   # 通知：设备 → PC

PKT = 36
MAGIC = 0xAA


class Stream:
    """0xAA + len16 + payload 的字节流解析，输出 36 字节报文"""

    def __init__(self):
        self.buf = bytearray()
        self.asm = bytearray()

    def feed(self, data: bytes):
        self.buf += data
        out = []
        pos = 0
        while pos < len(self.buf):
            if self.buf[pos] != MAGIC:
                pos += 1
                continue
            if len(self.buf) - pos < 3:
                break
            plen = self.buf[pos + 1] | (self.buf[pos + 2] << 8)
            if plen == 0 or plen > 512:
                pos += 1
                continue
            if len(self.buf) - pos < 3 + plen:
                break
            self.asm += self.buf[pos + 3: pos + 3 + plen]
            while len(self.asm) >= PKT:
                out.append(bytes(self.asm[:PKT]))
                del self.asm[:PKT]
            pos += 3 + plen
        if pos:
            del self.buf[:pos]
        return out

    @staticmethod
    def encode(packets, max_payload=240):
        frames = []
        per = max(1, max_payload // PKT)
        for i in range(0, len(packets), per):
            chunk = packets[i:i + per]
            payload = b"".join(chunk)
            frames.append(bytes([MAGIC, len(payload) & 0xFF, len(payload) >> 8]) + payload)
        return frames


def dump(pkt: bytes):
    cmd = pkt[0]
    name = pkt[1:17].split(b"\x00")[0].decode("utf-8", "replace")
    x0, y0, x1, y1 = int.from_bytes(pkt[18:20], "little", signed=True), \
                     int.from_bytes(pkt[20:22], "little", signed=True), \
                     int.from_bytes(pkt[22:24], "little", signed=True), \
                     int.from_bytes(pkt[24:26], "little", signed=True)
    color = int.from_bytes(pkt[26:28], "little")
    t = pkt[28]
    names = {1: "DRAW", 2: "CLEAR", 3: "HEARTBEAT", 4: "REQ_SYNC", 5: "SYNC_DATA", 6: "SYNC_CLEAR"}
    return f"{names.get(cmd, cmd)} {name} ({x0},{y0})->({x1},{y1}) c={color:04X} t={t}"


async def do_scan():
    print("扫描中（10 秒）…")
    devs = await BleakScanner.discover(timeout=10.0, return_adv=True)
    found = False
    for addr, (d, adv) in devs.items():
        uuids = [u.lower() for u in (adv.service_uuids or [])]
        if SVC in uuids or (d.name or "").startswith("KingVer"):
            found = True
            print(f"  {d.name}  {addr}  RSSI={adv.rssi}")
    if not found:
        print("  没找到。确认设备已上电且在广播；Windows 蓝牙要开着。")


async def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--device", help="设备地址；不填则自动找 KingVer-*")
    ap.add_argument("--server", default="ws://127.0.0.1:8080")
    ap.add_argument("--room", default="482913")
    ap.add_argument("--name", default="PC01")
    ap.add_argument("--scan", action="store_true")
    ap.add_argument("--quiet", action="store_true")
    args = ap.parse_args()

    if args.scan:
        await do_scan()
        return

    # ---- 找设备 ----
    target = args.device
    if not target:
        print("扫描设备…")
        devs = await BleakScanner.discover(timeout=10.0, return_adv=True)
        for addr, (d, adv) in devs.items():
            uuids = [u.lower() for u in (adv.service_uuids or [])]
            if SVC in uuids or (d.name or "").startswith("KingVer"):
                target = addr
                print(f"找到 {d.name} ({addr})")
                break
    if not target:
        print("没找到设备，退出")
        sys.exit(1)

    # ---- 连服务器 ----
    import websockets
    ws = await websockets.connect(args.server, ping_interval=20)
    await ws.send('{"t":"join","room":"%s","name":"%s"}' % (args.room, args.name))
    hello = await asyncio.wait_for(ws.recv(), timeout=5)
    print("服务器:", hello)

    stats = {"up": 0, "down": 0}
    to_ble = asyncio.Queue()
    stream_dev = Stream()

    async def ble_notify(_char, data: bytearray):
        packets = stream_dev.feed(bytes(data))
        if not packets:
            return
        for f in Stream.encode(packets):
            await ws.send(f)
        stats["up"] += len(packets)
        if not args.quiet:
            print(f"  ↑ {dump(packets[-1])}  (+{len(packets)})")

    print(f"连接 BLE {target} …")
    async with BleakClient(target, timeout=20) as client:
        mtu = getattr(client, "mtu_size", None) or 23
        # ATT 写开销 3 字节，再减掉自己的帧头；留一点余量给不同后端的实现差异
        down_payload = max(PKT, min(240, mtu - 3 - 3))
        print(f"MTU={mtu}  下行每帧载荷={down_payload} 字节")
        await client.start_notify(TX, ble_notify)
        print("BLE 已连接，开始转发")

        async def ws_to_ble():
            try:
                async for msg in ws:
                    if isinstance(msg, str):
                        print("  服务器:", msg)
                        continue
                    stream = msg
                    # 服务器转发来的是完整帧，直接拆包再按实际 MTU 重发
                    s = Stream()
                    packets = s.feed(stream)
                    for f in Stream.encode(packets, down_payload):
                        to_ble.put_nowait(f)
            except Exception as e:
                print("WS 结束:", e)

        async def ble_writer():
            while True:
                f = await to_ble.get()
                try:
                    await client.write_gatt_char(RX, f, response=False)
                    if stats["down"] < 3:
                        print(f"  ↓ 写入 {len(f)} 字节 帧")
                    stats["down"] += 1
                except Exception as e:
                    print(f"写 BLE 失败（{len(f)} 字节）:", e)
                    return
                await asyncio.sleep(0.015)

        t1 = asyncio.create_task(ws_to_ble())
        t2 = asyncio.create_task(ble_writer())
        try:
            while True:
                await asyncio.sleep(5)
                print(f"[{time.strftime('%H:%M:%S')}] ↑{stats['up']} 报文  ↓{stats['down']} 帧")
        except KeyboardInterrupt:
            pass
        finally:
            t1.cancel()
            t2.cancel()
            await client.stop_notify(TX)


if __name__ == "__main__":
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        print("\n已退出")
