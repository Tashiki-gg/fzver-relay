# 改造方案：ESP-NOW 直连 → 蓝牙 + 互联网中继

基线版本：`baseline-espnow-20261203`（已备份到 `D:/esp32-backups/`）
目标：设备 ↔ 蓝牙 ↔ 手机 ↔ 互联网 ↔ 手机 ↔ 蓝牙 ↔ 设备

---

## 0. 结论先行

**协议不用改，只换管道。** 现在的跨设备数据单元只有一个 36 字节的 `sync_data` 结构，里面没有任何 ESP-NOW 专属的东西（`mac[6]` 是唯一的残留，填 0 即可）。画板、同步、心跳、在线名单这些逻辑全部与传输方式无关。

所以改造的本质是：**把 7 个 `esp_now_send()` 调用点收敛到一个 `Transport` 接口后面**，然后写一个 BLE 实现。上层代码改动约 15 行。

真正的工作量在两边：**手机 App（双连接中继）** 和 **一个房间广播服务器**。设备端反而是最简单的部分。

---

## 1. 现状盘点

### 数据单元

```c
typedef struct sync_data {   // 实测 sizeof = 36，offset 17 是编译器填充
    uint8_t  cmd;            // 0      指令
    char     sender[16];     // 1      发送者名字
    /* pad */                // 17     ← 空着，可用作序号/标志位，不改包长
    int16_t  x0, y0, x1, y1; // 18-25 线段端点
    uint16_t color;          // 26     RGB565
    uint8_t  t;              // 28     笔宽
    uint8_t  mac[6];         // 29-34  ESP-NOW 源 MAC（BLE 下不需要）
} sync_data;
```

### 指令集（6 条，全部要在新链路里支持）

| 指令 | 值 | 触发点 | 频率 |
|---|---|---|---|
| `CMD_DRAW` | 1 | 手指移动，每次位移一包 | 高，最高约 500 包/秒 |
| `CMD_CLEAR` | 2 | 点 CLR 按钮 | 一次性 |
| `CMD_HEARTBEAT` | 3 | 每 2.5 秒 | 低 |
| `CMD_REQ_SYNC` | 4 | 上电/改完名字 | 一次性 |
| `CMD_SYNC_DATA` | 5 | 同步时回放历史 | 突发，最多 1500 包 |
| `CMD_SYNC_CLEAR` | 6 | 同步前先清空对端 | 一次性 |

### 发送点（`src/main.cpp`，共 7 处）

| 行号 | 场景 |
|---|---|
| 409 | 上电后请求同步 |
| 458 / 461 | 同步时发 `SYNC_CLEAR`、逐条发 `SYNC_DATA` |
| 468 | 心跳 |
| 519 | 设置完名字后请求同步 |
| 580 | 清屏广播 |
| 603 / 611 | 画线、落笔点 |

### 三条必须尊重的现有约束

1. **在线判定靠 8 秒窗口 + 2.5 秒心跳**（`getOnlineCount()`）。BLE 链路断开是明确事件，比心跳超时更可靠，但为了少改代码，先保留心跳机制。
2. **身份靠 `sender` 名字**（`updatePeer()` 用 `strcmp` 比名字）。名字重复会串。改成服务器中继后可以引入 userId，但那要动协议——第一版先要求房间内名字唯一。
3. **同步是突发流量**：1500 包 × 36B = 54KB，ESP-NOW 下用 `delay(3)` 硬拖，传完要 4.5 秒。这条链路换成 BLE 后必须重新设计节奏（见 §4.2）。

---

## 2. 目标架构

```
┌─────────┐   BLE GATT    ┌──────────┐   WSS    ┌──────────┐   WSS    ┌──────────┐   BLE GATT   ┌─────────┐
│ 设备 A  │◄────────────► │  手机 A  │◄────────►│  中继    │◄────────►│  手机 B  │◄────────────►│ 设备 B  │
│peripheral│  36B 帧/批量  │ central  │  房间广播 │ 服务器   │          │ central  │              │peripheral│
└─────────┘               └──────────┘          └──────────┘          └──────────┘              └─────────┘
   画板/触摸/SD              双连接中继           房间隔离              双连接中继              画板/触摸/SD
```

关键点：**手机是双向中继**，对设备来说它伪装成"对端"，对服务器来说它伪装成"设备"。手机不做业务逻辑，只做 BLE ↔ WSS 的字节透传（外加房间号和重连）。

这样设计的好处：设备端固件只认 BLE，服务器只认 WSS，两边互不知道对方存在，各自可独立测试。

---

## 3. 实施步骤

### 步骤 1：抽出传输层（设备端，改动量小）

新建 `src/transport.h`：

```cpp
#pragma once
#include <stdint.h>
#include <stddef.h>

class Transport {
public:
    virtual ~Transport() {}
    virtual bool begin(const char* deviceName) = 0;
    virtual bool sendPacket(const uint8_t* pkt, size_t len) = 0;              // 单包 36B
    virtual bool sendBatch(const uint8_t* pkts, uint8_t count) = 0;           // 批量，count×36B
    virtual void poll() = 0;                                                  // 主循环里调用
    virtual bool isConnected() = 0;
};

extern Transport* g_transport;
```

改 `main.cpp`：
- 7 处 `esp_now_send(broadcastAddress, (uint8_t*)&x, sizeof(x))` → `g_transport->sendPacket((uint8_t*)&x, sizeof(x))`
- `OnDataRecv` 里的 `xQueueSendFromISR(dataQueue, ...)` 保留，改为由 transport 的内部回调调用
- `updatePeer(packet.sender, packet.mac)` 里的 mac 传 `nullptr`，`drawOnlineList()` 把 MAC 那列换成 `"BLE"`
- `sendBatch` 用于同步循环，替换 `delay(3)`

**验收**：`-DUSE_ESPNOW=1` 编译，ESP-NOW 版本行为与基线完全一致（回归基线，防止改坏）。

### 步骤 2：BLE GATT 服务（设备端，改动量中）

用 **NimBLE-Arduino**，不用 Bluedroid。理由：Bluedroid 占 ~600KB flash / ~50KB RAM，NimBLE 只要 ~150KB / ~10KB；而且纯 BLE 方案不再需要 WiFi，省下的内存刚好抵消。

服务 UUID 用 Nordic UART 兼容的，好处是现成的 BLE 调试 App（nRF Connect、LightBlue）能直接测，不用先写手机端：

| 角色 | UUID | 属性 |
|---|---|---|
| Service | `6E400001-B5A3-F393-E0A9-E50E24DCCA9E` | — |
| RX（手机→设备） | `6E400002-...` | Write, WriteWithoutResponse |
| TX（设备→手机） | `6E400003-...` | Notify |

广播名：`KingVer-XXXX`（MAC 末两字节），手机端据此区分多台设备。

### 步骤 3：分包与重组（设备端，改动量小但必须做对）

**问题**：`sync_data` 是 36 字节，而 BLE 默认 MTU 23 时单次 write 只有 **20 字节**。一包装不下。

**两道保险都要上**：

1. 手机连接后立刻协商 MTU：Android `requestMtu(247)`，iOS 用 `maximumWriteValueLength`。协商成功后单包 244 字节，36B 一包能塞下。
2. 设备端仍然实现重组缓冲，用帧头 `[0xAA][seq][total][payload...]`，收齐 total 段再投递。**不能只依赖 MTU 协商**——iOS 上限 185、部分安卓 ROM 限制更低，而且 MTU 协商会失败。

设备端发送方向同理：一次 notify 最多 `MTU-3` 字节，超过就要拆。

### 步骤 4：批量帧（设备端 + 协议，改动量小，收益最大）

**问题**：同步阶段 1500 包，若一包一次 notify，按 7.5ms 最小间隔要 11 秒，还会把手机和服务器打满。

**方案**：定义批量帧，一个 notify 装 N 条：

```
[0x02][count 1B][N × 36B]      // N ≤ 6（MTU 247 时 216B 负载）
```

1500 包 → 250 次 notify → 按 20ms 间隔 **5 秒传完**，比原来 ESP-NOW 的 4.5 秒相当，但服务器和手机压力小得多。

**实时笔迹也要批量化**：现在 loop 里 `delay(2)`，最快 500 包/秒 = 18KB/s，会超过 BLE 实际吞吐（约 10-20KB/s，取决于手机）。改成**攒批发送**：每 20-30ms 把这段时间画的线段打包发一次。代价是延迟增加 20-30ms，肉眼无感；收益是不丢包、不积压。

### 步骤 5：中继服务器（改动量小）

**选 WebSocket，不选 MQTT。** 理由：房间隔离、成员变化通知、断线清理这些都要自己写逻辑，MQTT 还得额外配 broker、ACL、鉴权，绕了一圈还是得写业务代码。一个 `ws` + Map 的房间服务 200 行内解决。

接口（JSON 控制帧 + 二进制数据帧）：

```
→ {type:"join", room:"482913", name:"Alice"}
← {type:"joined", peers:["Bob"]}
→ {type:"leave"}
   [binary frame]  原样转发给同房间其他所有连接
← {type:"peer_join"/"peer_leave", name:"Bob"}
```

- 房间号 6 位数字，先加入者生成，存设备 NVS
- 数据帧不做解析，纯转发（36B 或批量帧），服务器不关心画板语义
- 部署：1 核 1G 云主机 + `wss://` 证书；联调阶段可先用 Cloudflare Tunnel 免备案

### 步骤 6：手机端（改动量最大，取决于形态）

**这是唯一需要你拍板的地方。**

| 方案 | 适合场景 | 硬伤 |
|---|---|---|
| **微信小程序** | 手机摆在设备旁边、前台使用 | **切后台/锁屏即断 BLE**，无法保活；iOS 要用户授权；单次写入长度受系统限制 |
| **Android 原生（Kotlin）** | 揣兜里走动、锁屏也要收笔迹 | 只有安卓；要签名打包、手动装 APK |
| **Flutter 双端** | 想两端都要 | iOS 后台同样受限，工作量翻倍，收益不明显 |

**我的判断**：如果这画板是**桌面场景**（两台设备对着用，手机就放旁边、屏幕常亮），选**微信小程序**——BLE API + WebSocket API 都现成，不用装不用签名，最快能跑通。如果要**随身走动、锁屏不断线**，只能 Android 原生 + 前台服务，小程序物理上做不到。

小程序端的三个关键 API：`wx.openBluetoothAdapter` → `wx.createBLEConnection` → `wx.writeBLECharacteristicValue`，配 `wx.connectSocket` 走 WSS。

### 步骤 7：联调与验收

| 测试项 | 方法 | 通过标准 |
|---|---|---|
| 单端自环 | 手机同时连云 + 连 BLE，服务器回显自己 | 一笔画出，原样返回 |
| 双机笔迹 | 两台设备同房间互画 | 端到端延迟 < 300ms，无断线 |
| 中途加入 | 画 500 笔后第三台加入 | 5-8 秒内画面完全一致 |
| 断线重连 | 拔手机 WiFi / 走出蓝牙范围 | 30 秒内自动恢复，笔迹不重复不丢 |
| 长时稳定 | 连续画 1 小时 | 零掉线，内存不涨 |

---

## 4. 必须你确认的 4 件事

1. **手机端形态**：微信小程序 / Android 原生 / 双端？——决定工作量的大头。
2. **服务器**：有没有现成云主机、域名？要备案吗？（wss 需要证书，否则小程序会拒绝连接）
3. **是否保留 ESP-NOW**：同一份固件用 `-DUSE_ESPNOW` 编译开关保留双模，还是彻底替换？建议保留（便于回归对比，几乎零成本）。
4. **房间规模**：一对一，还是多设备同房间？现有代码是广播模式，多设备天然支持，但要确认服务器房间人数上限。

---

## 5. 已知风险

| 风险 | 影响 | 对策 |
|---|---|---|
| BLE 吞吐顶不住实时笔迹 | 笔迹卡顿、延迟累积 | 攒批发送（§4），每 20-30ms 一批 |
| 中继手机耗电 | 1 小时约 15-20% | UI 上提示"中继模式"，或接电源 |
| 服务器是单点 | 断了全链路断 | 设备端加超时提示（复用 LED 常亮红），手机端自动重连 |
| 名字重复会串 | 两人同名，在线名单和同步错乱 | 第一版要求房间内名字唯一；后续在 offset 17 那个填充位塞 userId |
| iOS 后台 BLE 受限 | 锁屏后中继中断 | 若必须后台，只能走 Android 原生 + 前台服务 |

---

## 6. 建议的推进顺序

先做 **步骤 1 + 2 + 3**（设备端），用 nRF Connect 这类通用 BLE 调试 App 直接给设备发字节，验证设备能收能发、画板能画出来。**不依赖任何手机端代码就能验证一半的链路**。

设备端通了再做服务器（步骤 5），用两个 WebSocket 客户端脚本互发，验证房间转发。

最后写手机端（步骤 6）——此时两端都是已知良品，问题只可能出在 App 里，调试范围最小。
