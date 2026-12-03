#pragma once
#include <stdint.h>
#include <stddef.h>
#include <freertos/FreeRTOS.h>
#include "transport.h"

class BLEServer;
class BLECharacteristic;

class BleTransport : public Transport {
public:
    BleTransport();
    ~BleTransport() override;

    bool begin(const char* name) override;
    void poll() override;
    bool sendPacket(const uint8_t* pkt, size_t len) override;
    bool sendLive(const uint8_t* pkt, size_t len) override;
    bool isConnected() override { return connected; }
    uint16_t mtu() override { return mtuVal; }
    size_t queued() override { return txCount; }
    bool popConnectEvent() override;

    // ---- 压力观测（串口每 2 秒一行，调参用，正式版可以删） ----
    uint32_t statDrop = 0;      // 队列满被挤掉的报文数
    uint32_t statFrames = 0;    // 成功发出的帧数
    uint32_t statBusy = 0;      // notify 失败次数（控制器缓冲满）
    void printStats();          // 打印并清零，所以看到的是这 2 秒的增量

    void setPacketHandler(PacketHandler h) { handler = h; }

    // 以下由 BLE 回调（BT 任务）调用
    void onWriteData(const uint8_t* d, size_t n);
    void onLinkUp();
    void onLinkDown();
    void onLinkMtu(uint16_t m);
    // notify 的结果（框架在 onStatus 里报，失败时数据必须留在队列里）
    void onNotifyResult(bool ok) { lastNotifyOk = ok; }

private:
    void parseRx();
    void flushTx();

    BLEServer* server;
    BLECharacteristic* txChar;

    volatile bool connected;
    volatile uint16_t mtuVal;
    volatile bool connectEvent;
    volatile bool needAdv;
    // 对端是否已经开始跟我们说话（任何写入都算）。没说话就说明它可能还没开通知，
    // 连上时发的 REQ_SYNC 大概率被丢了，需要补发。
    volatile bool peerHeard;
    unsigned long lastTxMs;
    // 发送节奏：撞到缓冲就放慢，退下去之后再慢慢收回 16ms
    unsigned long txInterval;
    volatile bool lastNotifyOk;
    uint8_t syncTries;          // REQ_SYNC 已补发次数
    unsigned long nextSyncMs;

    // 发送队列：按报文存（不是字节），只在主任务里读写，不需要加锁
    uint8_t txBuf[TX_PKT_CAP * PKT_SIZE];
    size_t txHead;      // 报文下标
    size_t txCount;     // 排队中的报文个数

    // 当前正在发的帧。一帧可能跨多个 BLE 包：MTU=23 时一包只带 20 字节，
    // 而一帧（帧头 3 + 一个报文 36）是 39 字节，必须拆两包发。
    // 对端解码器是流式的（攒够 36 字节才切报文），所以拆开不影响语义。
    size_t frameLen;    // 本帧总字节数，0 表示还没组帧
    size_t frameSent;   // 本帧已发出的字节数
    size_t framePkts;   // 本帧包含的报文数
    size_t frameNext;   // 本帧发完后 txHead 应移动到的位置

    // 接收原始字节：BT 任务写、主任务读，需要临界区
    uint8_t rxRaw[1024];
    volatile size_t rxRawLen;
    portMUX_TYPE rxMux = portMUX_INITIALIZER_UNLOCKED;

    // 帧重组与帧头构造都交给 core/（Rust，和 App 同一份代码）
    kv_decoder* decoder;

    uint8_t frameBuf[FRAME_MAX_PAYLOAD + FRAME_HDR];
    PacketHandler handler;
};
