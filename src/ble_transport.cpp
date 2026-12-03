#include "ble_transport.h"
#include <Arduino.h>
#include <BLEDevice.h>
#include <BLEServer.h>
#include <BLE2902.h>

// Nordic UART 兼容 UUID：nRF Connect / LightBlue 能直接认出来，便于脱离手机 App 调试
static const char* SVC_UUID = "6E400001-B5A3-F393-E0A9-E50E24DCCA9E";
static const char* RX_UUID  = "6E400002-B5A3-F393-E0A9-E50E24DCCA9E";  // 手机 -> 设备
static const char* TX_UUID  = "6E400003-B5A3-F393-E0A9-E50E24DCCA9E";  // 设备 -> 手机

static BleTransport* s_self = nullptr;

// 16ms 一帧的发送节奏：既让实时笔迹延迟可接受，又不会把控制器缓冲打爆
static const unsigned long TX_INTERVAL_MS = 16;

class SrvCallbacks : public BLEServerCallbacks {
    void onConnect(BLEServer* s) override {
        if (s_self) s_self->onLinkUp();
    }
    void onConnect(BLEServer* s, esp_ble_gatts_cb_param_t* p) override {
        // 协商更短的连接间隔（单位 1.25ms，12 = 15ms），否则默认 40ms 会让笔迹明显滞后
        s->updateConnParams(p->connect.remote_bda, 12, 24, 0, 400);
    }
    void onDisconnect(BLEServer* s) override {
        if (s_self) s_self->onLinkDown();
    }
    void onMtuChanged(BLEServer* s, esp_ble_gatts_cb_param_t* p) override {
        if (s_self) s_self->onLinkMtu(p->mtu.mtu);
    }
};

class RxCallbacks : public BLECharacteristicCallbacks {
    void onWrite(BLECharacteristic* c) override {
        if (s_self) s_self->onWriteData(c->getData(), c->getLength());
    }
};

// notify() 在这个框架里返回 void，发没发出去只能靠这个回调知道。
// 控制器缓冲满 / 对端没订阅 都会走到这里 —— 这是唯一能拿到失败信号的地方。
class TxStatusCallbacks : public BLECharacteristicCallbacks {
    void onStatus(BLECharacteristic* c, Status s, uint32_t code) override {
        (void)c; (void)code;
        // 只要不是"发出去了"就算失败：缓冲满、对端没订阅、没客户端，统统不出队
        if (s != SUCCESS_NOTIFY && s != SUCCESS_INDICATE) {
            if (s_self) s_self->onNotifyResult(false);
        }
    }
};

BleTransport::BleTransport()
    : server(nullptr), txChar(nullptr), connected(false), mtuVal(23),
      connectEvent(false), needAdv(false), peerHeard(false), lastTxMs(0),
      txInterval(TX_INTERVAL_MS), lastNotifyOk(true),
      syncTries(0), nextSyncMs(0),
      txHead(0), txCount(0),
      frameLen(0), frameSent(0), framePkts(0), frameNext(0),
      rxRawLen(0),
      decoder(kv_dec_new()), handler(nullptr) {}

BleTransport::~BleTransport() {
    if (decoder) {
        kv_dec_free(decoder);
        decoder = nullptr;
    }
}

bool BleTransport::begin(const char* name) {
    s_self = this;

    BLEDevice::init(name);
    // 本地 MTU 必须在 init 之后、连接之前设。不设的话 Bluedroid 只认默认 23，
    // 手机发 requestMtu(247) 会被拒，双方永远停在 23 —— 一包只能带 20 字节。
    // 注意它返回的是 esp_err_t，成功是 0，不能当 bool 判断。
    esp_err_t mtuRc = BLEDevice::setMTU(517);
    if (mtuRc != ESP_OK) {
        Serial.printf("[BLE] setMTU(517) 失败 rc=%d\n", (int)mtuRc);
    } else {
        Serial.println("[BLE] 本地 MTU = 517（等手机协商）");
    }

    server = BLEDevice::createServer();
    server->setCallbacks(new SrvCallbacks());

    BLEService* svc = server->createService(SVC_UUID);

    txChar = svc->createCharacteristic(TX_UUID, BLECharacteristic::PROPERTY_NOTIFY);
    txChar->addDescriptor(new BLE2902());   // CCCD，Bluedroid 不自动加
    txChar->setCallbacks(new TxStatusCallbacks());   // 只为了拿 notify 的失败信号

    BLECharacteristic* rxChar = svc->createCharacteristic(
        RX_UUID, BLECharacteristic::PROPERTY_WRITE | BLECharacteristic::PROPERTY_WRITE_NR);
    rxChar->setCallbacks(new RxCallbacks());

    svc->start();

    BLEAdvertising* adv = BLEDevice::getAdvertising();
    adv->addServiceUUID(SVC_UUID);
    adv->setScanResponse(true);
    adv->setMinPreferred(0x06);
    adv->setMinPreferred(0x12);
    BLEDevice::startAdvertising();
    return true;
}

// ---------------------------------------------------------------------------
// 连接事件
// ---------------------------------------------------------------------------
void BleTransport::onLinkUp() {
    txHead = 0;
    txCount = 0;
    frameLen = 0;
    frameSent = 0;
    rxRawLen = 0;
    if (decoder) kv_dec_reset(decoder);
    lastTxMs = millis();
    connected = true;
    // 刚连上还没订阅，这时候发的 REQ_SYNC 会被对端丢掉。改成连接后隔一会儿重发几次，
    // 对端一开口（任何写入）就停 —— Bluedroid 分支没有 CCCD 订阅回调，只能这么兜。
    peerHeard = false;
    txInterval = TX_INTERVAL_MS;
    syncTries = 0;
    nextSyncMs = millis() + 250;
}

void BleTransport::onLinkDown() {
    connected = false;
    peerHeard = false;
    needAdv = true;
    frameLen = 0;          // 半截帧丢掉，别带到下一条链路
    frameSent = 0;
    if (decoder) kv_dec_reset(decoder);   // 丢掉半截帧，别拼进下一次连接
}



void BleTransport::onLinkMtu(uint16_t m) {
    if (m >= 23 && m != mtuVal) {
        mtuVal = m;
        Serial.printf("[BLE] MTU = %u（一包 %u 字节，一帧 %u 个报文）\n",
                      (unsigned)m, (unsigned)(m > 3 ? m - 3 : 20),
                      (unsigned)kv_packets_per_frame(kv_payload_limit(m)));
    }
}

bool BleTransport::popConnectEvent() {
    if (!connectEvent) return false;
    connectEvent = false;
    return true;
}

// ---------------------------------------------------------------------------
// 接收：BT 任务只做拷贝，解析放在主任务的 poll() 里
// ---------------------------------------------------------------------------
void BleTransport::onWriteData(const uint8_t* d, size_t n) {
    if (d == nullptr || n == 0) return;
    if (!peerHeard) {
        peerHeard = true;   // 对端能写说明 CCCD 早就打开了，不用再补发 REQ_SYNC
        // 连通初期对端还没订阅，notify 连败会把发送间隔推到 60~80ms。
        // 既然它开始说话了，链路就是通的，之前那些失败不算数，直接回到最快档。
        txInterval = TX_INTERVAL_MS;
    }
    portENTER_CRITICAL(&rxMux);
    size_t room = sizeof(rxRaw) - rxRawLen;
    if (n > room) n = room;            // 溢出就丢尾部，上层靠 REQ_SYNC 自愈
    memcpy(rxRaw + rxRawLen, d, n);
    rxRawLen += n;
    portEXIT_CRITICAL(&rxMux);
}

void BleTransport::parseRx() {
    uint8_t tmp[sizeof(rxRaw)];
    size_t len;
    portENTER_CRITICAL(&rxMux);
    len = rxRawLen;
    if (len) memcpy(tmp, rxRaw, len);
    rxRawLen = 0;                 // 半截帧由解码器自己留着，这里不用再存
    portEXIT_CRITICAL(&rxMux);
    if (len == 0 || decoder == nullptr) return;

    // 帧重组、找帧头、切报文全部在 core/ 里做（和 App 同一份代码）。
    // 每次只喂 8 个报文大小的字节，输出缓冲留在 12 个报文：上一轮残留的半截报文
    // （最多 35 字节）可能在这一块开头补齐，于是这一轮会多切出一个。
    // 缓冲给小了 kv_dec_feed 会静默丢掉装不下的报文，这里留足余量。
    uint8_t pkts[PKT_SIZE * 12];
    const size_t IN_CHUNK = PKT_SIZE * 8;
    size_t done = 0;
    while (done < len) {
        size_t chunk = len - done;
        if (chunk > IN_CHUNK) chunk = IN_CHUNK;
        size_t n = kv_dec_feed(decoder, tmp + done, chunk, pkts, sizeof(pkts));
        done += chunk;
        for (size_t off = 0; off + PKT_SIZE <= n; off += PKT_SIZE) {
            // 收到任何报文都说明对端已经订阅上了、链路是通的，之前发的
            // REQ_SYNC 至少有一条到达，不用再重发。
            //
            // 原来只有「对端写特性」才置 peerHeard。但 App 补画面走的是 notify，
            // 永远不触发写入 —— 于是设备把 REQ_SYNC 发满 8 次（每 400ms 一次），
            // 而 App 每收到一次就把整份画布重推一遍（1400 多条），四五遍叠在一起
            // 把发送队列打爆，画面只成功补上一部分，表现就是「同步失败」。
            if (!peerHeard) {
                peerHeard = true;
                // 链路已确认双向通，之前 notify 连败推出来的慢速档作废
                txInterval = TX_INTERVAL_MS;
            }
            if (handler) handler(pkts + off, PKT_SIZE);
        }
    }
}// ---------------------------------------------------------------------------
// 发送：字节队列 + 定时分帧，天然起到限流作用
// ---------------------------------------------------------------------------
bool BleTransport::sendPacket(const uint8_t* pkt, size_t len) {
    if (!connected || pkt == nullptr) return false;
    // 队列按报文存，所以只接受整报文。上层全部传 sizeof(sync_data)，
    // 真出现半截报文说明调用方写错了，直接丢掉比默默发出去强。
    if (len == 0 || len % PKT_SIZE != 0) return false;
    size_t n = len / PKT_SIZE;

    // 队列满时等待（补历史 1500 笔会撞到这堵墙），最多等 400ms。
    // 这条路径只给 resync / 控制帧用：它们必须完整送达，慢一点没关系。
    // 实时书写走 sendLive()，那边是丢数据也不阻塞。
    unsigned long t0 = millis();
    while (txCount + n > TX_PKT_CAP) {
        flushTx();
        if (millis() - t0 > 400) return false;
        delay(1);
    }

    size_t tail = (txHead + txCount) % TX_PKT_CAP;
    for (size_t i = 0; i < n; i++) {
        memcpy(txBuf + tail * PKT_SIZE, pkt + i * PKT_SIZE, PKT_SIZE);
        tail = (tail + 1) % TX_PKT_CAP;
    }
    txCount += n;
    return true;
}

// 实时路径：只往队列里塞，塞不下就挤掉最旧的，绝不 delay。
//
// 触摸采样和发送在同一个 loop 里。以前写字也走 sendPacket，队列一满就在
// while 里 delay(1) 等最多 400ms —— 手指停在那里，笔画直接断掉，
// 看起来像"连上 App 之后写不动了"。丢几条旧笔画，比卡住手强。
bool BleTransport::sendLive(const uint8_t* pkt, size_t len) {
    if (!connected || pkt == nullptr) return false;
    if (len == 0 || len % PKT_SIZE != 0) return false;
    size_t n = len / PKT_SIZE;

    if (n > TX_PKT_CAP) {                    // 单次就超过整条队列：只留最后一段
        pkt += (n - TX_PKT_CAP) * PKT_SIZE;
        n = TX_PKT_CAP;
        txHead = 0; txCount = 0;
    }
    if (txCount + n > TX_PKT_CAP) {          // 挤掉最旧的
        size_t over = txCount + n - TX_PKT_CAP;
        txHead = (txHead + over) % TX_PKT_CAP;
        txCount -= over;
        statDrop += over;
    }

    size_t tail = (txHead + txCount) % TX_PKT_CAP;
    for (size_t i = 0; i < n; i++) {
        memcpy(txBuf + tail * PKT_SIZE, pkt + i * PKT_SIZE, PKT_SIZE);
        tail = (tail + 1) % TX_PKT_CAP;
    }
    txCount += n;
    return true;
}

void BleTransport::flushTx() {
    if (!connected || txChar == nullptr) return;
    unsigned long now = millis();
    if (now - lastTxMs < txInterval) return;

    // 组一帧：「一帧装几个报文」由 core/ 按 MTU 算，和 App 侧完全同一套规则。
    // MTU=23 时 per=1，帧长 3+36=39 字节，比一包能带的 20 字节还长 —— 下面按包切片。
    if (frameLen == 0) {
        if (txCount == 0) return;
        size_t per = kv_packets_per_frame(kv_payload_limit(mtuVal));
        size_t n = txCount < per ? txCount : per;
        if (kv_write_header(frameBuf, sizeof(frameBuf), n) == 0) return;

        // 先按队头复制，但**不出队**：notify 失败时数据还得留着下一轮再发。
        //
        // 原来这里是「出队 → notify → 不管返回值」。控制器缓冲满的时候 notify()
        // 返回 false，报文就此消失——本机画得越连续越容易撞满，于是出现
        // 「板子上画一片，对面什么都没收到；按一下清屏却能同步」这种怪现象。
        size_t idx = txHead;
        for (size_t i = 0; i < n; i++) {
            memcpy(frameBuf + FRAME_HDR + i * PKT_SIZE, txBuf + idx * PKT_SIZE, PKT_SIZE);
            idx = (idx + 1) % TX_PKT_CAP;
        }
        frameLen = FRAME_HDR + n * PKT_SIZE;
        frameSent = 0;
        framePkts = n;
        frameNext = idx;
    }

    // 一包最多带 ATT MTU - 3 字节。整帧一次性 notify 在 MTU=23 时超长，控制器直接丢，
    // onStatus 报失败，于是每轮都在重发同一帧 —— 症状就是「连上了、界面一动不动」。
    size_t air = (mtuVal > 3) ? (size_t)(mtuVal - 3) : 20;
    while (frameSent < frameLen) {
        size_t chunk = frameLen - frameSent;
        if (chunk > air) chunk = air;

        txChar->setValue(frameBuf + frameSent, chunk);
        lastNotifyOk = true;
        txChar->notify();     // 结果由 onStatus 同步回填

        if (!lastNotifyOk) {
            // 控制器缓冲满了（或对端还没订阅）：队列不动，下一轮从 frameSent 接着发。
            // 同时把节奏放慢一点，别一直顶着上限撞。
            statBusy++;
            if (txInterval < 80) txInterval += 4;
            lastTxMs = now;
            return;
        }
        frameSent += chunk;     // 这一片发出去了，下次从这儿继续
    }

    // 成功后每次减 4ms（不是 1ms）。连接刚建立那几秒对端还没订阅，
    // notify 必然连败，间隔会被推到 60~80ms；-1 的话要成功几十帧才回得来，
    // 空闲时 2 秒才发一帧心跳，等于两分钟都卡在慢速档。实测就是这个现象：
    // 68ms 一路降到 16ms 花了 130 秒。
    if (txInterval > TX_INTERVAL_MS + 4) txInterval -= 4;
    else txInterval = TX_INTERVAL_MS;

    statFrames++;
    txHead = frameNext;
    txCount -= framePkts;
    frameLen = 0;
    frameSent = 0;
    lastTxMs = now;
}

void BleTransport::poll() {
    parseRx();

    // 对端可能还没打开通知，连上那一刻发的 REQ_SYNC 会静默消失（真机实测踩过）。
    // 所以隔 400ms 补发一次，最多 8 次（约 3.2 秒），一旦对端写过数据就停。
    if (connected && !peerHeard && syncTries < 8) {
        if ((long)(millis() - nextSyncMs) >= 0) {
            connectEvent = true;
            syncTries++;
            nextSyncMs = millis() + 400;
        }
    }
    if (needAdv && !connected) {
        needAdv = false;
        delay(300);                 // 断开后稍等再广播，避免立刻重连抖动
        BLEDevice::startAdvertising();
    }
    flushTx();
}

// 每 2 秒一行，数值都是这 2 秒的增量（打完清零）。
//   q      队列里还排着多少条（容量 455）。贴着上限说明写得比发得快
//   int    当前发送间隔 ms。往上爬说明控制器一直在拒
//   drop   队列满被挤掉、真的丢了的报文条数
//   busy   notify 被拒次数
//   frames 成功发出去的帧数，一帧最多 6 个报文（MTU 247）
void BleTransport::printStats() {
    Serial.printf("[TX] q=%u/%u int=%lums drop=%u busy=%u frames=%u mtu=%u\n",
                  (unsigned)txCount, (unsigned)TX_PKT_CAP,
                  (unsigned long)txInterval,
                  (unsigned)statDrop, (unsigned)statBusy,
                  (unsigned)statFrames, (unsigned)mtuVal);
    statDrop = 0; statBusy = 0; statFrames = 0;
}
