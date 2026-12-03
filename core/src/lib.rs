//! KingVer 协议内核 —— 设备端与 App 端**唯一**的一份协议实现。
//!
//! 为什么要有这个 crate：
//! 之前分帧规则在固件（C++）和 App（Rust/JNI）里各写了一遍，结果 MTU=23 时两端
//! 对「一帧能装多少」的假设不一致（固件按 240 字节硬编码，App 按 MTU-6），
//! 连上了却什么都同步不了。协议写两遍 = 迟早对不上，所以这里只写一遍：
//!
//! ```text
//!   帧   = 0xAA | len_lo | len_hi | payload[len]
//!   报文 = 固定 36 字节，payload 里首尾相接，帧边界与报文边界无关
//! ```
//!
//! 三种编译形态：
//!   - 宿主/测试：普通 std 测试跑通逻辑
//!   - `capi`：导出 C ABI，给固件 C 胶水层（`include/kingver_core.h`）
//!   - `fw`：再加全局分配器 + panic handler，产出 xtensa 静态库
//!
//! 全部逻辑不依赖堆以外的任何系统设施，也不用锁——并发由调用方负责，
//! 这样同一份代码才能在 FreeRTOS 主任务和 Android Java 线程里以各自的方式跑。

#![cfg_attr(not(any(test, feature = "std")), no_std)]
#![cfg_attr(feature = "fw", feature(alloc_error_handler))]

extern crate alloc;

pub mod canvas;
pub mod codec;
pub mod link;
pub mod packet;

#[cfg(feature = "capi")]
pub mod capi;

#[cfg(feature = "fw")]
mod fw;

/// 协议版本：两端都编译同一份代码，这个值只用于日志/握手排查
pub const VERSION: &str = "1.0";
