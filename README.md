# FZver 蓝牙中继画板

ESP32 + ST7789 触摸画板，通过 BLE 连接 Android 手机，再经 WebSocket 服务器与其他画板实时同步。
两台（或多台）设备在不同房间、不同网络位置，只要进同一个"房间号"，画的内容就会同时出现在所有屏幕上。

> 本目录是从 `D:\esp32` 整理出的**可发布源码包**：只保留源码、构建脚本、文档和最新产物，
> 已剔除 `.pio/`、`android/build/`、`node_modules/`、Rust `target/`、本机工具链等约 1.7GB 中间文件。

---

## 1. 它长什么样

```
  ┌──────────┐   BLE    ┌──────────────┐   WebSocket   ┌──────────────┐   BLE    ┌──────────┐
  │ 画板 A   │ ───────► │  手机 A      │ ────────────► │  中继服务器  │ ◄──────── │ 手机 B   │
  │ ESP32    │ ◄─────── │  App         │ ◄──────────── │  room 482913 │           │  App     │
  └──────────┘          └──────────────┘               └──────────────┘           └──────────┘
       ▲                                                                                ▲
       └──────────────────────── 笔画实时出现在所有屏幕 ───────────────────────────────┘
```

- 设备负责采集触摸、绘制、保存截图；
- 手机 App 是一个"BLE ⇄ WebSocket 网关"，同时显示实时画面；
- 服务器不理解画板语义，只按房间转发二进制帧（房间隔离、不回显、拒绝重名）。

协议内核（帧格式、报文编解码、同步逻辑）只有**一份 Rust 实现**：
`core/` 既编进固件（静态库），也编进 App（`.so`），两端不会各写一套导致对不上。

---

## 2. 目录结构

```
esp32-git/
├── platformio.ini              PlatformIO 固件工程配置（屏幕/触摸引脚、分区、构建钩子）
├── src/                        固件应用层（Arduino C++）
│   ├── main.cpp                界面、触摸、绘图、截图、相册、设置、同步调度
│   ├── transport.h             传输层抽象 + 线上协议说明
│   ├── ble_transport.cpp       BLE GATT 实现（Bluedroid，NUS 兼容 UUID）
│   └── ble_transport.h
├── core/                       协议内核（Rust，no_std + alloc）
│   ├── src/codec.rs            帧编解码、按 MTU 切片
│   ├── src/packet.rs           36 字节报文布局与指令码
│   ├── src/canvas.rs           画布/历史记录（带 version，用于同步去重）
│   ├── src/link.rs             连接状态机、REQ_SYNC 重试
│   ├── src/capi.rs             C ABI（固件侧调用）
│   ├── src/fw.rs               固件特性开关
│   └── include/fzver_core.h  固件侧头文件
├── lib/fzver_core/           预编译的 ESP32 静态库（免装 xtensa Rust 工具链也能编固件）
├── scripts/
│   ├── build-core-esp32.ps1    core/ → libfzver_core.a
│   └── pio_core_hook.py        pio 预构建钩子（core 改了自动重编）
├── android/
│   ├── app/src/main/java/…     MainActivity / BridgeService / BleLink / CanvasView …
│   ├── app/src/main/res/       3.0 粉白主题布局、图标、logo
│   ├── app/src/main/jniLibs/   预编译 librelay_core.so（arm64-v8a / x86_64）
│   ├── relay-core/             JNI 包装（Rust cdylib，链接 core/）
│   └── gradle/                 版本配置（本项目用本机 Gradle 8.11.1 构建）
├── server/                     中继服务器（Node.js + ws）
├── deploy/                     上线脚本：systemd、nginx、阿里云一键安装
├── tools/                      调试脚本（PC 中继、协议探针、压测、图标生成）
├── docs/                       架构、进度、部署文档
├── dist/                       最新固件与 APK
│   ├── FZver-firmware-2.9-sync-fix.bin
│   └── FZverRelay-3.0-pink.apk
└── love.png                    手绘 logo 源图（tools/make_icon.py 的输入）
```

---

## 3. 硬件

| 项目 | 要求 |
|---|---|
| 主控 | ESP32（esp32dev，4MB Flash 起） |
| 屏幕 | **ST7789 240×320**（9341 屏不能直接烧，需改驱动与时序） |
| 触摸 | XPT2046 电阻屏 |
| 存储 | TF 卡（截图 BMP、相册；没有卡也能画，只是不能存图） |

引脚定义在 `platformio.ini` 的 `build_flags` 里：

| 功能 | 引脚 |
|---|---|
| TFT MOSI / SCLK / CS / DC / MISO / BL | 13 / 14 / 15 / 2 / 12 / 21 |
| 触摸 CS / CLK / MISO / MOSI / IRQ | 33 / 25 / 39 / 32 / 36 |

固件占用：Flash 约 40%（1.27MB / 3MB 单分区），RAM 约 36%。分区表用 `huge_app.csv`。

---

## 4. 快速开始

### 4.1 先跑服务器（可选）

只在一台手机的多块板之间直连时可以不起服务器；跨手机同步必须起。

```bash
cd server
npm install
npm start                # 默认 8080
node test_client.js      # 自测，不需要设备
```

手机与电脑需在同一 Wi-Fi，App 里填 `ws://<电脑局域网IP>:8080`。
Windows 记得放行防火墙：

```powershell
New-NetFirewallRule -DisplayName "FZver Relay 8080" -Direction Inbound -LocalPort 8080 -Protocol TCP -Action Allow
```

公网部署（阿里云 ECS）：把 `server/` 与 `deploy/` 传上去，执行 `sudo bash deploy/install.sh`，
再在控制台安全组放行 8080。脚本会装 Node、注册 systemd、开防火墙并做健康检查。
完整步骤与 wss/备案说明见 [docs/DEPLOY-ALIYUN.md](docs/DEPLOY-ALIYUN.md)。

服务同时提供 HTTP 探活，便于云监控：

```bash
curl http://<公网IP>:8080/healthz
# {"ok":true,"uptime":42,"rooms":1,"peers":2}
```

### 4.2 刷固件

```bash
pio run                          # 编译
pio run -t upload --upload-port COM7
pio device monitor -p COM7 -b 115200
```

- `upload_speed = 460800`：921600 在这类板/线上会在 ~68% 掉线重枚举。
- 已附带 `lib/fzver_core/libfzver_core.a`，**没装 Rust 也能直接编**。
  若首次编译提示 `core 编译失败，沿用已有静态库`，说明本机没有 esp-rs 工具链，
  可以忽略——包里的 `.a` 就是当前 `core/` 编译出来的。
- 改了 `core/` 后需要重编静态库（pio 钩子会自动调用）：

```powershell
powershell -ExecutionPolicy Bypass -File scripts\build-core-esp32.ps1
```

该脚本需要 esp-rs 的 xtensa 工具链（见脚本头部注释的一次性安装步骤）。

### 4.3 装 App

直接安装 `dist/FZverRelay-3.0-pink.apk`（minSdk 26 / targetSdk 34）。

自己构建：

```bash
cd android
# 新建 local.properties，内容指向本机 SDK：
#   sdk.dir=D\:\\android-build\\sdk
D:\android-build\gradle-8.11.1\bin\gradle.bat assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

- 需要 JDK 17+（本项目实测 JDK 23）与 Android SDK 34。
- `jniLibs/` 里已带编译好的 `librelay_core.so`，不装 Rust 也能构建。
- 若要改 Rust 侧：

```bash
cd android/relay-core
cargo build --release --target aarch64-linux-android
cargo build --release --target x86_64-linux-android
```

注意 `.cargo/config.toml` 里的 NDK 路径是**本机绝对路径**，换机器要改。
产物 `.so` 拷到 `app/src/main/jniLibs/<abi>/`。

---

## 5. 线上协议

### 5.1 帧

```
帧 = 0xAA | len_lo | len_hi | payload[len]
payload = N 个 36 字节报文首尾相接（N ≥ 1）
```

- 帧边界与报文边界无关：接收方流式追加，攒够 36 字节切一个报文。
- `len` 是 payload 字节数，最大 512；一帧能装几个报文由 MTU 决定。
- MTU=23 时一帧只发得下 20 字节，而一帧 39 字节 → 必须拆成两个 BLE 包，
  所以发送侧按 `mtu-3` 切片，把同一帧分多次 notify。这是早期"连上却不同步"的根因之一。

### 5.2 报文（36 字节）

| 偏移 | 字段 |
|---|---|
| 0 | cmd |
| 1..16 | 四个 int32 坐标（x0,y0,x1,y1） |
| 17..18 | 颜色 RGB565（小端） |
| 19 | 线宽 |
| 20..35 | 发送者名字等扩展字段 |

指令码：

| 值 | 指令 | 说明 |
|---|---|---|
| 1 | `DRAW` | 一条线段（坐标 + 颜色 + 线宽） |
| 2 | `CLEAR` | 清屏 |
| 3 | `HEARTBEAT` | 心跳，2.5s 一次，带在线名单 |
| 4 | `REQ_SYNC` | 请求对端把画布补给我 |
| 5 | `SYNC_DATA` | 历史笔画（逐条重放） |
| 6 | `SYNC_CLEAR` | 补画面前先清空 |

### 5.3 连接与同步

1. 设备广播名 `FZver-xxxx`（后缀取 MAC 的 byte4/byte5；早期取 low16 全是 `20:50`，同批板子无法区分）。
2. 手机连接后订阅 TX 通知，协商 MTU（实测 247）。
3. 设备发 `REQ_SYNC`，最多重试 8 次；**收到对端任何写入就停止重试**（说明手机已经通了）。
4. App 有画布就回 `SYNC_CLEAR` + 若干 `SYNC_DATA`；画布为空则借设备的。
5. 同步按 `History.version` 去重：同一版画布只答一次，避免多块板互相触发无限重推冲垮队列。
6. 之后走实时：设备每 20ms 合并一次触摸点，App 侧写失败重试 4×20ms。

### 5.4 BLE 服务

兼容 Nordic UART（NUS），可用 nRF Connect / LightBlue 直接调试：

| 角色 | UUID |
|---|---|
| Service | `6E400001-B5A3-F393-E0A9-E50E24DCCA9E` |
| RX（手机→设备，Write/WriteNR） | `6E400002-…` |
| TX（设备→手机，Notify） | `6E400003-…` |

---

## 6. 功能

### 设备端

- 绘图：线宽 2–12px、彩虹色阶、橡皮擦；画区边缘死区，防手掌/边缘误触。
- 顶栏：`Me:名字`、`SET`（设置）、`SNP`（截图存 BMP）、`GAL`（相册）、`USR`（在线用户）。
- 状态徽标：`BT 247` 绿色=已连接并显示协商 MTU，`BT --` 灰色=广播中。
- 设置页五行：`LED`（背面灯开关，掉电保存）、`SLEEP`（30s/1min/5min/常亮）、
  `NAME`（用户名，保存）、`BLE`（连接信息）、`ROOM`（房间号）。
- 自动休眠，收到绘画数据自动唤醒。

### App 端（3.0 粉白少女风）

- 顶部圆徽 + 状态胶囊；中部滚动卡片：设备列表 / 服务器 / 实时画面 / 消息；底部固定操作条。
- 多设备：每台一行（状态点 + 名字 + MTU + 连接/断开），轻点连接或断开，长按移出列表。
- 同一手机可同时连多块板，上行数据汇总到服务器，下行分发给所有已连设备。
- 前台服务常驻：锁屏/切后台不断连；引导加入电池优化白名单；连接间隔亮屏 20s / 息屏 5s 自动降档。
- 消息提示：设备上下线、服务器状态、同步进度，通知栏 3s/20s 节流。
- 实时画面：深莓色圆角画布，显示笔画数与同步状态。

---

## 7. 版本记录

> 2026-12-03 品牌统一为 **FZver**：包名 `com.fzver.relay`、JNI 符号、Rust crate、
> 头文件/静态库、BLE 广播前缀、产物文件名全部同步。
> 影响：旧版 App 的包名不同，**不会覆盖安装**，需先卸载旧包；固件必须重刷，
> 否则广播的仍是旧名字（扫描仍能看到，但已经不属于本版本）。

### 固件

| 版本 | 产物 | 主要内容 |
|---|---|---|
| 2.1 | `2.1-sharedcore` | 协议切到 Rust `core/`，固件/App 共用一份 |
| 2.2 | `2.2-notify-flow` | notify 流程修正，失败数据不出队 |
| 2.3 | `2.3-mtu-split` | MTU 协商修复；按 `mtu-3` 切片，解决 MTU=23 卡死 |
| 2.4 | `2.4-touch-guard` | 触摸坐标裁剪、划入工具栏不算点击、甩尾过滤 |
| 2.5 | `2.5-edge-guard` | 画区边缘死区，进一步防误触 |
| 2.6 | `2.6-nonblock-tx` | 发送不阻塞主循环；队列满丢旧帧；收包限量 |
| 2.7 | `2.7-merge20` | 笔画合并 20ms，队列压力实测 q=0 / drop=0 |
| 2.8 | `2.8-settings` | 状态收进设置页、加灯开关、修底部文字错位 |
| 2.9 | `2.9-sync-fix` | 同步失败四修（REQ_SYNC 风暴、整份重推、后连板覆盖、写失败丢帧）；品牌更名后重编，逻辑未变 |

### App

| 版本 | 产物 | 主要内容 |
|---|---|---|
| 1.0 | `1.0-debug` | 首版跑通上下行 |
| 2.0 | `2.0-rust` | UI 换 Rust 引擎 |
| 2.1 | `2.1-shared-core` | 共用 core，JNI 对接 |
| 2.2 | `2.2-cleartext` | 允许明文 ws、服务器地址校验 |
| 2.3 | `2.3-lowpower` | 低功耗、连接参数降档 |
| 2.4 | `2.4-resync` | 重同步、画布版本去重 |
| 2.5 | `2.5-multi` | 多设备同时连接 |
| 2.6 | `2.6-device-control` | 设备列表连接/断开 |
| 2.7 | `2.7-background` | 前台服务、电池白名单、通知 |
| 2.8 | `2.8-sync-fix` | 配合固件 2.9 修同步 |
| 3.0 | `3.0-pink` | 布局重排、粉白主题、手绘 logo 图标；包名 `com.fzver.relay` |

> `dist/` 只放最新一对（固件 2.9 + APK 3.0）。旧版本仍在开发机的 `D:\esp32\dist\` 里。

---

## 8. 调试工具

| 脚本 | 用途 |
|---|---|
| `tools/ble_bridge.py` | PC 充当 BLE↔WebSocket 中继（不依赖手机） |
| `tools/ble_probe.py` | 直连设备验证协议内核与同步 |
| `tools/ble_list_all.py` | 列出附近所有 BLE 广播，区分"没广播"和"扫描器坏了" |
| `tools/relay_test.py` | 双板端到端联通测试 |
| `tools/send_test_draw.py` | 向房间广播显眼图形，验证多屏同步 |
| `tools/test_downlink.py` | 发 `REQ_SYNC` 验证下行链路 |
| `tools/observe_room.py` | 房间里挂只读旁听者，逐条解析报文 |
| `tools/tx_watch.py` | 串口 TX 统计观察（q/int/drop/busy/mtu） |
| `tools/test_capi.py` | ctypes 直连 core 的 C ABI，验证胶水层 |
| `tools/make_icon.py` | 从 `love.png` 生成各密度图标（纯标准库，无需 Pillow） |

固件串口每 2 秒输出一行：

```
[TX] q=0 int=16 drop=0 busy=0 frames=42 mtu=247
```

`int` 是当前发送间隔（ms），撞缓冲会临时升到 48 再回落；`drop` 持续增长说明队列长期不够用。

---

## 9. 已知限制

- **只支持 ST7789 240×320**；9341 屏不能直接烧。
- App 只有 Android 版（minSdk 26），iOS 未做。
- 服务器无鉴权、无加密，只适合局域网/内网；公网部署请用 `wss://` + Nginx/Caddy 反代。
- 同一房间内**用户名不能重复**，重名会被服务器拒绝。
- 国产 ROM 可能冻结后台服务，首次启动请允许"忽略电池优化"。
- 首次连接需要重放历史笔画，画布很满时头几秒会看到逐笔补全，属正常现象。
- `.cargo/config.toml`、`local.properties` 含本机绝对路径，换机器需修改。

---

## 10. 文档

| 文档 | 内容 |
|---|---|
| `docs/ARCH-SHARED-CORE.md` | 共享内核架构、C ABI、双端构建 |
| `docs/BLE-RELAY-STATUS.md` | 各阶段实现状态与实测数据 |
| `docs/PLAN-BLE-RELAY.md` | 最初的中继改造方案 |
| `docs/DEPLOY-ALIYUN.md` | 阿里云 ECS 部署、安全组、wss 与备案 |
| `server/README.md` | 服务器接口与排障 |

---

## 11. 来源与致谢

本项目改造自 [Kur1oR3iko/Project-ESPNow](https://github.com/Kur1oR3iko/Project-ESPNow) 的
FZver 无线小纸条（ESP-NOW 方案），现已移除 ESP-NOW，改为 BLE + WebSocket 中继。
原始说明保留在 `docs/UPSTREAM-readme.md`。
