//! 线上协议：帧 <-> 报文。
//!
//!   帧   = 0xAA | len_lo | len_hi | payload[len]
//!   报文 = 固定 36 字节，payload 里首尾相接，帧边界与报文边界无关
//!
//! 接收方把 payload 逐字节追加进重组缓冲，攒够 36 字节就切出一个报文。
//! 这样做的好处：
//!   - MTU=23（默认）时一帧只装 17 字节，一个报文跨 3 帧也能工作；
//!   - MTU=247 时一帧装 241 字节 = 6 个报文，同步 1500 笔只需 250 次 notify；
//!   - 不需要「单包帧 / 批量帧」两套格式，服务端也不用理解报文语义。

use alloc::vec::Vec;

pub const PKT: usize = 36;
pub const MAGIC: u8 = 0xAA;
pub const HDR: usize = 3;
pub const MAX_PAYLOAD: usize = 512;

/// 一帧的载荷上限，由 MTU 算出来。
///
/// MTU 减掉 ATT 头（3 字节）+ 帧头（3 字节），但**至少保证能装一个报文**——
/// 否则 MTU=23（没协商成功）时算出 11 字节，一个报文都装不下，数据会全卡在
/// 编码环节，表现为「连上了但什么都不同步」。
pub fn payload_limit(mtu: i32) -> usize {
    if mtu <= 0 {
        return PKT;
    }
    ((mtu as usize).saturating_sub(6)).max(PKT)
}

/// 一帧最多塞几个报文。
pub fn packets_per_frame(max_payload: usize) -> usize {
    (max_payload.max(PKT)) / PKT
}

/// 把字节流切成 36 字节报文。
///
/// 容错策略：遇到非 0xAA 就前进一个字节重新找帧头；长度非法同样跳过，
/// 这样即使中间丢了一帧，也能靠帧头同步自动恢复，不需要重启连接。
pub struct FrameDecoder {
    raw: Vec<u8>,
    asm: Vec<u8>,
}

impl Default for FrameDecoder {
    fn default() -> Self {
        Self::new()
    }
}

impl FrameDecoder {
    pub fn new() -> Self {
        Self {
            raw: Vec::with_capacity(1024),
            asm: Vec::with_capacity(PKT * 2),
        }
    }

    pub fn reset(&mut self) {
        self.raw.clear();
        self.asm.clear();
    }

    /// 喂一段字节，切出来的完整报文追加进 `out`（不清空调用方的 out）。
    pub fn feed(&mut self, data: &[u8], out: &mut Vec<[u8; PKT]>) {
        if data.is_empty() {
            return;
        }

        // 缓冲上限保护：正常不会到，除非对端发了垃圾
        if self.raw.len() + data.len() > 64 * 1024 {
            let keep = self.raw.len().min(4096);
            let start = self.raw.len() - keep;
            self.raw.drain(..start);
        }
        self.raw.extend_from_slice(data);

        let mut pos = 0usize;
        while pos < self.raw.len() {
            if self.raw[pos] != MAGIC {
                pos += 1;
                continue;
            }
            if self.raw.len() - pos < HDR {
                break;
            }
            let plen = self.raw[pos + 1] as usize | ((self.raw[pos + 2] as usize) << 8);
            // 报文固定 36 字节，帧长必须是它的整数倍。
            // 这一条在 MTU 很小时很有用：一帧要拆成几个 BLE 包发，中途丢一片就会
            // 让后面的帧头被当成载荷吃进去。长度对不上就只前进一个字节重新找帧头，
            // 比等满 36 字节解出一条垃圾笔画强。
            if plen == 0 || plen > MAX_PAYLOAD || plen % PKT != 0 {
                pos += 1;
                continue;
            }
            if self.raw.len() - pos < HDR + plen {
                break;
            }
            let payload = &self.raw[pos + HDR..pos + HDR + plen];
            for &b in payload {
                self.asm.push(b);
                if self.asm.len() == PKT {
                    let mut pkt = [0u8; PKT];
                    pkt.copy_from_slice(&self.asm);
                    out.push(pkt);
                    self.asm.clear();
                }
            }
            pos += HDR + plen;
        }

        if pos > 0 {
            self.raw.drain(..pos);
        }
    }
}

/// 写 3 字节帧头。`n_pkts` 个报文装一帧，返回写了多少字节（固定 3）。
///
/// 固件侧的发送队列是按报文存的，只需要这个函数来保证帧头格式和
/// 「一帧装几个」这个决定不出现第二份实现。
pub fn write_header(out: &mut [u8], n_pkts: usize) -> Option<usize> {
    let plen = n_pkts.checked_mul(PKT)?;
    if out.len() < HDR || plen == 0 || plen > MAX_PAYLOAD {
        return None;
    }
    out[0] = MAGIC;
    out[1] = (plen & 0xFF) as u8;
    out[2] = (plen >> 8) as u8;
    Some(HDR)
}

/// 把报文封成帧，追加到 `out`（已经是「帧字节流」的形态，可直接写 socket / notify）。
pub fn encode_into(packets: &[[u8; PKT]], max_payload: usize, out: &mut Vec<u8>) {
    if packets.is_empty() {
        return;
    }
    let per = packets_per_frame(max_payload);
    for chunk in packets.chunks(per) {
        out.push(MAGIC);
        let plen = chunk.len() * PKT;
        out.push((plen & 0xFF) as u8);
        out.push((plen >> 8) as u8);
        for p in chunk {
            out.extend_from_slice(p);
        }
    }
}

/// 便捷版：一帧一个 Vec。
pub fn encode(packets: &[[u8; PKT]], max_payload: usize) -> Vec<Vec<u8>> {
    let mut frames: Vec<Vec<u8>> = Vec::new();
    if packets.is_empty() {
        return frames;
    }
    let per = packets_per_frame(max_payload);
    for chunk in packets.chunks(per) {
        let mut f = Vec::with_capacity(HDR + chunk.len() * PKT);
        f.push(MAGIC);
        let plen = chunk.len() * PKT;
        f.push((plen & 0xFF) as u8);
        f.push((plen >> 8) as u8);
        for p in chunk {
            f.extend_from_slice(p);
        }
        frames.push(f);
    }
    frames
}

#[cfg(test)]
mod tests {
    use super::*;

    fn count_frames(buf: &[u8]) -> usize {
        let mut n = 0;
        let mut i = 0;
        while i + HDR <= buf.len() {
            assert_eq!(buf[i], MAGIC);
            let plen = buf[i + 1] as usize | ((buf[i + 2] as usize) << 8);
            i += HDR + plen;
            n += 1;
        }
        assert_eq!(i, buf.len());
        n
    }

    #[test]
    fn splits_frames_and_packets() {
        let packets: Vec<[u8; PKT]> = (0..7)
            .map(|i| {
                let mut p = [0u8; PKT];
                p[0] = i as u8;
                p
            })
            .collect();
        let frames = encode(&packets, PKT * 3);
        assert_eq!(frames.len(), 3);

        let mut dec = FrameDecoder::new();
        let mut got = Vec::new();
        for f in frames {
            dec.feed(&f, &mut got);
        }
        assert_eq!(got.len(), 7);
        assert_eq!(got[6][0], 6);
    }

    #[test]
    fn recovers_from_garbage() {
        let mut dec = FrameDecoder::new();
        let mut p = [0u8; PKT];
        p[0] = 1;
        let mut junk = vec![0x00, 0xFF, 0x12];
        junk.push(MAGIC);
        junk.extend_from_slice(&(PKT as u16).to_le_bytes());
        junk.extend_from_slice(&p);

        let mut got = Vec::new();
        dec.feed(&junk, &mut got);
        assert_eq!(got.len(), 1);
    }

    #[test]
    fn tiny_mtu_still_one_packet() {
        // MTU=23 -> max_payload 本来只有 17，装不下一个报文，但必须保证能出一个
        assert_eq!(payload_limit(23), PKT);
        let packets = vec![[7u8; PKT]; 2];
        let frames = encode(&packets, payload_limit(23));
        assert_eq!(frames.len(), 2);
        assert_eq!(frames[0].len(), HDR + PKT);
    }

    #[test]
    fn frame_split_across_notify_still_decodes() {
        // MTU=23 时一包只带 20 字节，39 字节的帧被拆成 20 + 19 两包发。
        // 接收端不能假设「一包一帧」，否则 MTU 没谈上去就整条链路瘫痪。
        let packets = vec![[9u8; PKT]; 2];
        let frames = encode(&packets, payload_limit(23));

        // 模拟真正的传输：一帧切成多个 ≤20 字节的包，逐包喂进去
        let mut dec = FrameDecoder::new();
        let mut got = Vec::new();
        for f in &frames {
            for chunk in f.chunks(20) {
                dec.feed(chunk, &mut got);
            }
        }
        assert_eq!(got.len(), 2);
        assert_eq!(got[1][0], 9);
    }

    #[test]
    fn header_matches_encode() {
        let mut buf = [0u8; 3];
        assert_eq!(write_header(&mut buf, 6), Some(3));
        let mut out = Vec::new();
        encode_into(&[[0u8; PKT]; 6], 241, &mut out);
        assert_eq!(&out[..3], &buf);
    }

    #[test]
    fn encode_into_matches_encode() {
        let packets = vec![[3u8; PKT]; 10];
        let a = encode(&packets, 247);
        let mut b = Vec::new();
        encode_into(&packets, 247, &mut b);
        let merged: Vec<u8> = a.iter().flat_map(|f| f.iter().copied()).collect();
        assert_eq!(b, merged);
        assert_eq!(count_frames(&b), 2); // 241/36 = 6 -> 6 + 4
    }
}
