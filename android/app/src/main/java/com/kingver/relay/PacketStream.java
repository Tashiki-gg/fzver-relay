package com.kingver.relay;

import java.util.ArrayList;
import java.util.List;

/**
 * 线上协议解析器（与设备端 transport.h 完全对称）
 *
 *   帧 = 0xAA | len_lo | len_hi | payload[len]
 *
 * payload 是 36 字节报文首尾相接的字节流，帧边界与报文边界无关。
 * 手机这一层做「报文级归一化」：不管 BLE 侧帧多大、WS 侧最大多少，
 * 都先还原成 36 字节报文，再按自己的上限重新分帧。这样两端 MTU 不一致也不会出问题。
 */
public class PacketStream {

    public static final int PKT = 36;
    public static final int MAGIC = 0xAA;
    public static final int MAX_PAYLOAD = 512;

    private byte[] raw = new byte[8192];
    private int rawLen = 0;
    private final byte[] asm = new byte[PKT];
    private int asmLen = 0;

    public List<byte[]> feed(byte[] data, int n) {
        List<byte[]> out = new ArrayList<>();
        if (data == null || n <= 0) return out;

        if (rawLen + n > raw.length) {
            int keep = Math.min(rawLen, raw.length / 2);
            System.arraycopy(raw, rawLen - keep, raw, 0, keep);
            rawLen = keep;
        }
        System.arraycopy(data, 0, raw, rawLen, n);
        rawLen += n;

        int pos = 0;
        while (pos < rawLen) {
            if ((raw[pos] & 0xFF) != MAGIC) { pos++; continue; }
            if (rawLen - pos < 3) break;

            int plen = (raw[pos + 1] & 0xFF) | ((raw[pos + 2] & 0xFF) << 8);
            if (plen == 0 || plen > MAX_PAYLOAD) { pos++; continue; }
            if (rawLen - pos < 3 + plen) break;

            for (int i = 0; i < plen; i++) {
                asm[asmLen++] = raw[pos + 3 + i];
                if (asmLen == PKT) {
                    out.add(asm.clone());
                    asmLen = 0;
                }
            }
            pos += 3 + plen;
        }

        if (pos > 0) {
            System.arraycopy(raw, pos, raw, 0, rawLen - pos);
            rawLen -= pos;
        }
        return out;
    }

    public void reset() { rawLen = 0; asmLen = 0; }

    /** 把若干 36 字节报文封成不超过 maxPayload 的帧 */
    public static List<byte[]> encode(List<byte[]> packets, int maxPayload) {
        List<byte[]> frames = new ArrayList<>();
        if (packets == null || packets.isEmpty()) return frames;

        int per = Math.max(1, maxPayload / PKT);
        for (int i = 0; i < packets.size(); i += per) {
            int cnt = Math.min(per, packets.size() - i);
            int plen = cnt * PKT;
            byte[] f = new byte[3 + plen];
            f[0] = (byte) MAGIC;
            f[1] = (byte) (plen & 0xFF);
            f[2] = (byte) ((plen >> 8) & 0xFF);
            for (int k = 0; k < cnt; k++) {
                System.arraycopy(packets.get(i + k), 0, f, 3 + k * PKT, PKT);
            }
            frames.add(f);
        }
        return frames;
    }
}
