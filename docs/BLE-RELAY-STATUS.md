# BLE 中继改造：当前实现状态

最后更新：2026-12-03 13:12

## 已完成

| 模块 | 文件 | 状态 |
|---|---|---|
| 传输层抽象 | `src/transport.h` | 完成 |
| BLE 实现（Bluedroid） | `src/ble_transport.{h,cpp}` | 完成，已烧录实测 |
| 设备主程序改造 | `src/main.cpp` | 完成，7 处发送点已收敛 |
| 中继服务器 | `server/server.js` | 完成，9 项自测全过 |
| Android App | `android/` | 完成，APK 已编译（下行分包已按 MTU 修） |
| PC 端调试中继 | `tools/ble_bridge.py` | 完成，**已跑通上下行** |
| 下行验证脚本 | `tools/test_downlink.py` | 新增，发 REQ_SYNC 触发设备回传 |
| 备份 | `D:/esp32-backups/` + git tag `baseline-espnow-20261203` | 完成 |

固件占用：Flash 39.9%（1.27MB / 3MB），RAM 35.9%（115KB / 320KB）。
APK：`dist/KingVerRelay-1.0-debug.apk`，3.6MB，minSdk 26 / targetSdk 34。

## 双板联通测试（2026-12-03，通过）

拓扑：两块板各自被一个 PC 中继接管，中继都进同一房间。

```
板A (KingVer-83F8, 用户 11)  ──BLE──  中继 DEV1 ─┐
                                                  ├─ ws://127.0.0.1:8080 (room 482913) ─┐
板B (KingVer-8954, 用户 FUUZEN) ─BLE── 中继 DEV2 ─┘                                      │
                        └──────────────────── 互通 ────────────────────────────────────┘
```

结果：

| 链路 | 证据 |
|---|---|
| 板A → 服务器 → 板B | DEV2 下行从 7 帧涨到 319 帧，其中含板A 的 1049 个笔画报文 |
| 板B → 服务器 → 板A | DEV1 下行 180 帧，含板B 的 687 个笔画报文 |
| 多成员广播 | `send_test_draw.py` 广播 44 条线段，两块屏同时出现红框 + 绿蓝对角线 |
| 写失败 | 0 次 |

**实测修正**：原名生成取 `ESP.getEfuseMac()` 低两字节，那是厂商 OUI（同批次全是 `20:50`），
所有板子都叫 `KingVer-2050`，扫描时无法区分。已改为取 byte4/byte5。

## 屏幕状态栏（2026-12-03 已加）

主界面顶部状态栏现在有 5 个元素，从左到右：

```
[Me: 名字]  [SNP]  [GAL]  [SLP]  [ BT 247 ]  [On:N]
 x=5        80    120    160    200..262      270..320
```

BLE 徽标（`updateBleBadge()`，`main.cpp`）：

| 状态 | 外观 | 含义 |
|---|---|---|
| 已连接 | 绿底黑字 `BT 247` | 括号里是协商到的 MTU |
| 未连接 | 灰底浅灰字 `BT --` | 广播中，等手机连 |

显示 MTU 而不是 "OK" 的原因：MTU 决定同步快慢——23 时一帧只装半个报文，1500 笔同步要 400+ 帧；247 时一帧 6 个报文，几十帧就完。同步慢时先看这个数字。

重绘策略：缓存 `lastBleShown` / `lastBleMtuShown`，只有状态或 MTU 变化才重画，不占主循环。
`drawMainUI()` 里把缓存置 `-2` 强制重画，避免从子界面返回时徽标是旧的。

## 验证状态

- ✅ 固件编译通过
- ✅ 固件已烧录（COM7，`upload_speed=460800`，19.4s，Hash verified）
- ✅ BLE 广播可见（`KingVer-2050`，MAC `20:50:0D:E9:83:FA`，RSSI -52~-62）
- ✅ **上行链路**：设备 → BLE → PC → 服务器。持续收到 `↑ HEARTBEAT`（2.5s）与 `↑ DRAW`，批量帧正常
- ✅ **下行链路**：服务器 → PC → BLE → 设备。发 `REQ_SYNC` 后设备回传 `SYNC_CLEAR` + 274 条 `SYNC_DATA`
- ✅ 触摸可用（实测产生了真实 `DRAW` 报文，坐标随手指移动）
- ✅ 服务器 9 项自测通过（房间隔离、进人通知、逐字节转发、不回显、重名拒绝、断线通知）
- ✅ APK 编译通过，`aapt2 dump badging` 清单正常
- ❌ App 装到手机未验证（缺真机）

## 下一步

1. 手机装 `dist/KingVerRelay-1.0-debug.apk`，填 `ws://<电脑IP>:8080`（手机和电脑同一个 Wi-Fi）
2. 房间号一致、名字不同（设备当前用户名是 `11`）
3. 两台设备互画，观察笔迹延迟与入房时的画面同步
4. 手机 App 里能看到 `MTU = xxx` 日志，正常应是 247

## 协议要点（改代码前必读）

```
帧 = 0xAA | len_lo | len_hi | payload
payload 是 36 字节报文的连续字节流，帧边界 ≠ 报文边界
```

三端（设备 / 手机 / PC 调试器）都用同一个解析算法：累积 payload 到 36 字节就切一个报文。
好处是 MTU 247 和 185 的设备互通不会错位。

## 已验证的踩坑点（改代码时别踩回去）

1. **下行分包必须按实际 MTU 算**。原实现硬编码 240 字节载荷，MTU 只有 23 的机型（未协商成功）写 243 字节会直接失败，表现为"服务器发了但设备没反应"。现三端统一用 `min(240, mtu - 6)`。
2. **`REQ_SYNC` 不是无条件响应的**。`main.cpp:462` 的条件是 `historyCount > 0 && !isNaming`。空画板或在命名键盘界面时发请求不会有任何回传——验证下行时先画几笔。
3. **`python -u`**：`ble_bridge.py` 输出重定向到文件时不加 `-u`，进程被杀（timeout）时缓冲区丢弃，日志会是空的，容易误判成"没连上"。
4. **Windows BLE 扫描会漏**。同一设备第一次 10s 扫描可能抓不到，第二次才出现。自动化时直接用 `--device <MAC>`。
5. **串口关闭会把芯片按在复位态**（本次实际踩到，排查花了半小时）：CH340 靠 DTR/RTS 组合控制 EN/GPIO0，脚本读完日志直接 `close()` 时，如果控制线停在低电平，芯片会持续复位或卡在下载模式。现象是"串口能读到完整启动日志、`[BLE] advertising` 也打印了，但 BLE 扫描怎么也搜不到"。
   已修 `.tools/mon.py`：关闭前 `setDTR(False); setRTS(False)` 再 `close()`，并支持 `--no-reset` / `--seconds N`。

## 遗留问题

1. **名字唯一**：协议靠 `sender` 名字认人，同房间重名会串。服务器已拒绝重名。
2. **服务器单点**：断了不补发数据，靠设备端 `REQ_SYNC` 重新要画面。
3. **屏幕上看不到"是否在收发"**：徽标只反映连接状态，不反映数据流。RGB LED 收到数据时会快闪，可作参考。

---

## 2026-12-03 晚：协议收敛到单一实现（Rust 核心 + C 胶水）

之前固件（C++）和 App（Rust）各有一份分帧实现，MTU=23 时对"一帧装多少"的假设
不一致，是"连上了却什么都不同步"的根因。现在协议只在 `core/` 里写一遍：

| 层 | 改动 |
|---|---|
| `core/`（新） | `codec` 分帧/重组/MTU 规则、`packet` 报文偏移与 RGB565、`canvas` 历史、`link` 流水线、`capi` C 接口、`fw` 固件分配器 |
| 固件 | `ble_transport.cpp` 的 parseRx/flushTx 改为调 `kv_dec_feed` / `kv_write_header`；发送队列按报文存；`main.cpp` 加 `static_assert` 锁死 36 字节布局 |
| App | `relay-core` 删掉自己的 codec/packet，`Engine` 变成 `Mutex<Link>` + JNI 回调；Java 侧零改动 |

验证结果：

- `cargo test`（core）17 项全过：分帧、跨帧重组、垃圾字节自愈、MTU 23/185/247/517 边界、清屏、坐标
- `cargo test`（relay-core）2 项全过：BLE 进 → Java 回调 + 上行帧；云端进 → 下行帧
- `python tools/test_capi.py` 18 项全过：真实 dll 的指针、容量、返回字节数、1024 字节大包、reset 语义
- `pio run` 链接成功：Flash 39.9%（1,254,400 / 3MB），RAM 35.9%
- 产物：`dist/KingVer-firmware-2.1-sharedcore.bin`、`dist/KingVerRelay-2.1-shared-core.apk`

**未验证**：新固件未上真机（当天设备未连接）。烧录后需复测 REQ_SYNC 补数据、
实时笔迹延迟、两块板同房间互通、MTU 协商（屏幕徽标 `BT <mtu>`）。

---

## 2026-12-03 傍晚：真机烧录 + 两处只有真机才暴露的 bug

两块板（KingVer-83F8 / KingVer-8954）已烧 `2.1-sharedcore`，`pio run` Flash 40.0% / RAM 35.9%。

### 一、第一个固件上电就进复位循环

症状：两块板都在 ~600ms 崩，`Guru Meditation (Cache error)`，
`PC` 落在 `memmove`，回栈是 `esp_flash_init → read_id_core`。

根因不是我的代码，是链接期符号被顶掉了：`-Z build-std` 会强制编译 `compiler_builtins`
并导出 `memcpy/memmove/memset/memcmp/bcmp` 弱符号，它们被放进 **flash**。链接器优先挑中
它们，替掉了 IDF 原本 ROM/IRAM 的实现。flash 初始化时缓存是关的，调 `memmove` 立刻取指失败。
`-Z build-std-features=`（清空特性）关不掉——bare-metal 目标下它是强制打开的。

修法写在 `scripts/build-core-esp32.ps1`：编完对 `.a` 跑
`objcopy --redefine-sym memcpy=kv_rs_memcpy`（五个都改）。对象内部引用跟着改名
（只在缓存打开的应用态执行，安全），外部引用回落到 IDF 的实现。脚本末尾会 nm 校验，
有残留就构建失败。修好后 `memmove` 从 `0x400ec3d0`（flash）变成 `0x400912f0`（IRAM，强符号）。

### 二、设备连上却从不要画面

GAP 刚连上就发 `REQ_SYNC`，此时手机还没打开通知（CCCD 没写），那条报文直接消失。
Bluedroid 分支的 `BLECharacteristicCallbacks` **没有** `onSubscribe`（只有 NimBLE 有），
所以拿不到订阅回调。改为连接后每 400ms 补发一次，最多 8 次，对端一旦写入数据就停。

### 三、协议实测（tools/ble_probe.py，新增）

绕开服务器直接连设备，做完整来回：连上收 `REQ_SYNC`/`HEARTBEAT` → 下发 4 条已知坐标 →
再发 `REQ_SYNC` 要历史 → 比对回吐坐标。

两块板都是 **4/4 坐标一致**，一次回吐 1192 条历史不掉线。证明：下行解码（`kv_dec_feed`）、
上行编码（`kv_write_header`）、36 字节布局在真机上全部正确。

已知非缺陷现象：手在屏幕上连续画时，发送队列长期满，历史回吐会被挤掉（探针会误报失败）；
触摸面板本身也会产生大量笔迹进历史。

### 四、双板经服务器联通（tools/relay_test.py，新增）

一个进程同时演两台手机（两条 BLE + 两个 WS），再开第三个 WS 客户端当"画画的人"，
往房间灌 4 条已知坐标；随后全部断开，单独连每块板发 `REQ_SYNC`，用设备自己的历史取证。

结果：两块板历史里都是 **4/4 坐标命中**，服务器日志显示房间建立/进出/销毁正常，
无重名、无残留房间。统计显示转发无损：

| 桥 | 设备上行 | 收到 WS | 写入设备 | 写失败 |
|---|---|---|---|---|
| PC-A (83F8) | 7 包 | 36 帧 | 5904 字节（164 包） | 0 |
| PC-B (8954) | 157 包 | 8 帧 | 420 字节（11 包） | 0 |

PC-B 收到的 8 帧正好等于 PC-A 的 7 包 + TESTER 的 4 包按 6 包/帧打包后的量，
说明「收多少转多少」没有丢。

未覆盖：**设备 A 自己画的笔迹流到 B 的历史里**这一项是跳过的——自动化里造不出真实触摸，
只有手指按下设备才会自己上行。它的三个组成环节都已单独验证过（设备上行编码在
`ble_probe.py` 那轮收到过 187 条真实笔迹、WS 双向转发有计数、BLE 写入有 4/4 命中），
但组合起来那一下仍建议你随手画一刀再跑一次 `relay_test.py` 确认。

### 五、手机端降功耗（APK 2.3）

改动集中在"射频与系统唤醒"，不动协议：

| 位置 | 原来 | 现在 | 为什么 |
|---|---|---|---|
| 前台通知 | 每秒重建一次 | 文本真的变了且距上次 ≥5s 才重建 | 每秒一次通知更新会持续唤醒系统 UI，锁屏待机时是纯浪费 |
| 扫描占空比 | 一律 SCAN_MODE_LOW_LATENCY | 首轮高占空比抢一次快连，之后降 LOW_POWER | 满负荷扫描约等于屏幕常亮的耗电 |
| 扫描重试 | 固定 2s，无限循环 | 2s→4s→8s→16s→32s 封顶 + 抖动 | 设备不在身边时原来会让射频几乎常开 |
| 息屏 | 继续扫 | 直接停扫，亮屏广播再恢复 | BLE 扫描是手机端最贵的单项 |
| 连接间隔 | 恒定 BALANCED | 息屏且 30s 无数据降 LOW_POWER，一有笔画立刻升回 | 省电但不牺牲手感 |
| WS 重连 | 8s 封顶 | 60s 封顶 + 0~30% 抖动 | 服务器长时间不可达时别一直握手 |
| 队列轮询 | 200ms | 400ms | 空闲唤醒次数减半 |

BleLink 里的 6 条弃用 API 警告都是 API 32 及以下的兼容分支（setValue / writeDescriptor /
旧版 onCharacteristicChanged），已用 Build.VERSION.SDK_INT 分流，属故意保留。
息屏广播用 ContextCompat.registerReceiver 加 RECEIVER_NOT_EXPORTED 注册，符合 Android 13+ 要求。

---

## 2026-12-03 傍晚：连续笔迹丢失（清屏能过、画线不能）

**现象**：板子上按清屏，手机画布跟着清；但在板子上画，手机上一笔都没有。

清屏是单包、笔迹是连续包——这个差别直接指向发送侧的流控，而不是链路断了。

### 根因：`notify()` 失败被丢掉，而报文已经出队

`BleTransport::flushTx()` 原来是「出队 → setValue → notify()」，**不看 notify 的返回值**。
Arduino BLE 的 `notify()` 返回 `void`，失败通过 `BLECharacteristicCallbacks::onStatus`
上报；控制器 TX 缓冲满时 `esp_ble_gatts_send_indicate` 返回非 ESP_OK，通知就地被丢。
连续画线每秒几百包，很容易把缓冲撞满；单条清屏几乎总能挤进去。

### 改法（固件 `src/ble_transport.cpp`）

1. 给 TX 特征挂 `TxStatusCallbacks`，`onStatus` 里只要不是 `SUCCESS_NOTIFY` 就置失败标记
   （`ERROR_GATT` 缓冲满、`ERROR_NOTIFY_DISABLED` 对端还没订阅，都算）。
2. `flushTx` 改为**先复制到帧缓冲、不出队**，`notify()` 成功之后才推进 `txHead`。
   失败就原样留着下一轮重发，一包不丢。
3. 自适应节奏：失败时 `txInterval += 4ms`（上限 80ms），成功后每帧 `-1ms` 收回 16ms。
   等于用重试次数做背压，比固定 16ms 硬顶要稳。
4. 重新连上时把 `txInterval` 复位。

### App 侧同时补的两处（APK 2.4）

- **设备连上后主动补画面**：新增 `nativeResync`（Rust：`Link::resync_packets` →
  `SYNC_CLEAR` + 逐条 `SYNC_DATA`），在 CCCD 订阅完成/MTU 回调之后发一次。
  同时 `Link` 收到 `REQ_SYNC` 会置位并由 `Engine` 自动回答——原来 App **完全不响应**
  设备的同步请求，只有另一台设备会回，单设备场景下永远补不上。
- **BLE 断开时不再往队列里堆下行帧**：原来断线期间最多积 1024 帧，重连后要排十几秒
  陈旧数据，新笔画全堵在后面。现在断线直接丢，靠上面的重连补发对齐。

空画布不会发 `SYNC_CLEAR`（否则会把设备上已有的画擦掉），有单测锁住这条。

---

## MTU 卡在 23 的根因（2026-12-03 修）

现象：手机侧日志 `MTU = 23`，设备换成 247 也上不去。一包只能带 20 字节，
而一帧（帧头 3 + 一个报文 36）是 39 字节 —— 整帧 `notify` 超长被控制器丢，
`onStatus` 报失败，`flushTx` 就一直重试同一帧，表现成「连上了但界面一动不动」。

两层原因，都得修：

1. **App 要 MTU 的时机错了**（主因）。
   `onServicesDiscovered` 里 `writeDescriptor(CCCD)` 之后紧跟着 `requestMtu(247)`。
   Android 同一时刻只允许一个 GATT 操作飞行，这一个会被框架直接吞掉——API 不报错，
   只是永远等不到 `onMtuChanged`。
   改：在 `onDescriptorWrite` 里要，另加 600ms 兜底；失败重试一次；每次重连把
   `mtu` 复位成 23 重谈。
2. **协议层得能在 23 上活下来**（兜底）。
   - 固件：`flushTx` 按 `mtu-3` 切片发，一帧可以跨多个 notify；失败只回退到
     `frameSent` 继续，不丢整帧。
   - App：`BleLink.write` 同样按 `mtu-3` 切片。
   - `FrameDecoder` 增加帧长校验（必须是 36 的整数倍），半帧后能立刻重新找帧头。
   - `payload_limit` 仍保底一个报文（36），不因为 MTU 小就编不出帧。

代价：MTU=23 时一帧拆两包、每个连接事件只能走一包，同步 1000 条约 20 秒；
MTU 谈到 247 后恢复正常（一帧 6 个报文）。**MTU 23 只是降级路径，不是目标状态。**

## 一台手机连多块板（APK 2.5）

```
        ┌── BLE ── 板 A（引擎 A，画布 A）──┐
手机 ───┤                                 ├─ Hub：报文在引擎之间直接互转
        └── BLE ── 板 B（引擎 B，画布 B）──┘
                     │
                     └─ 可选：一条 WebSocket 进房间（连远程的板）
```

- 扫描统一由 `BridgeService` 做（`SCAN_MODE_LOW_POWER`，每 60 秒开 10 秒），
  扫到新的 MAC 就 `new Dev`：一条 `BleLink`（钉死地址、不再自己扫）+ 一个独立引擎
   + 一个写线程。
- 报文路由在 `BridgeService.callbackFor`：某块板的引擎上行 → 同时喂给「服务器」和
  「本机其它板的引擎下行」。本地这一段不经服务器，断网也能用。
- **界面只画一次**：`nativeFeedBle/FeedCloud` 新增 `show` 参数。真实来源（BLE）
  传 true，本机转发和其它引擎传 false —— 画布照样更新（各自要能给自己那块板补画面），
  但不重复回调 `onStrokes`。
- **后连上的板能看到之前的画**：新增 `nativeSnapshotFrames(handle, mtu)`，把先连上
  那台引擎的画布导出成按目标 MTU 分好组的帧，灌进新引擎的下行侧；灌完就不再
  `resync`，否则同一批笔画会下发两遍。
- 服务器地址可以留空：纯本地直通，不建 WebSocket。

自测：`relay-core` 7 项（含「两块板转发不回环、界面不重复、画布同步」），
`core` 22 项（含 MTU=23 跨包重组）。

### 手动连接 / 断开（APK 2.6）

设备卡片里每台板一行：`● KingVer-83F8   MTU 247   [断开]`。

- **断开**：`Dev.manualOff = true` 后 `ble.stop()`。`BleLink` 的 `wantConnection`
  置 false，断线回调也不会再自动重连，提示语从「正在重连…」变成「已断开」。
  引擎和画布**保留**，所以重新连上时不用再补一遍历史（`onBleReady` 会走快照同步）。
- **连接**：`ble.start()` 会把 `failStreak` 清零，立刻发起连接，不用等 2→32 秒的退避。
- **长按一行移出列表**：断开 + `nativeDestroy` 释放引擎 + 地址记进 `ignored`，
  本轮运行内扫描器不会再把它拉回来（重启服务后恢复可发现），用于腾出 4 台的名额。
- 扫描循环加了代号 `scanGen`：服务重启时自增，挂在 Handler 上的旧循环链自动作废，
  不会出现两条扫描链并行。

## 写字误触（固件 2.4）

三个独立原因，都在 `main.cpp` 的触摸块里：

1. **越界坐标被当成点了按钮**（最主要）
   `map(p.x, 300, 3800, 0, 320)` 是线性外推，不裁剪。电阻屏边缘按压、
   抬手那一下会读到 300 以下或 3800 以上，算出负的 y 或 240+ 的 y，
   正好落进 `y < 20` / `y >= 210` 两个判断，于是写字时突然截图、进相册、
   改颜色、切休眠档位。现在 `p.x/p.y` 超出 250..3850 直接丢弃并断笔。

2. **笔画划过工具栏也算点击**
   以前只按当前坐标判定，不看是不是起笔。一笔从画区扫到顶栏就触发按钮。
   现在 `wasTouched == true`（正在画）时划进顶部/底部只断笔，不执行任何动作。

3. **抬手甩尾拉出飞线**
   单帧（约 10ms）位移超过 80px 才丢弃，40~80px 会被画成一条长直线。
   改成阈值 45px，并且**连续两帧**都大跳才认（真挪位置），
   只跳一帧直接丢——抬手那一帧的跳变不会再变成一条横穿屏幕的线。

附带：顶部按钮加 `zoneLatch`，按住不放只触发一次（以前 SLP 会连着切
30s→60s→5min→常亮）。

产物：`dist/KingVer-firmware-2.4-touch-guard.bin`（COM7 / COM8 已刷）

### 画区边缘死区（固件 2.5）

原来画区是 `constrain(x, thickness, 319-thickness)`：坐标被钳到边界，
手指压到边框会得到 0 或 319，钳完就是一条**贴着边线的长划线**。
这比不画更糟——看起来像自己多画了一笔。

改成整笔断掉：

```cpp
int margin = currentThickness > 5 ? currentThickness : 5;
if (x < margin || x > 319 - margin || y < 20 + margin || y > 209 - margin) {
    wasTouched = false; jumpRun = 0; return;
}
```

- 默认笔宽 2 → 死区 5px，画区 [5,314]×[25,204]，可用面积 96%
- 粗笔 12 → 死区 12px，笔触中心让开半个笔宽，不会压进顶栏/颜色条
- 边缘不是「钳住继续画」，是**这一笔到此为止**；手离开边缘再落下。重新起笔

同时把取点的非法值判定从 `250..3850` 收紧到校准区间 `300..3800`：
只要放过 250，`map` 出来就是负数，被 `constrain` 成 0 之后照样命中 `y < 20`。

## 「连上 App 之后不太行」（固件 2.6）

不连 App 时手感正常，一连上就发滞、断笔——原因是**发送路径和触摸采样在同一个 loop 里**，
任何一处等一等，手指就丢了。三处阻塞：

### 1. 实时书写走的是会阻塞的 `sendPacket`

```cpp
while (txCount + n > TX_PKT_CAP) { flushTx(); if (超时 400ms) return; delay(1); }
```

队列满时最多 `delay` 400ms。写字 100 包/秒，BLE 实际吞吐约 1~1.5KB/s，
队列迟早填满，然后每发一帧就停一次。→ 新增 `Transport::sendLive()`：
只入队，满了**挤掉最旧的一条**，绝不 delay。丢几条旧笔画比卡住手强。

### 2. 一条报文只带一条线，按帧发太多

每帧（约 10ms）发一条 36 字节报文 = 3.6KB/s，超过 BLE 能力。
→ 发送侧按 **32ms 合并**（`emitStroke`）：本机仍逐帧画，发出去的是
「上次落点 → 当前点」的直线。抬手时 `flushStroke` 补最后一小截。
历史仍然逐帧存（`addToHistory`），所以 resync 补的画面不残缺。

### 3. 补历史一次 for 循环推完

```cpp
for (int i = 0; i < historyCount; i++) sendPacket(...);   // 最多 1500 条
```

连上的瞬间正是要补历史的时候，主循环被按住几百毫秒到几秒。
→ 改成分片：每轮最多 24 条，`queued() > TX_PKT_CAP-40` 就停，下一轮继续。

### 4. 收包也没限流

`while (xQueueReceive(...))` 一次把队列里 100 条全画完，每条 `drawSmoothLine`
要画几十个圆。→ 每轮最多 20 条。

改完的效果：写字时 loop 每轮都是「采样一帧 + 发一条 + 画一段」，
队列再满也不会超过一轮的时间。

产物：`dist/KingVer-firmware-2.6-nonblock-tx.bin`

### 合并间隔 32ms → 20ms + 压力观测（固件 2.7）

`TX_MERGE_MS = 20`：发送量从约 30 条/秒升到 50 条/秒（1.8KB/s），
对端笔迹更贴手，但开始吃 BLE 的余量。

固件连上后每 2 秒在串口打一行：

```
[TX] q=12/455 int=16ms drop=0 busy=0 frames=59 mtu=247
```

| 字段 | 含义 | 判读 |
|---|---|---|
| `q` | 队列积压条数（容量 455） | 持续爬升 = 写得比发得快 |
| `int` | 当前发送间隔 ms | 往上爬 = 控制器一直在拒 |
| `drop` | 被挤掉、真丢了的报文 | 非 0 = 已经超了 |
| `busy` | notify 被拒次数 | 高 = 手机侧缓冲吃紧 |
| `frames` | 成功发出的帧数 | MTU 247 时一帧最多 6 条 |

监听工具：`python tools/tx_watch.py COM7 180`

调整依据：`drop` 长期为 0 且 `q` 在两位数以内 → 还有余量，可以再压到 16ms；
`q` 逐步逼近 455 或 `drop` 开始出现 → 20ms 已经是上限，退回 24~28ms。

## 顶栏收纳 + 指示灯开关（固件 2.8）

顶栏原来是 `Me / SNP / GAL / SLP / BT徽章 / On人数` 挤在 320px 里，写字时手一蹭
就点到截图或切了休眠档。现在只留四个入口：

```
[SET] [SNP] [GAL] [USR]        Me:名字
```

`SET` 打开设置页，五行：

| 行 | 内容 | 点一下 |
|---|---|---|
| LED | ON / OFF | 切换板上 RGB 指示灯 |
| SLEEP | NEVER / 30s / 1m / 5m | 循环切自动息屏 |
| NAME | 当前用户名 | 进键盘改名 |
| BLE | `BT 247` 或 `--` | 只显示 |
| ROOM | `3 ppl` | 打开在线名单 |

右上角 `CLOSE` 返回画板。

**指示灯默认关**，存在 `prefs("led")`，重刷不丢。三处顺带修掉：

1. `LED_ON` 是 `LOW`（共阳），`pinMode(OUTPUT)` 之后默认电平就是全亮——
   上电那一下三个灯一起亮。现在 pinMode 后立刻写 `LED_OFF`。
2. `setRGB()` 内部统一按 `ledEnabled` 拦截，不用每个调用点都判断。
3. 关灯时立刻写一次 `setRGB(false,false,false)`，不用等下一次闪烁周期。

## 后台常驻与消息提示（APK 2.7）

- **电池优化白名单**：`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`，点「开始中继」时
  如果还没豁免就弹系统对话框。已豁免则不打扰。Doze 会把进程冻住，GATT 回调停了
  板子就反复重连——这是「后台一会儿就断」的根因。
- **PARTIAL_WAKE_LOCK**：服务运行期间持有，屏幕可关但 CPU 不挂起。
  `stopWithTask="false"`，任务列表划掉也不停。
- **提醒通知提到 IMPORTANCE_HIGH**（横幅 + 震动），加节流：同文案 20 秒内
  不重复、任意两条间隔 3 秒，避免设备抖动重连时刷屏。

## 降功耗

App 侧：

| 项 | 之前 | 现在 |
|---|---|---|
| 状态 ticker | 1 秒 | 亮屏 2 秒 / 息屏 5 秒 |
| UI 笔迹回调 | 一直送 | 界面不可见时直接丢（画布照更，回来 replay） |
| BLE 连接间隔降档 | 息屏 30 秒后 | 亮屏 20 秒无数据 / 息屏 5 秒 |
| 扫描周期 | 固定 60 秒 | 无设备 30 秒 / 有设备 180 秒 |

板子侧：RGB 指示灯默认关闭（十几毫安，比屏幕待机还费）。

## 「App 上有画，板子上不同步」（固件 2.9 / APK 2.8）

四个原因叠在一起，共同点是**同一份画布被反复推了好多遍**，队列顶不住。

### 1. REQ_SYNC 重发风暴（主因）

设备刚连上时怕第一条 REQ_SYNC 在 CCCD 打开前被丢，每 400ms 重发一次、最多 8 次。
它靠 `peerHeard` 停下，而 `peerHeard` 只在「手机写特性」时置位 ——
可 App 补画面走的是 **notify**，永远不触发写入。

于是设备发满 8 次，App 每收到一次就把整份画布推一遍：

```
1400 条 × 8 遍 = 11200 条，发 4~5 秒，全挤在 512 帧的队列里
```

队列满了 `put()` 会丢最旧的 —— 丢掉的正是最先发的 SYNC_CLEAR 和最早的笔画，
板子上就只出现后半段，看起来就是「不同步」。

**修**：`parseRx` 里收到**任何**报文就置 `peerHeard`（能收到说明订阅早就生效了），
并把发送间隔重置回 16ms。

### 2. 每次 REQ_SYNC 都整份重推

即使停止重发，连接最初那几次请求仍会各推一遍。
**修**：`History` 加 `version`（内容每变一次 +1），`Engine` 记住上次推出去的版本，
**同一版本只答一次**；画布真的变了（新笔画/清屏）才重新推。
`relay-core` 新增测试 `repeated_req_sync_pushes_once_per_canvas_version`。

### 3. 后连上的板被别的板的画布覆盖

`onBleReady` 原来无条件从另一台设备拷画面进来。如果这台板**自己画过**
（引擎在断开时是保留的），拷进来就把自己的画覆盖掉了。
**修**：先看自己引擎的画布空不空（`nativeCanvasLen`），非空就补自己的；
只有空引擎（第一次连上）才向别的板借画面，借完 `nativeMarkSynced` 免得再推一遍。

### 4. 写失败直接丢帧

`writeLoop` 里 `d.ble.write(f)` 返回 false 就跳过，注释写着「靠 REQ_SYNC 自愈」——
但 REQ_SYNC 只在连上那几秒发，之后不会再来问，丢的这段永远补不上。
**修**：失败重试 4 次（间隔 20ms）。重复发同一条 SYNC_DATA 无害（同坐标重画一次）。

产物：`dist/KingVer-firmware-2.9-sync-fix.bin`、`dist/KingVerRelay-2.8-sync-fix.apk`
