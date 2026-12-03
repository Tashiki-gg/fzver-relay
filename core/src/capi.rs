//! C ABI：给固件的胶水层用（`include/kingver_core.h` 是它的声明）。
//!
//! 约定：
//!   - 所有指针参数都做 null 检查，传错不会崩，只是返回 0；
//!   - 返回 `size_t` 的函数返回的是**字节数**，非 36 的倍数说明调用方容量不够；
//!   - 对象由 Rust 分配、Rust 释放，C 侧只持句柄，别自己 free。

use alloc::boxed::Box;
use alloc::vec::Vec;

use crate::codec::{packets_per_frame, payload_limit, write_header, FrameDecoder, PKT};
use crate::packet;

/// C 侧句柄：解码器 + 一块复用缓冲（每帧复用，避免在 ESP32 上反复 malloc）
pub struct KDecoder {
    inner: FrameDecoder,
    out: Vec<[u8; PKT]>,
}

#[no_mangle]
pub extern "C" fn kv_pkt_size() -> usize {
    PKT
}

#[no_mangle]
pub extern "C" fn kv_max_payload() -> usize {
    crate::codec::MAX_PAYLOAD
}

/// MTU -> 一帧能装的载荷字节数（内部保证至少一个报文）
#[no_mangle]
pub extern "C" fn kv_payload_limit(mtu: i32) -> usize {
    payload_limit(mtu)
}

#[no_mangle]
pub extern "C" fn kv_packets_per_frame(max_payload: usize) -> usize {
    packets_per_frame(max_payload)
}

/// 写 3 字节帧头（n_pkts 个报文一帧）。容量不够返回 0。
#[no_mangle]
pub unsafe extern "C" fn kv_write_header(out: *mut u8, cap: usize, n_pkts: usize) -> usize {
    if out.is_null() || cap < 3 {
        return 0;
    }
    let buf = unsafe { core::slice::from_raw_parts_mut(out, 3) };
    write_header(buf, n_pkts).unwrap_or(0)
}

#[no_mangle]
pub extern "C" fn kv_dec_new() -> *mut KDecoder {
    let d = KDecoder {
        inner: FrameDecoder::new(),
        out: Vec::with_capacity(16),
    };
    Box::into_raw(Box::new(d))
}

#[no_mangle]
pub unsafe extern "C" fn kv_dec_free(p: *mut KDecoder) {
    if p.is_null() {
        return;
    }
    drop(unsafe { Box::from_raw(p) });
}

#[no_mangle]
pub unsafe extern "C" fn kv_dec_reset(p: *mut KDecoder) {
    if let Some(d) = unsafe { p.as_mut() } {
        d.inner.reset();
        d.out.clear();
    }
}

/// 喂一段字节，切出来的报文（36 字节一个，首尾相接）写进 `out`。
///
/// 返回值 = 写入 out 的字节数。**只有完整的报文才会被写出**，
/// 半截报文留在解码器里等下一次。容量不足时只写能放下的整数个报文，
/// 剩下的会被丢弃——所以 out 至少给 `kv_pkt_size() * 8`。
#[no_mangle]
pub unsafe extern "C" fn kv_dec_feed(
    p: *mut KDecoder,
    data: *const u8,
    len: usize,
    out: *mut u8,
    cap: usize,
) -> usize {
    if p.is_null() || data.is_null() || len == 0 || out.is_null() {
        return 0;
    }
    let d = unsafe { &mut *p };
    let input = unsafe { core::slice::from_raw_parts(data, len) };

    d.out.clear();
    d.inner.feed(input, &mut d.out);
    if d.out.is_empty() {
        return 0;
    }

    let can = cap / PKT;
    let n = d.out.len().min(can);
    let dst = unsafe { core::slice::from_raw_parts_mut(out, n * PKT) };
    for (i, pkt) in d.out.iter().take(n).enumerate() {
        dst[i * PKT..(i + 1) * PKT].copy_from_slice(pkt);
    }
    n * PKT
}

// ---------------------------------------------------------------------------
// 报文读写：固件用它替代自己那份 offset 硬编码
// ---------------------------------------------------------------------------

#[no_mangle]
pub unsafe extern "C" fn kv_pkt_cmd(p: *const u8) -> u8 {
    match unsafe { pkt_ref(p) } {
        Some(b) => packet::cmd(b),
        None => 0,
    }
}

#[no_mangle]
pub unsafe extern "C" fn kv_pkt_set_cmd(p: *mut u8, cmd: u8) {
    if let Some(b) = unsafe { pkt_mut(p) } {
        packet::set_cmd(b, cmd);
    }
}

/// which: 0/1/2/3 -> x0/y0/x1/y1
#[no_mangle]
pub unsafe extern "C" fn kv_pkt_coord(p: *const u8, which: usize) -> i32 {
    match unsafe { pkt_ref(p) } {
        Some(b) => packet::coord(b, which),
        None => 0,
    }
}

#[no_mangle]
pub unsafe extern "C" fn kv_pkt_set_coord(p: *mut u8, which: usize, v: i32) {
    if let Some(b) = unsafe { pkt_mut(p) } {
        packet::set_coord(b, which, v as i16);
    }
}

#[no_mangle]
pub unsafe extern "C" fn kv_pkt_color565(p: *const u8) -> u16 {
    match unsafe { pkt_ref(p) } {
        Some(b) => packet::color565(b),
        None => 0,
    }
}

#[no_mangle]
pub unsafe extern "C" fn kv_pkt_set_color565(p: *mut u8, c: u16) {
    if let Some(b) = unsafe { pkt_mut(p) } {
        packet::set_color565(b, c);
    }
}

#[no_mangle]
pub unsafe extern "C" fn kv_pkt_thickness(p: *const u8) -> u8 {
    match unsafe { pkt_ref(p) } {
        Some(b) => packet::thickness(b),
        None => 0,
    }
}

#[no_mangle]
pub unsafe extern "C" fn kv_pkt_set_thickness(p: *mut u8, t: u8) {
    if let Some(b) = unsafe { pkt_mut(p) } {
        packet::set_thickness(b, t);
    }
}

/// RGB565 -> ARGB8888（不透明），给不认 565 的显示层用
#[no_mangle]
pub extern "C" fn kv_rgb565_to_argb(c: u16) -> u32 {
    packet::rgb565_to_argb(c) as u32
}

unsafe fn pkt_ref<'a>(p: *const u8) -> Option<&'a [u8; PKT]> {
    if p.is_null() {
        return None;
    }
    Some(unsafe { &*(p as *const [u8; PKT]) })
}

unsafe fn pkt_mut<'a>(p: *mut u8) -> Option<&'a mut [u8; PKT]> {
    if p.is_null() {
        return None;
    }
    Some(unsafe { &mut *(p as *mut [u8; PKT]) })
}
