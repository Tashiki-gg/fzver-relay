#!/usr/bin/env python3
"""端到端联通测试：设备 A —BLE— 手机A —WS— 服务器 —WS— 手机B —BLE— 设备 B

为什么要这么写：两块板的屏幕在桌上，肉眼不好判定"对面那笔到底有没有过来"，
而设备唯一的出口就是 BLE（历史回吐）。所以整个测试分两阶段，用设备自己的历史当证据：

  阶段一 建链路
    本进程同时扮演两台手机：两条 BLE 链路 + 两个 WS 连接（同名会被服务器拒，所以 PC-A/PC-B），
    再开第三个 WS 连接当"画画的人"，往房间里广播 4 条已知坐标的 DRAW。
    统计每个桥收到多少 WS 帧、往设备写了多少字节、写失败几次。

  阶段二 取证
    链路全部断开后，重新单独连每块设备，发 REQ_SYNC 让它把历史吐出来，
    核对那 4 条坐标是否出现在历史里 —— 出现即证明
    WS → 手机 → BLE → 设备解析 → 进历史 整条链路是通的。

用法：先起服务器（node server/server.js），再
    python tools/relay_test.py
"""
import asyncio
import os
import sys

from bleak import BleakClient, BleakScanner

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from ble_probe import (  # noqa: E402
    CMD_DRAW, CMD_HEARTBEAT, CMD_REQ_SYNC, CMD_SYNC_DATA, CMD_SYNC_CLEAR,
    Decoder, frame, make_pkt, parse_pkt, summarize,
)

SVC = "6e400001-b5a3-f393-e0a9-e50e24dcca9e"
RX = "6e400002-b5a3-f393-e0a9-e50e24dcca9e"
TX = "6e400003-b5a3-f393-e0a9-e50e24dcca9e"

ROOM = "482913"
SERVER = "ws://127.0.0.1:8080"

# 注入用的坐标：数值刻意选得不像随手涂的，方便在历史里认出来
MARKS = [
    (11, 21, 31, 41, 0xF800, 2),
    (52, 62, 72, 82, 0x07E0, 2),
    (93, 13, 123, 43, 0x001F, 2),
    (144, 154, 164, 174, 0xFFE0, 2),
]


async def find_devices():
    devs = await BleakScanner.discover(timeout=12.0, return_adv=True)
    found = {}
    for addr, (d, adv) in devs.items():
        n = d.name or ""
        if n.startswith("KingVer"):
            found[n] = addr
    return found


class Bridge:
    """一台手机：一条 BLE 链路 + 一个 WS 连接，两个方向都转发。"""

    def __init__(self, name, addr, chunk=240):
        self.name = name
        self.addr = addr
        self.chunk = chunk
        self.client = None
        self.ws = None
        self.dec = Decoder()
        self.stats = {"ble_in": 0, "ws_in": 0, "ble_written": 0, "write_err": 0}
        self.up_pkts = []   # 设备自己发出来的报文，后面用来证明"反向也通了"
        self._tasks = []

    def _on_notify(self, _c, data: bytearray):
        pkts = self.dec.feed(bytes(data))
        if pkts:
            self.stats["ble_in"] += len(pkts)
            self.up_pkts.extend(pkts)
            if self.ws:
                asyncio.create_task(self._ws_send(pkts))

    async def _ws_send(self, pkts):
        try:
            for i in range(0, len(pkts), 6):
                await self.ws.send(frame(b"".join(pkts[i:i + 6])))
        except Exception:
            self.stats["write_err"] += 1

    async def start(self):
        import websockets

        self.ws = await websockets.connect(SERVER, ping_interval=20)
        await self.ws.send('{"t":"join","room":"%s","name":"%s"}' % (ROOM, self.name))
        hello = await self.ws.recv()
        print(f"  {self.name} 服务器: {hello}")

        self.client = BleakClient(self.addr, timeout=25)
        await self.client.connect()
        try:
            if self.client.mtu_size:
                self.chunk = max(36, min(240, self.client.mtu_size - 6))
        except Exception:
            pass
        await self.client.start_notify(TX, self._on_notify)
        self._tasks.append(asyncio.create_task(self._pump()))

    async def _pump(self):
        try:
            async for msg in self.ws:
                if isinstance(msg, str):
                    continue
                self.stats["ws_in"] += 1
                try:
                    await self.client.write_gatt_char(RX, msg, response=False)
                    self.stats["ble_written"] += len(msg)
                except Exception as e:
                    self.stats["write_err"] += 1
                    print(f"  {self.name} 写 BLE 失败: {e}")
        except Exception as e:
            print(f"  {self.name} WS 中断: {e}")

    async def stop(self):
        for t in self._tasks:
            t.cancel()
        try:
            if self.client and self.client.is_connected:
                await self.client.disconnect()
        except Exception:
            pass
        try:
            if self.ws:
                await self.ws.close()
        except Exception:
            pass


async def inject():
    """第三台设备：只往房间广播，不连板子。"""
    import websockets

    ws = await websockets.connect(SERVER, ping_interval=20)
    await ws.send('{"t":"join","room":"%s","name":"TESTER"}' % ROOM)
    hello = await ws.recv()
    print(f"  TESTER 服务器: {hello}")
    pkts = [make_pkt(CMD_DRAW, *m[:4], m[4], m[5], sender=b"TESTER") for m in MARKS]
    # 6 个报文一帧，模拟手机的批量下发
    for i in range(0, len(pkts), 6):
        await ws.send(frame(b"".join(pkts[i:i + 6])))
    await asyncio.sleep(0.3)
    await ws.close()


async def read_history(addr, seconds=6.0):
    """单独连上设备，要它把历史吐出来。"""
    pkts = []
    dec = Decoder()
    ev = asyncio.Event()

    def cb(_c, data):
        got = dec.feed(bytes(data))
        if got:
            pkts.extend(got)
            ev.set()

    async with BleakClient(addr, timeout=25) as c:
        await c.start_notify(TX, cb)
        await asyncio.sleep(0.4)  # 等它把连上时的 REQ_SYNC/心跳发完
        p = bytearray(36)
        p[0] = CMD_REQ_SYNC
        p[1:6] = b"PROBE"
        await c.write_gatt_char(RX, frame(bytes(p)), response=False)
        end = asyncio.get_event_loop().time() + seconds
        while asyncio.get_event_loop().time() < end:
            left = end - asyncio.get_event_loop().time()
            try:
                await asyncio.wait_for(ev.wait(), timeout=max(0.01, left))
            except asyncio.TimeoutError:
                break
            ev.clear()
    return pkts


async def main():
    print("扫描设备…")
    devs = await find_devices()
    if len(devs) < 2:
        print(f"只找到 {len(devs)} 块设备，需要两块：{devs}")
        return 1
    names = sorted(devs)[:2]
    a, b = names[0], names[1]
    print(f"  A={a} ({devs[a]})   B={b} ({devs[b]})")

    bridges = [Bridge("PC-A", devs[a]), Bridge("PC-B", devs[b])]
    print("建立链路…")
    for br in bridges:
        await br.start()
    await asyncio.sleep(1.0)

    print(f"向房间 {ROOM} 广播 {len(MARKS)} 条已知笔迹…")
    await inject()
    await asyncio.sleep(2.0)

    print("\n阶段一统计：")
    for br in bridges:
        s = br.stats
        print(f"  {br.name:<5} 设备上行 {s['ble_in']:>4} 包 → 已发 WS | "
              f"收到 WS {s['ws_in']:>2} 帧 → 写入设备 {s['ble_written']:>5} 字节，失败 {s['write_err']}")

    print("断开链路…")
    for br in bridges:
        await br.stop()
    await asyncio.sleep(1.5)

    # 对面设备自己画出来的笔迹（cmd=DRAW 才是真笔迹，心跳/同步请求不算）
    upstream = {}
    for br, dev_name in zip(bridges, (a, b)):
        upstream[dev_name] = [
            parse_pkt(p) for p in br.up_pkts if p[0] == CMD_DRAW
        ]

    print("\n阶段二：从设备历史里取证")
    ok = True
    for dev_name in (a, b):
        print(f"  {dev_name}:")
        pkts = await read_history(devs[dev_name])
        sync = [parse_pkt(p) for p in pkts if p[0] == CMD_SYNC_DATA]
        got = {(d["x0"], d["y0"], d["x1"], d["y1"]) for d in sync}
        hit = {(m[0], m[1], m[2], m[3]) for m in MARKS} & got
        print(f"    收到 {summarize(pkts)}")
        print(f"    历史里匹配 {len(hit)}/{len(MARKS)}")
        for m in MARKS:
            flag = "✓" if (m[0], m[1], m[2], m[3]) in got else "✗"
            print(f"      {flag} ({m[0]},{m[1]})→({m[2]},{m[3]})")
        if len(hit) != len(MARKS):
            ok = False

        # 反向：另一块板自己画出来的笔迹，应该在当前这块的历史里
        peer = b if dev_name == a else a
        peer_draws = upstream.get(peer, [])
        if peer_draws:
            peer_set = {(d["x0"], d["y0"], d["x1"], d["y1"]) for d in peer_draws}
            relayed = peer_set & got
            print(f"    反向：{peer} 自己画的 {len(peer_set)} 处笔画，"
                  f"本机历史里找到 {len(relayed)} 处")
            if not relayed:
                print("      [!] 反向没通 —— 对方画的东西没过来")
                ok = False
        else:
            print(f"    反向：{peer} 测试期间没画东西，跳过""")

    print("\n结果:", "两板都收到了房间里注入的笔迹，链路通" if ok else "有未通过项")

    print("\n结果:", "两板都收到了房间里注入的笔迹，链路通" if ok else "有未通过项")
    return 0 if ok else 2


if __name__ == "__main__":
    try:
        sys.exit(asyncio.run(main()))
    except KeyboardInterrupt:
        sys.exit(130)
