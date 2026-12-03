# KingVer 中继（Android）

手机端中继：一边用 BLE 连设备，一边用 WebSocket 连服务器，把两端字节互相搬运。
做成前台服务，锁屏/切后台连接不会断。

## 结构

| 文件 | 职责 |
|---|---|
| `BleLink.java` | 扫描、连接、开通知、协商 MTU、写特征值。只搬字节，不懂协议 |
| `RelayClient.java` | WebSocket 连接、入房、断线重连（1→2→4→8s 退避） |
| `PacketStream.java` | 与设备端对称的 `0xAA + 长度` 分帧/重组，输出 36 字节报文 |
| `BridgeService.java` | 前台服务：两条队列 + 两个写线程，把 BLE ↔ 云端串起来 |
| `MainActivity.java` | 填地址/房间/名字，申请权限，看日志 |

## 数据流

```
设备 --BLE notify--> BleLink --> bleIn(PacketStream) --36B 报文--> 重新分帧 --> WebSocket --> 服务器
设备 <--BLE write--- BleLink <-- toBle 队列 <-- 重新分帧 <-- cloudIn(PacketStream) <-- WebSocket <-- 服务器
```

**关键点**：手机不做报文级转发，而是先还原成 36 字节报文再重新分帧。这样两台设备
MTU 不同（比如 247 vs 185）也不会因为帧边界错位而解析失败。

## 构建

需要 **JDK 17**（AGP 8.x 不支持 JDK 25）和 **Android SDK 34**。

用 Android Studio：
1. `File > Open` 选 `android/` 目录
2. 首次同步会提示安装 SDK 34，同意即可
3. Run 到手机

命令行（已装 SDK 的情况）：
```bash
cd android
./gradlew assembleDebug
# 产物 app/build/outputs/apk/debug/app-debug.apk
```

## 用法

1. 先启动服务器：`cd server && npm start`（默认 8080）
2. 手机和电脑同一局域网，填 `ws://<电脑IP>:8080`
3. 房间号 6 位，两台手机填同一个
4. 名字不能重复（服务器会拒绝重名）
5. 点「开始中继」，看日志里出现 `BLE 已连接` + `已进入房间` 即可

## 已知限制

- 房间内名字必须唯一，这是当前协议用名字认人的结果
- BLE 断开会自动重扫，但需要设备重新广播（设备端已实现断开后重开广播）
- 服务器是单点，断了会重连但期间数据不补发；设备端靠 `REQ_SYNC` 自愈画面
