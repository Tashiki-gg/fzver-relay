//! 固件侧运行时。
//!
//! 这个 crate 编成 `staticlib` 链进 PlatformIO 的 Arduino/ESP-IDF 工程，没有 std，
//! 所以分配器和 panic 出口要自己给——正好 ESP-IDF 的 C 运行时里有现成的
//! `malloc/free/abort`，直接借用，不做第二套内存管理。
//!
//! 只分配不大的固定对象（解码器缓冲、报文向量），不碰大块内存。

use core::alloc::{GlobalAlloc, Layout};
use core::ffi::c_void;

extern "C" {
    fn malloc(size: usize) -> *mut c_void;
    fn free(p: *mut c_void);
    fn abort() -> !;
}

struct EspAlloc;

// ESP-IDF 的 malloc 对齐到 8 字节，够 Vec<u8> / [u8;36] / Vec<Stroke> 用；
// 万一以后要放 align > 8 的类型，这里得改成 memalign。
unsafe impl GlobalAlloc for EspAlloc {
    unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
        unsafe { malloc(layout.size()) as *mut u8 }
    }

    unsafe fn dealloc(&self, ptr: *mut u8, _layout: Layout) {
        unsafe { free(ptr as *mut c_void) }
    }
}

#[global_allocator]
static ALLOC: EspAlloc = EspAlloc;

/// panic 直接 abort：固件里没有 unwind，也没有地方打印，
/// 交给 ESP-IDF 的 panic 处理打印回溯信息比我在这里瞎猜有用。
#[panic_handler]
fn panic(_info: &core::panic::PanicInfo) -> ! {
    unsafe { abort() }
}

#[alloc_error_handler]
fn oom(_layout: Layout) -> ! {
    unsafe { abort() }
}
