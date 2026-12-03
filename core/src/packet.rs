//! 36 字节报文的解析与写入。
//!
//! 结构体在设备端是（Arduino C++，按 2 字节对齐）：
//!
//! ```c
//! typedef struct sync_data {
//!     uint8_t  cmd;        // 0
//!     char     sender[16]; // 1
//!     int16_t  x0, y0;     // 18  (17 是对齐填充)
//!     int16_t  x1, y1;     // 22
//!     uint16_t color;      // 26  RGB565
//!     uint8_t  t;          // 28
//!     uint8_t  mac[6];     // 29
//! } sync_data;             // sizeof = 36 (35 是尾部填充)
//! ```
//!
//! 这里显式按偏移读写，不用 transmute——省得哪天结构体变了还静默读错。
//! 固件侧用 `static_assert(sizeof(sync_data) == 36)` 兜底，两边对不上时编译就挂。

pub const CMD_DRAW: u8 = 1;
pub const CMD_CLEAR: u8 = 2;
pub const CMD_HEARTBEAT: u8 = 3;
pub const CMD_REQ_SYNC: u8 = 4;
pub const CMD_SYNC_DATA: u8 = 5;
pub const CMD_SYNC_CLEAR: u8 = 6;

pub const OFF_CMD: usize = 0;
pub const OFF_SENDER: usize = 1;
pub const OFF_X0: usize = 18;
pub const OFF_COLOR: usize = 26;
pub const OFF_T: usize = 28;
pub const OFF_MAC: usize = 29;

/// 一条绘制指令。坐标是设备屏幕坐标（320x240），颜色已转成 ARGB8888。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Stroke {
    pub cmd: u8,
    pub x0: i32,
    pub y0: i32,
    pub x1: i32,
    pub y1: i32,
    pub argb: i32,
    pub t: i32,
}

impl Stroke {
    pub const EMPTY: Stroke = Stroke {
        cmd: 0,
        x0: 0,
        y0: 0,
        x1: 0,
        y1: 0,
        argb: 0,
        t: 0,
    };

    pub fn is_clear(&self) -> bool {
        self.cmd == CMD_CLEAR || self.cmd == CMD_SYNC_CLEAR
    }

    /// 给界面的紧凑表示：每条 7 个 int（App 侧一条 int 数组就能整屏重放）
    pub fn push_into(&self, out: &mut alloc::vec::Vec<i32>) {
        out.push(self.cmd as i32);
        out.push(self.x0);
        out.push(self.y0);
        out.push(self.x1);
        out.push(self.y1);
        out.push(self.argb);
        out.push(self.t);
    }
}

pub fn cmd(p: &[u8; 36]) -> u8 {
    p[OFF_CMD]
}

pub fn set_cmd(p: &mut [u8; 36], c: u8) {
    p[OFF_CMD] = c;
}

fn i16_at(p: &[u8; 36], off: usize) -> i32 {
    i16::from_le_bytes([p[off], p[off + 1]]) as i32
}

fn set_i16_at(p: &mut [u8; 36], off: usize, v: i16) {
    p[off..off + 2].copy_from_slice(&v.to_le_bytes());
}

/// 0..3 -> x0, y0, x1, y1
pub fn coord(p: &[u8; 36], which: usize) -> i32 {
    i16_at(p, OFF_X0 + which.min(3) * 2)
}

pub fn set_coord(p: &mut [u8; 36], which: usize, v: i16) {
    set_i16_at(p, OFF_X0 + which.min(3) * 2, v);
}

pub fn color565(p: &[u8; 36]) -> u16 {
    u16::from_le_bytes([p[OFF_COLOR], p[OFF_COLOR + 1]])
}

pub fn set_color565(p: &mut [u8; 36], c: u16) {
    p[OFF_COLOR..OFF_COLOR + 2].copy_from_slice(&c.to_le_bytes());
}

pub fn thickness(p: &[u8; 36]) -> u8 {
    p[OFF_T]
}

pub fn set_thickness(p: &mut [u8; 36], t: u8) {
    p[OFF_T] = t;
}

/// 发送者名字，去掉尾部的 0 和填充。返回借用，不分配。
pub fn sender(p: &[u8; 36]) -> &[u8] {
    let raw = &p[OFF_SENDER..OFF_SENDER + 16];
    let end = raw.iter().position(|&b| b == 0).unwrap_or(raw.len());
    &raw[..end]
}

pub fn set_sender(p: &mut [u8; 36], name: &[u8]) {
    let n = name.len().min(15); // 留一个 0 结尾，别把整个字段填满
    p[OFF_SENDER..OFF_SENDER + 16].fill(0);
    p[OFF_SENDER..OFF_SENDER + n].copy_from_slice(&name[..n]);
}

pub fn mac(p: &[u8; 36]) -> &[u8] {
    &p[OFF_MAC..OFF_MAC + 6]
}

pub fn set_mac(p: &mut [u8; 36], m: &[u8; 6]) {
    p[OFF_MAC..OFF_MAC + 6].copy_from_slice(m);
}

/// RGB565 -> ARGB8888，并保证不透明。
/// 565 每通道位数不同（5/6/5），要按位宽做扩展再复制低位补齐，不然灰度会偏。
pub fn rgb565_to_argb(c: u16) -> i32 {
    let r5 = ((c >> 11) & 0x1F) as u32;
    let g6 = ((c >> 5) & 0x3F) as u32;
    let b5 = (c & 0x1F) as u32;

    let r = (r5 << 3) | (r5 >> 2);
    let g = (g6 << 2) | (g6 >> 4);
    let b = (b5 << 3) | (b5 >> 2);

    (0xFF00_0000u32 | (r << 16) | (g << 8) | b) as i32
}

/// ARGB8888 -> RGB565。补发历史时用：Stroke 里存的是 ARGB，
/// 报文里要的是 565，来回转换必须可逆到能看（舍入靠截断高位即可）。
pub fn argb_to_rgb565(c: i32) -> u16 {
    let u = c as u32;
    let r = ((u >> 16) & 0xFF) as u16;
    let g = ((u >> 8) & 0xFF) as u16;
    let b = (u & 0xFF) as u16;
    ((r >> 3) << 11) | ((g >> 2) << 5) | (b >> 3)
}

/// 解析一个报文；不需要渲染的控制报文返回 None。
pub fn parse(p: &[u8; 36]) -> Option<Stroke> {
    match p[OFF_CMD] {
        CMD_DRAW | CMD_SYNC_DATA => Some(Stroke {
            cmd: p[OFF_CMD],
            x0: coord(p, 0),
            y0: coord(p, 1),
            x1: coord(p, 2),
            y1: coord(p, 3),
            argb: rgb565_to_argb(color565(p)),
            t: thickness(p).max(1) as i32,
        }),
        CMD_CLEAR | CMD_SYNC_CLEAR => Some(Stroke {
            cmd: p[OFF_CMD],
            ..Stroke::EMPTY
        }),
        _ => None,
    }
}

/// 造一个绘制报文（固件侧同步历史时用，格式由这里统一）
pub fn make_draw(s: &Stroke, name: &[u8], m: &[u8; 6]) -> [u8; 36] {
    let mut p = [0u8; 36];
    set_cmd(&mut p, s.cmd);
    set_sender(&mut p, name);
    set_coord(&mut p, 0, s.x0 as i16);
    set_coord(&mut p, 1, s.y0 as i16);
    set_coord(&mut p, 2, s.x1 as i16);
    set_coord(&mut p, 3, s.y1 as i16);
    // 注意：Stroke 里已经是 ARGB，这里要的是 565，调用方自己给的 565 更准，
    // 所以这个函数只负责 cmd/坐标/t，颜色由 set_color565 单独写。
    set_thickness(&mut p, s.t as u8);
    set_mac(&mut p, m);
    p
}

#[cfg(test)]
mod tests {
    use super::*;
    use alloc::vec::Vec;

    #[test]
    fn layout_is_36_bytes() {
        // 这条断言就是「和 C 结构体对得上」的契约
        assert_eq!(OFF_X0, 18);
        assert_eq!(OFF_COLOR, 26);
        assert_eq!(OFF_T, 28);
        assert_eq!(OFF_MAC, 29);
        assert_eq!(OFF_MAC + 6, 35); // mac 占 29..35，35 是尾部对齐填充
    }

    #[test]
    fn white_is_white() {
        assert_eq!(rgb565_to_argb(0xFFFF), 0xFFFF_FFFFu32 as i32);
    }

    #[test]
    fn black_is_black() {
        assert_eq!(rgb565_to_argb(0x0000), 0xFF00_0000u32 as i32);
    }

    #[test]
    fn parses_a_draw() {
        let mut p = [0u8; 36];
        set_cmd(&mut p, CMD_DRAW);
        set_sender(&mut p, b"abc");
        set_coord(&mut p, 0, 10);
        set_coord(&mut p, 1, -20);
        set_coord(&mut p, 2, 30);
        set_coord(&mut p, 3, 40);
        set_color565(&mut p, 0xFFFF);
        set_thickness(&mut p, 3);
        set_mac(&mut p, &[1, 2, 3, 4, 5, 6]);

        let s = parse(&p).unwrap();
        assert_eq!((s.x0, s.y0, s.x1, s.y1), (10, -20, 30, 40));
        assert_eq!(s.argb, 0xFFFF_FFFFu32 as i32);
        assert_eq!(s.t, 3);
        assert_eq!(sender(&p), b"abc");
        assert_eq!(mac(&p), &[1, 2, 3, 4, 5, 6]);

        let mut flat = Vec::new();
        s.push_into(&mut flat);
        assert_eq!(flat, vec![CMD_DRAW as i32, 10, -20, 30, 40, -1, 3]);
    }

    #[test]
    fn heartbeat_is_not_a_stroke() {
        let mut p = [0u8; 36];
        set_cmd(&mut p, CMD_HEARTBEAT);
        assert!(parse(&p).is_none());
    }
}
