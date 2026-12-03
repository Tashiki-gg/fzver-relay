#pragma once
#include <stdint.h>
#include <stddef.h>

// ---------------------------------------------------------------------------
// 线上协议（设备 <-> 手机，双向一致）
//
//   帧 = 0xAA | len_lo | len_hi | payload[len]
//
// payload 是 36 字节报文首尾相接的字节流，**帧边界与报文边界无关**：
// 接收方把 payload 逐字节追加进重组缓冲，攒够 36 字节就切出一个报文。
//
// 协议实现已经搬到 core/（Rust），和 Android App 编译的是同一份代码——
// 之前两端各写一遍，MTU=23 时对"一帧能装多少"的假设不一致，
// 连上了却同步不了。这里只保留接口，不再有第二份实现。
// ---------------------------------------------------------------------------
#include "kingver_core.h"

#define PKT_SIZE           KV_PKT_SIZE
#define FRAME_HDR          3
#define FRAME_MAX_PAYLOAD  KV_MAX_PAYLOAD

// 发送队列按报文计（不是字节）：一帧只发整数个报文，帧头才不会被截断
#define TX_PKT_CAP         455          // ≈ 16KB

typedef void (*PacketHandler)(const uint8_t* pkt, size_t len);

class Transport {
public:
    virtual ~Transport() {}
    virtual bool begin(const char* name) = 0;
    virtual void poll() = 0;                                   // 主循环里调用
    virtual bool sendPacket(const uint8_t* pkt, size_t len) = 0;
    // 实时路径（写字）。队列满时丢最旧的一条，**绝不阻塞**。
    // 触摸和发送跑在同一个 loop 里，只要这里等一下，手感就没了。
    virtual bool sendLive(const uint8_t* pkt, size_t len) = 0;
    virtual bool isConnected() = 0;
    virtual uint16_t mtu() = 0;
    virtual size_t queued() = 0;
    virtual bool popConnectEvent() = 0;                        // 连上时返回一次 true
};
