//! 一条链路的两端处理：字节进来 → 报文 → 画布 → 报文出去。
//!
//! App 的 Engine（JNI 层）就是 `Link` + 线程安全 + 回调；固件不需要整条 Link
//! （它自己管队列和绘制），只用 codec/packet 两层。逻辑本身放这里，
//! 是为了让「进帧 → 出帧 + 出笔画」这条主干能在宿主上直接跑测试。

use alloc::vec::Vec;

use crate::canvas::History;
use crate::codec::{encode_into, packets_per_frame, payload_limit, FrameDecoder, PKT};
use crate::packet::{self, parse, Stroke};

#[derive(Clone, Copy, Default, Debug)]
pub struct Stats {
    pub up_packets: u64,
    pub down_packets: u64,
    pub strokes: u64,
    pub clears: u64,
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Side {
    /// 设备 → 手机（上行，要转给服务器）
    Ble,
    /// 服务器 → 手机（下行，要写回设备）
    Cloud,
}

pub struct Link {
    ble: FrameDecoder,
    cloud: FrameDecoder,
    pub canvas: History,
    pub stats: Stats,
    /// 收到过 `REQ_SYNC`（对端要画面）。调用方用 `take_resync_request` 取走并清零。
    resync_requested: bool,
    // 复用的报文缓冲，避免每帧都重新分配
    scratch: Vec<[u8; PKT]>,
}

impl Link {
    pub fn new(history_cap: usize) -> Self {
        Self {
            ble: FrameDecoder::new(),
            cloud: FrameDecoder::new(),
            canvas: History::new(history_cap),
            stats: Stats::default(),
            resync_requested: false,
            scratch: Vec::with_capacity(16),
        }
    }

    /// 对端请求过补画面吗？取走即清零，避免同一次请求被重复回答。
    pub fn take_resync_request(&mut self) -> bool {
        core::mem::replace(&mut self.resync_requested, false)
    }

    /// 画布内容版本号。调用方拿它判断「这份画布是不是已经推给过对端」。
    pub fn canvas_version(&self) -> u64 {
        self.canvas.version()
    }

    /// 消化一段字节。
    ///
    /// - `strokes`：本次解析出的绘制指令（追加，调用方自己保证已清空）
    /// - `frames`：按对端 MTU 重新封好的帧（追加）
    ///
    /// 两侧解码器独立，上行丢一帧不会污染下行的重组缓冲。
    pub fn ingest(
        &mut self,
        side: Side,
        data: &[u8],
        mtu: i32,
        strokes: &mut Vec<Stroke>,
        frames: &mut Vec<Vec<u8>>,
    ) {
        if data.is_empty() {
            return;
        }

        let mut pkts = core::mem::take(&mut self.scratch);
        pkts.clear();
        match side {
            Side::Ble => self.ble.feed(data, &mut pkts),
            Side::Cloud => self.cloud.feed(data, &mut pkts),
        };

        if !pkts.is_empty() {
            match side {
                Side::Ble => self.stats.up_packets += pkts.len() as u64,
                Side::Cloud => self.stats.down_packets += pkts.len() as u64,
            }

            for p in &pkts {
                // REQ_SYNC 不是绘制指令，parse() 会把它丢掉，所以要在解析前记一笔。
                if side == Side::Ble && p[0] == crate::packet::CMD_REQ_SYNC {
                    self.resync_requested = true;
                }
                let Some(s) = parse(p) else { continue };
                if self.canvas.apply(&s) {
                    self.stats.clears += 1;
                } else {
                    self.stats.strokes += 1;
                }
                strokes.push(s);
            }

            let limit = payload_limit(mtu);
            let per = packets_per_frame(limit);
            for chunk in pkts.chunks(per) {
                let mut f = Vec::with_capacity(3 + chunk.len() * PKT);
                encode_into(chunk, limit, &mut f);
                frames.push(f);
            }
        }

        self.scratch = pkts;
    }

    pub fn snapshot_into(&self, out: &mut Vec<i32>) {
        self.canvas.snapshot_into(out);
    }

    /// 画布上现有多少条笔画。
    pub fn canvas_len(&self) -> usize {
        self.canvas.len()
    }

    /// 把本机画布重新播给对方（设备刚连上，或对端发 REQ_SYNC 时）。
    ///
    /// 先一条 SYNC_CLEAR 再逐条 SYNC_DATA：只补不删的话，对端多出来的旧笔迹
    /// 永远擦不掉，两边会越走越不一致。
    ///
    /// 返回写入的报文条数（0 表示画布是空的，什么都没发）。
    pub fn resync_packets(&self, name: &[u8], out: &mut Vec<[u8; PKT]>) -> usize {
        if self.canvas.is_empty() {
            return 0;
        }

        let mut clr = [0u8; PKT];
        packet::set_cmd(&mut clr, packet::CMD_SYNC_CLEAR);
        packet::set_sender(&mut clr, name);
        out.push(clr);

        for s in self.canvas.iter() {
            let mut p = [0u8; PKT];
            packet::set_cmd(&mut p, packet::CMD_SYNC_DATA);
            packet::set_sender(&mut p, name);
            packet::set_coord(&mut p, 0, s.x0 as i16);
            packet::set_coord(&mut p, 1, s.y0 as i16);
            packet::set_coord(&mut p, 2, s.x1 as i16);
            packet::set_coord(&mut p, 3, s.y1 as i16);
            packet::set_color565(&mut p, packet::argb_to_rgb565(s.argb));
            packet::set_thickness(&mut p, s.t.max(1) as u8);
            out.push(p);
        }

        out.len()
    }

    pub fn clear_canvas(&mut self) {
        self.canvas.clear();
    }

    /// 链路重连时清掉半截帧，不然旧残余会拼进新报文
    pub fn reset_links(&mut self) {
        self.ble.reset();
        self.cloud.reset();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::codec::MAGIC;
    use crate::packet::{
        set_cmd, set_color565, set_coord, set_sender, CMD_CLEAR, CMD_DRAW, CMD_REQ_SYNC,
        CMD_SYNC_CLEAR, CMD_SYNC_DATA,
    };

    fn draw_packet(x0: i16, y0: i16, x1: i16, y1: i16, color: u16, t: u8) -> [u8; PKT] {
        let mut p = [0u8; PKT];
        set_cmd(&mut p, CMD_DRAW);
        set_sender(&mut p, b"dev1");
        set_coord(&mut p, 0, x0);
        set_coord(&mut p, 1, y0);
        set_coord(&mut p, 2, x1);
        set_coord(&mut p, 3, y1);
        set_color565(&mut p, color);
        crate::packet::set_thickness(&mut p, t);
        p
    }

    fn frame_of(packets: &[[u8; PKT]]) -> Vec<u8> {
        let mut f = vec![MAGIC, 0, 0];
        let plen = packets.len() * PKT;
        f[1] = (plen & 0xFF) as u8;
        f[2] = (plen >> 8) as u8;
        for p in packets {
            f.extend_from_slice(p);
        }
        f
    }

    #[test]
    fn ble_in_goes_out_to_cloud_and_canvas() {
        let mut link = Link::new(64);
        let pkts = vec![
            draw_packet(10, 10, 20, 20, 0xFFFF, 2),
            draw_packet(20, 20, 30, 30, 0xF800, 2),
            draw_packet(30, 30, 40, 40, 0x001F, 3),
        ];
        let mut strokes = Vec::new();
        let mut frames = Vec::new();
        link.ingest(Side::Ble, &frame_of(&pkts), 247, &mut strokes, &mut frames);

        assert_eq!(strokes.len(), 3);
        assert_eq!(strokes[0].x0, 10);
        assert_eq!(strokes[1].argb, 0xFFFF_0000u32 as i32); // 0xF800 纯红
        assert_eq!(strokes[2].argb, 0xFF00_00FFu32 as i32); // 0x001F 纯蓝

        // MTU 247 -> 241 字节载荷，3 个报文一帧装得下
        assert_eq!(frames.len(), 1);
        assert_eq!(link.stats.up_packets, 3);
        assert_eq!(link.canvas.len(), 3);
    }

    #[test]
    fn tiny_mtu_reencodes_per_packet() {
        let mut link = Link::new(64);
        let pkts = vec![draw_packet(0, 0, 1, 1, 0xFFFF, 2); 3];
        let mut strokes = Vec::new();
        let mut frames = Vec::new();
        link.ingest(Side::Ble, &frame_of(&pkts), 23, &mut strokes, &mut frames);
        assert_eq!(frames.len(), 3);
    }

    #[test]
    fn cloud_in_goes_out_to_ble() {
        let mut link = Link::new(64);
        let pkts = vec![draw_packet(1, 2, 3, 4, 0x07E0, 2)];
        let mut strokes = Vec::new();
        let mut frames = Vec::new();
        link.ingest(Side::Cloud, &frame_of(&pkts), 247, &mut strokes, &mut frames);
        assert_eq!(frames.len(), 1);
        assert_eq!(strokes.len(), 1);
        assert_eq!(link.stats.down_packets, 1);
    }

    #[test]
    fn clear_wipes_history() {
        let mut link = Link::new(64);
        let mut strokes = Vec::new();
        let mut frames = Vec::new();
        link.ingest(
            Side::Ble,
            &frame_of(&[draw_packet(0, 0, 5, 5, 0xFFFF, 2)]),
            247,
            &mut strokes,
            &mut frames,
        );
        let mut clr = [0u8; PKT];
        set_cmd(&mut clr, CMD_CLEAR);
        link.ingest(Side::Ble, &frame_of(&[clr]), 247, &mut strokes, &mut frames);

        assert_eq!(link.canvas.len(), 0);
        assert_eq!(link.stats.clears, 1);
        let mut flat = Vec::new();
        link.snapshot_into(&mut flat);
        assert!(flat.is_empty());
    }

    #[test]
    fn half_packet_is_buffered_across_frames() {
        let mut link = Link::new(64);
        let pkt = draw_packet(7, 7, 8, 8, 0xFFFF, 2);
        let full = frame_of(&[pkt]);
        let (a, b) = full.split_at(10);

        let mut strokes = Vec::new();
        let mut frames = Vec::new();
        link.ingest(Side::Ble, a, 247, &mut strokes, &mut frames);
        assert!(strokes.is_empty());
        link.ingest(Side::Ble, b, 247, &mut strokes, &mut frames);
        assert_eq!(strokes.len(), 1);
    }

    #[test]
    fn peer_req_sync_is_flagged_once() {
        let mut link = Link::new(64);
        let mut req = [0u8; PKT];
        set_cmd(&mut req, CMD_REQ_SYNC);

        let mut strokes = Vec::new();
        let mut frames = Vec::new();
        link.ingest(Side::Ble, &frame_of(&[req]), 247, &mut strokes, &mut frames);

        // 不是绘制指令，不该进画布
        assert!(strokes.is_empty());
        assert!(link.canvas.is_empty());
        // 请求被记下，取一次就没了
        assert!(link.take_resync_request());
        assert!(!link.take_resync_request());
    }

    #[test]
    fn cloud_side_req_sync_is_ignored() {
        // 服务器方向上来的 REQ_SYNC 是别的设备要画面，本机不该去答（会形成回环）
        let mut link = Link::new(64);
        let mut req = [0u8; PKT];
        set_cmd(&mut req, CMD_REQ_SYNC);
        let mut strokes = Vec::new();
        let mut frames = Vec::new();
        link.ingest(Side::Cloud, &frame_of(&[req]), 247, &mut strokes, &mut frames);
        assert!(!link.take_resync_request());
    }

    #[test]
    fn resync_emits_clear_then_every_stroke() {
        let mut link = Link::new(64);
        let mut strokes = Vec::new();
        let mut frames = Vec::new();
        link.ingest(
            Side::Cloud,
            &frame_of(&[
                draw_packet(10, 10, 20, 20, 0xF800, 2),
                draw_packet(20, 20, 30, 30, 0x07E0, 3),
            ]),
            247,
            &mut strokes,
            &mut frames,
        );

        let mut out = Vec::new();
        let n = link.resync_packets(b"sync", &mut out);
        assert_eq!(n, 3); // 1 条 SYNC_CLEAR + 2 条 SYNC_DATA
        assert_eq!(out[0][0], CMD_SYNC_CLEAR);
        assert_eq!(out[1][0], CMD_SYNC_DATA);
        assert_eq!(out[2][0], CMD_SYNC_DATA);
        assert_eq!(parse(&out[1]).unwrap().x0, 10);
        // 颜色要能转回去：0xF800 -> ARGB -> 565 仍是纯红
        assert_eq!(crate::packet::color565(&out[1]), 0xF800);
    }

    #[test]
    fn empty_canvas_resync_sends_nothing() {
        // 空画布绝不能发 SYNC_CLEAR：那会把设备上已有的画擦掉
        let link = Link::new(64);
        let mut out = Vec::new();
        assert_eq!(link.resync_packets(b"sync", &mut out), 0);
        assert!(out.is_empty());
    }
}
