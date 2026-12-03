#!/usr/bin/env python3
"""真机协议探针：直接连一块设备，验证共享内核（Rust core）在设备侧是否真的工作。

为什么这样测：设备端除了 "[BLE] advertising" 之外没有任何日志，肉眼看不到屏幕，
所以只能靠协议本身自证。做法是一个完整的来回：

    1. 连上后设备主动发 REQ_SYNC        -> 证明上行编码（kv_write_header/kv_pkt_*）可用
    2. 等 3 秒，应该收到 HEARTBEAT      -> 证明周期发送没被队列卡死
    3. 我们下发若干条已知坐标的 DRAW    -> 设备 addToHistory
    4. 我们再发 REQ_SYNC，设备把历史按 SYNC_CLEAR + SYNC_DATA 吐回来
    5. 比对回吐的坐标与第 3 步发的坐标  -> 一致即证明下行解码 + 36 字节布局正确

第 4 步依赖设备已经设置过用户名（isNaming 为假），没设过名时设备不会回吐，
探针会明确提示这一点而不是误报失败。

用法：
    python tools/ble_probe.py                 # 自动找 KingVer-*
    python tools/ble_probe.py --name KingVer-83F8
    python tools/ble_probe.py --garbage       # 额外测垃圾字节自愈
"""
import argparse
import asyncio
import struct
import sys

from bleak import BleakClient, BleakScanner

SVC = "6e400001-b5a3-f393-e0a9-e50e24dcca9e"
RX = "6e400002-b5a3-f393-e0a9-e50e24dcca9e"   # 写：PC → 设备
TX = "6e400003-b5a3-f393-e0a9-e50e24dcca9e"   # 通知：设备 → PC

PKT = 36
MAGIC = 0xAA

CMD_DRAW = 1
CMD_CLEAR = 2
CMD_HEARTBEAT = 3
CMD_REQ_SYNC = 4
CMD_SYNC_DATA = 5
CMD_SYNC_CLEAR = 6

CMD_NAME = {
    CMD_DRAW: "DRAW", CMD_CLEAR: "CLEAR", CMD_HEARTBEAT: "HEARTBEAT",
    CMD_REQ_SYNC: "REQ_SYNC", CMD_SYNC_DATA: "SYNC_DATA", CMD_SYNC_CLEAR: "SYNC_CLEAR",
}


def make_pkt(cmd, x0=0, y0=0, x1=0, y1=0, color=0, t=0, sender=b"PROBE"):
    p = bytearray(PKT)
    p[0] = cmd
    name = sender[:15]
    p[1:1 + len(name)] = name
    struct.pack_into("<hhhhHB", p, 18, x0, y0, x1, y1, color, t)
    return bytes(p)


def parse_pkt(b):
    cmd = b[0]
    sender = b[1:16].split(b"\x00")[0].decode("utf-8", "replace")
    x0, y0, x1, y1, color, t = struct.unpack_from("<hhhhHB", b, 18)
    return dict(cmd=cmd, sender=sender, x0=x0, y0=y0, x1=x1, y1=y1, color=color, t=t)


def frame(payload):
    return bytes([MAGIC, len(payload) & 0xFF, len(payload) >> 8]) + payload


class Decoder:
    """0xAA + len16 分帧 → 36 字节报文。故意写得和 core/codec.rs 独立，
    这样它验的是设备产出，而不是拿同一份实现自证。"""

    def __init__(self):
        self.buf = b""
        self.dropped = 0

    def feed(self, data):
        self.buf += data
        out = []
        while True:
            i = self.buf.find(bytes([MAGIC]))
            if i < 0:
                self.dropped += len(self.buf)
                self.buf = b""
                break
            if i > 0:
                self.dropped += i
                self.buf = self.buf[i:]
            if len(self.buf) < 3:
                break
            plen = self.buf[1] | (self.buf[2] << 8)
            if plen == 0 or plen > 512:
                self.dropped += 1
                self.buf = self.buf[1:]
                continue
            if len(self.buf) < 3 + plen:
                break
            payload = self.buf[3:3 + plen]
            self.buf = self.buf[3 + plen:]
            for off in range(0, len(payload) - PKT + 1, PKT):
                out.append(payload[off:off + PKT])
        return out


class Probe:
    def __init__(self, client, chunk):
        self.client = client
        self.chunk = chunk
        self.dec = Decoder()
        self.packets = []
        self.new = asyncio.Event()

    def on_notify(self, _c, data: bytearray):
        got = self.dec.feed(bytes(data))
        if got:
            self.packets.extend(got)
            self.new.set()

    async def wait(self, secs):
        end = asyncio.get_event_loop().time() + secs
        while asyncio.get_event_loop().time() < end:
            left = end - asyncio.get_event_loop().time()
            try:
                await asyncio.wait_for(self.new.wait(), timeout=max(0.01, left))
            except asyncio.TimeoutError:
                break
            self.new.clear()
        return self.packets

    async def send(self, packets: bytes):
        per = max(1, (self.chunk - 3) // PKT)
        for i in range(0, len(packets), PKT * per):
            chunk = packets[i:i + PKT * per]
            await self.client.write_gatt_char(RX, frame(chunk), response=False)


def summarize(pkts):
    hist = {}
    for b in pkts:
        c = b[0]
        hist[c] = hist.get(c, 0) + 1
    return ", ".join(f"{CMD_NAME.get(c, c)}x{n}" for c, n in sorted(hist.items())) or "无"


async def find(name):
    print("扫描设备…")
    devs = await BleakScanner.discover(timeout=12.0, return_adv=True)
    for addr, (d, adv) in devs.items():
        n = d.name or ""
        uuids = [u.lower() for u in (adv.service_uuids or [])]
        if (name and n == name) or (not name and (n.startswith("KingVer") or SVC in uuids)):
            print(f"  找到 {n} ({addr})")
            return addr, n
    return None, None


async def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--name", help="设备名，如 KingVer-83F8；不填取第一个 KingVer-*")
    ap.add_argument("--garbage", action="store_true", help="额外验证垃圾字节自愈")
    args = ap.parse_args()

    addr, dev = await find(args.name)
    if not addr:
        print("没找到设备")
        return 1

    ok = True
    async with BleakClient(addr, timeout=25) as client:
        mtu = 23
        try:
            if client.mtu_size:
                mtu = client.mtu_size
        except Exception:
            pass
        chunk = max(PKT, min(240, mtu - 6))
        print(f"已连接 {dev}  MTU={mtu}  每帧载荷上限={chunk}")

        probe = Probe(client, chunk)
        await client.start_notify(TX, probe.on_notify)

        # --- 1. 连上后设备应主动发 REQ_SYNC ---
        got = await probe.wait(3.0)
        print(f"[1] 连上后 3 秒内收到: {summarize(got)}")
        has_sync = any(b[0] == CMD_REQ_SYNC for b in got)
        has_hb = any(b[0] == CMD_HEARTBEAT for b in got)
        print(f"    REQ_SYNC {'✓' if has_sync else '✗'}   HEARTBEAT {'✓' if has_hb else '✗'}")
        if not has_sync:
            ok = False
            print("    设备没在上行发 REQ_SYNC —— 上行编码有问题")

        # --- 2. 下发已知坐标，之后靠回吐校验 ---
        marks = [
            (11, 21, 31, 41, 0xF800, 2),
            (52, 62, 72, 82, 0x07E0, 2),
            (93, 13, 123, 43, 0x001F, 2),
            (144, 154, 164, 174, 0xFFE0, 2),
        ]
        down = b"".join(make_pkt(CMD_DRAW, x0, y0, x1, y1, col, t) for x0, y0, x1, y1, col, t in marks)
        before = len(probe.packets)
        await probe.send(down)
        print(f"[2] 已下发 {len(marks)} 条 DRAW")

        if args.garbage:
            # 只放真正的噪声：5 个不含 0xAA 的字节 + 一个 len=0 的非法帧头。
            # 注意别在这里塞"声明长度和实际字节数不符"的伪帧——那 36 字节对齐后
            # 会拼出看起来合法的报文，可能被当成 CLEAR 把历史清掉，测的就不是自愈了。
            junk = b"\x11\x22\x33\x44\x55" + b"\xAA\x00\x00"
            await probe.send(junk)
            await probe.send(make_pkt(CMD_DRAW, 201, 31, 211, 41, 0x07FF, 2))
            print("[2b] 已注入噪声字节 + 一条有效报文")

        await probe.wait(0.6)

        # --- 3. 请求同步，让设备把历史吐回来 ---
        await probe.send(make_pkt(CMD_REQ_SYNC))
        echo = await probe.wait(4.0)
        tail = echo[before:]
        sync = [parse_pkt(b) for b in tail if b[0] == CMD_SYNC_DATA]
        print(f"[3] REQ_SYNC 后收到: {summarize(tail)}")

        if not sync:
            print("    [!] 设备没有回吐历史。最可能是它还没设置过用户名（isNaming 为真），")
            print("        此时固件不发同步。在设备屏幕上先取个名字再跑一次即可。")
            ok = False
        else:
            got_set = {(d["x0"], d["y0"], d["x1"], d["y1"]) for d in sync}
            want = {(m[0], m[1], m[2], m[3]) for m in marks}
            hit = want & got_set
            print(f"[4] 回吐 {len(sync)} 条历史，坐标匹配 {len(hit)}/{len(want)}")
            for m in marks:
                mark = "✓" if (m[0], m[1], m[2], m[3]) in got_set else "✗"
                print(f"    {mark} ({m[0]},{m[1]})→({m[2]},{m[3]})")
            if len(hit) != len(want):
                ok = False
                print("    坐标对不上 —— 下行解码或 36 字节布局有问题")

            if args.garbage:
                if (201, 31, 211, 41) in got_set:
                    print("[5] 垃圾字节后仍正确解出后续报文 ✓  (自愈正常)")
                else:
                    ok = False
                    print("[5] 垃圾字节之后那条报文丢了 —— 解码器没能自愈 ✗")

        # 全程不该断连
        print(f"    链路仍连接: {'✓' if client.is_connected else '✗'}")
        ok = ok and client.is_connected

    print("\n结果:", "全部通过" if ok else "有未通过项")
    return 0 if ok else 2


if __name__ == "__main__":
    try:
        sys.exit(asyncio.run(main()))
    except KeyboardInterrupt:
        sys.exit(130)
