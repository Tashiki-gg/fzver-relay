# 共享内核架构（Rust 核心 + C 胶水）

设备端（ESP32）和 App 端（Android）的协议实现现在只有**一份**：`core/`。

## 为什么

之前分帧规则在固件（C++）和 App（Rust）里各写一遍，结果 MTU=23（没协商成功）时
两端对"一帧能装多少"的假设不一致——固件按 240 字节硬编码，App 按 `MTU-6` 算，
表现是**连上了但什么都同步不了**。协议写两遍，迟早对不上。

## 结构

```
core/                     Rust 协议内核（no_std + alloc，唯一实现）
├── src/codec.rs          帧 <-> 报文：解码器、编码器、MTU 规则
├── src/packet.rs         36 字节报文的偏移表、读写、RGB565 -> ARGB
├── src/canvas.rs         画布历史（仅 App 用）
├── src/link.rs           一条链路的完整流水线（App 用，可在宿主上测）
├── src/capi.rs           extern "C" 接口，给固件 C 胶水层
├── src/fw.rs             固件运行时：malloc 分配器 + panic/oom 出口
└── include/kingver_core.h   C 头文件（固件 include 这个）

        ┌─────────────────────────────┬──────────────────────────────┐
        │ ESP32 固件                   │ Android App                  │
        │ src/ble_transport.cpp        │ android/relay-core（JNI 壳）  │
        │   kv_dec_feed / kv_write_... │   Link::ingest / Sink 回调    │
        └──────────────┬──────────────┴───────────────┬──────────────┘
                       │  staticlib（xtensa）          │  cdylib（arm64/x86_64）
                       └──────────► core/ ◄────────────┘
```

固件里没搬走的部分（`main.cpp` 的绘制/历史/UI）是业务逻辑，不是协议，留着更稳。

## 契约

| 项 | 值 | 约束在哪 |
|---|---|---|
| 报文长度 | 36 字节 | `core/src/packet.rs`，固件 `static_assert` |
| `x0/y0/x1/y1` | offset 18/20/22/24 | 同上 |
| `color`(565) | offset 26 | 同上 |
| `t` | offset 28 | 同上 |
| `mac[6]` | offset 29 | 同上 |
| 帧 | `0xAA` + len(LE16) + payload | `core/src/codec.rs` |
| 每帧载荷 | `max(MTU-6, 36)`，上限 512 | `codec::payload_limit` |
| 每帧报文数 | `payload / 36`（向下取整，至少 1） | `codec::packets_per_frame` |

固件 `src/main.cpp` 里那几行 `static_assert` 就是这套契约的守卫：谁改了结构体，
编译当场失败，而不是烧进去连上了才发现解析错位。

## 构建

```powershell
# 1. 一次性：装 xtensa 工具链（上游 rustc 的 xtensa 后端编不出 core）
#    下载 https://github.com/esp-rs/rust-build/releases 的
#    rust-*-x86_64-pc-windows-msvc.zip，解压到 .tools\esp-rust
rustup toolchain link esp-rust D:\esp32\.tools\esp-rust

# 2. 编 Rust 静态库（改 core/ 后要重跑，pio run 的钩子也会自动跑）
powershell -ExecutionPolicy Bypass -File scripts\build-core-esp32.ps1

# 3. 编固件
pio run
```

`platformio.ini` 里 `extra_scripts = pre:scripts/pio_core_hook.py` 会在 `core/src/*.rs`
比静态库新时自动重跑第 2 步。

## 验证

| 层面 | 命令 | 覆盖 |
|---|---|---|
| 协议逻辑 | `cd core && cargo test` | 17 项：分帧、重组、垃圾字节自愈、MTU 边界、清屏、坐标 |
| JNI 层 | `cd android/relay-core && cargo test` | 2 项：BLE 进 → Java 回调 + 上行帧；云端进 → 下行帧 |
| C ABI | `python tools/test_capi.py` | 18 项：真实 dll 的指针/容量/返回字节数、跨块重组、帧头 |
| 固件编译 | `pio run` | 链接、`static_assert`、Flash/RAM 占用 |

`tools/test_capi.py` 需要先 `cargo rustc --crate-type cdylib --features capi,std --release`。

## 已知差异 / 待办

- 固件发送队列改成**按报文存**（之前按字节）。好处是帧头一定对齐报文边界；
  代价是 `queued()` 的单位从字节变成报文数（目前没人用它）。
- `sendPacket` 现在只接受 36 的整数倍，传半截报文会直接返回 false（原先会照发）。
- 还没在真机上跑过新固件（2026-12-03 设备未连接），烧录后需要复测：
  REQ_SYNC 补数据、实时笔迹、两块板同房间互通。
