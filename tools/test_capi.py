#!/usr/bin/env python3
"""用 ctypes 直连 core/ 导出的 C ABI，验证固件侧那段胶水逻辑。

跑的是真正会被 ESP32 链接的那些函数（同一个 .rs，只是换了目标），
所以能提前发现"参数顺序错 / 容量算错 / 返回字节数不对"这类问题，
不用等烧录后靠屏幕猜。

    python core/target/release/kingver_core.dll   # 先 cargo rustc --crate-type cdylib --features capi,std --release
    python tools/test_capi.py
"""

import ctypes
import os
import struct
import sys

DLL = os.path.join(os.path.dirname(__file__), "..", "core", "target", "release", "kingver_core.dll")

lib = ctypes.CDLL(os.path.abspath(DLL))
lib.kv_pkt_size.restype = ctypes.c_size_t
lib.kv_max_payload.restype = ctypes.c_size_t
lib.kv_payload_limit.restype = ctypes.c_size_t
lib.kv_payload_limit.argtypes = [ctypes.c_int32]
lib.kv_packets_per_frame.restype = ctypes.c_size_t
lib.kv_packets_per_frame.argtypes = [ctypes.c_size_t]
lib.kv_write_header.restype = ctypes.c_size_t
lib.kv_write_header.argtypes = [ctypes.c_char_p, ctypes.c_size_t, ctypes.c_size_t]
lib.kv_dec_new.restype = ctypes.c_void_p
lib.kv_dec_free.argtypes = [ctypes.c_void_p]
lib.kv_dec_reset.argtypes = [ctypes.c_void_p]
lib.kv_dec_feed.restype = ctypes.c_size_t
lib.kv_dec_feed.argtypes = [ctypes.c_void_p, ctypes.c_char_p, ctypes.c_size_t, ctypes.c_char_p, ctypes.c_size_t]

# 报文读写：不写 argtypes，ctypes 会把指针当 int 传，64 位下被截断
lib.kv_pkt_cmd.restype = ctypes.c_uint8
lib.kv_pkt_cmd.argtypes = [ctypes.c_void_p]
lib.kv_pkt_set_cmd.argtypes = [ctypes.c_void_p, ctypes.c_uint8]
lib.kv_pkt_coord.restype = ctypes.c_int32
lib.kv_pkt_coord.argtypes = [ctypes.c_void_p, ctypes.c_size_t]
lib.kv_pkt_set_coord.argtypes = [ctypes.c_void_p, ctypes.c_size_t, ctypes.c_int32]
lib.kv_pkt_color565.restype = ctypes.c_uint16
lib.kv_pkt_color565.argtypes = [ctypes.c_void_p]
lib.kv_pkt_set_color565.argtypes = [ctypes.c_void_p, ctypes.c_uint16]
lib.kv_rgb565_to_argb.restype = ctypes.c_uint32
lib.kv_rgb565_to_argb.argtypes = [ctypes.c_uint16]

PKT = lib.kv_pkt_size()
fails = []


def check(name, ok, detail=""):
    print(("  OK   " if ok else "  FAIL ") + name + (("  " + detail) if detail else ""))
    if not ok:
        fails.append(name)


def draw_pkt(idx):
    """造一个 36 字节报文：cmd=1, x0=idx, color=0xFFFF"""
    p = bytearray(PKT)
    p[0] = 1
    struct.pack_into("<h", p, 18, idx & 0x7FFF)
    struct.pack_into("<H", p, 26, 0xFFFF)
    p[28] = 2
    return bytes(p)


def frame(pkts):
    pl = b"".join(pkts)
    return bytes([0xAA, len(pl) & 0xFF, (len(pl) >> 8) & 0xFF]) + pl


def feed_all(dec, blob, chunk=288):
    """完全照抄 ble_transport.cpp parseRx() 的分块循环"""
    out = ctypes.create_string_buffer(PKT * 8)
    got = []
    done = 0
    while done < len(blob):
        part = blob[done:done + chunk]
        n = lib.kv_dec_feed(dec, part, len(part), out, len(out))
        done += len(part)
        for off in range(0, n, PKT):
            got.append(out.raw[off:off + PKT])
    return got


print("crate 常量: PKT=%d MAX_PAYLOAD=%d" % (PKT, lib.kv_max_payload()))
check("报文长度是 36", PKT == 36)

print("\n[1] MTU 规则")
for mtu, want_pkts in [(23, 1), (185, 4), (247, 6), (517, 14)]:
    lim = lib.kv_payload_limit(mtu)
    per = lib.kv_packets_per_frame(lim)
    check("MTU %d -> 载荷 %d, 每帧 %d 报文" % (mtu, lim, per), per == want_pkts)

print("\n[2] 帧头")
buf = ctypes.create_string_buffer(3)
n = lib.kv_write_header(buf, 3, 6)
check("6 个报文的帧头", n == 3 and buf.raw == bytes([0xAA, 216, 0]), buf.raw.hex())
check("容量不足返回 0", lib.kv_write_header(buf, 2, 6) == 0)

print("\n[3] 解码：一次喂 12 个报文（MTU 247 下 2 帧）")
dec = lib.kv_dec_new()
blob = frame([draw_pkt(i) for i in range(6)]) + frame([draw_pkt(i) for i in range(6, 12)])
got = feed_all(dec, blob)
check("切出 12 个报文", len(got) == 12, str(len(got)))
check("内容对得上", [struct.unpack_from("<h", p, 18)[0] for p in got] == list(range(12)))
lib.kv_dec_free(dec)

print("\n[4] 解码：一个报文跨 3 次写入（MTU=23 的真实情况）")
dec = lib.kv_dec_new()
one = frame([draw_pkt(7)])
got = feed_all(dec, one, chunk=7)
check("跨帧重组成功", len(got) == 1 and struct.unpack_from("<h", got[0], 18)[0] == 7)
lib.kv_dec_free(dec)

print("\n[5] 解码：前面塞垃圾字节")
dec = lib.kv_dec_new()
got = feed_all(dec, b"\x00\x12\xff" + frame([draw_pkt(3)]))
check("靠帧头自愈", len(got) == 1)
lib.kv_dec_free(dec)

print("\n[6] 解码：一次喂 1024 字节（塞满 rxRaw）")
dec = lib.kv_dec_new()
big = b"".join(frame([draw_pkt(i)]) for i in range(28))  # 28 * 39 = 1092
got = feed_all(dec, big[:1024])
# 1024 字节里最多能出多少个完整报文：按帧边界算
check("大包不丢不乱", len(got) >= 26, "得到 %d 个" % len(got))
lib.kv_dec_free(dec)

print("\n[7] reset 清掉半截帧")
dec = lib.kv_dec_new()
half = frame([draw_pkt(1)])[:20]
feed_all(dec, half)
lib.kv_dec_reset(dec)
got = feed_all(dec, frame([draw_pkt(2)]))
check("reset 后仍能正常解", len(got) == 1 and struct.unpack_from("<h", got[0], 18)[0] == 2)
lib.kv_dec_free(dec)

print("\n[8] 报文读写")
p = bytearray(PKT)
pb = ctypes.create_string_buffer(bytes(p), PKT)
lib.kv_pkt_set_cmd(pb, 5)
lib.kv_pkt_set_coord(pb, 2, 123)
lib.kv_pkt_set_color565(pb, 0xF800)
check("set_cmd/get_cmd", lib.kv_pkt_cmd(pb) == 5)
check("set_coord/get_coord", lib.kv_pkt_coord(pb, 2) == 123)
check("565 原样读回", lib.kv_pkt_color565(pb) == 0xF800)
check("565->ARGB 纯红", lib.kv_rgb565_to_argb(0xF800) == 0xFFFF0000)

print()
if fails:
    print("失败 %d 项: %s" % (len(fails), ", ".join(fails)))
    sys.exit(1)
print("全部通过")
