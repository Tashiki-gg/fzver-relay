#include <Arduino.h>
#include <SPI.h>
#include <TFT_eSPI.h>
#include <XPT2046_Touchscreen.h>
#include <Preferences.h>
#include <freertos/FreeRTOS.h>
#include <freertos/queue.h>
#include <FS.h>
#include <SD.h>
#include <time.h>
#include "ble_transport.h"

TFT_eSPI tft = TFT_eSPI();
SPIClass touchSPI(VSPI);
XPT2046_Touchscreen ts(ETOUCH_CS, TOUCH_IRQ);
Preferences prefs;

// --- SD 卡独立 SPI ---
SPIClass sdSPI(HSPI);
const int SD_CS_PIN = 5;
const int SD_SCK_PIN = 18;
const int SD_MISO_PIN = 19;
const int SD_MOSI_PIN = 23;

// --- RGB LED ---
const int PIN_RED = 22;
const int PIN_GREEN = 17;
const int PIN_BLUE = 16;
#define LED_ON  LOW
#define LED_OFF HIGH

// --- 通信指令集 ---
// 定义在 core/include/kingver_core.h（和 Android App 编译的是同一份代码），
// 这里只留短名字，省得全文改成 KV_ 前缀。
#define CMD_DRAW        KV_CMD_DRAW
#define CMD_CLEAR       KV_CMD_CLEAR
#define CMD_HEARTBEAT   KV_CMD_HEARTBEAT
#define CMD_REQ_SYNC    KV_CMD_REQ_SYNC
#define CMD_SYNC_DATA   KV_CMD_SYNC_DATA
#define CMD_SYNC_CLEAR  KV_CMD_SYNC_CLEAR

typedef struct sync_data {
    uint8_t cmd;           
    char sender[16];       
    int16_t x0, y0;        
    int16_t x1, y1;        
    uint16_t color;        
    uint8_t t;             
    uint8_t mac[6]; 
} sync_data;

// 这份结构体的内存布局就是线上格式，Rust 侧按同样的 offset 读写（core/src/packet.rs）。
// 改这里会让编译直接失败，而不是让设备连上了却解析错位。
static_assert(sizeof(sync_data) == KV_PKT_SIZE, "sync_data 必须是 36 字节，协议不接受变长报文");
static_assert(offsetof(sync_data, sender) == 1, "sender 偏移变了，同步更新 core/src/packet.rs");
static_assert(offsetof(sync_data, x0) == 18, "x0 偏移变了，同步更新 core/src/packet.rs");
static_assert(offsetof(sync_data, x1) == 22, "x1 偏移变了，同步更新 core/src/packet.rs");
static_assert(offsetof(sync_data, color) == 26, "color 偏移变了，同步更新 core/src/packet.rs");
static_assert(offsetof(sync_data, t) == 28, "t 偏移变了，同步更新 core/src/packet.rs");
static_assert(offsetof(sync_data, mac) == 29, "mac 偏移变了，同步更新 core/src/packet.rs");

sync_data outData;
QueueHandle_t dataQueue;

// --- 传输层：蓝牙（原 ESP-NOW 已彻底移除）---
BleTransport transport;
void OnPacket(const uint8_t* pkt, size_t len);

// --- 状态、时间与休眠变量 ---
unsigned long lastFlashTime = 0;
unsigned long lastRecvTime = 0; 
unsigned long lastHeartbeat = 0;
bool flashState = false;
bool sdReady = false; 

unsigned long lastTouchTime = 0;    // 记录最后一次触控时间
unsigned long sleepTimeout = 0;     // 熄屏时间 (毫秒)，0为常亮
bool isScreenOff = false;           // 屏幕当前是否已熄灭

// --- 历史记录缓存 (1500 步，完美平衡内存与画作长度) ---
#define MAX_HISTORY 1500
sync_data history[MAX_HISTORY];
int historyCount = 0;
bool shouldSendSync = false;
unsigned long syncDelayTime = 0;
// 补历史的分片进度：一次只推 24 条，队列快满就停，下一轮接着来
int syncCursor = 0;
bool syncing = false;

// --- 在线用户追踪 ---
#define MAX_PEERS 20
struct PeerNode {
    char name[16];
    uint8_t mac[6]; 
    unsigned long lastSeen;
};
PeerNode peers[MAX_PEERS];
int lastOnlineCount = -1;

// --- 状态栏 BLE 徽标缓存 ---
// -2 = 还没画过（强制重绘）；0 = 未连接；1 = 已连接
int lastBleShown = -2;
uint16_t lastBleMtuShown = 0;

// --- UI 状态 ---
bool isNaming = false;
bool isViewingOnline = false; 
bool isViewingGallery = false; 
bool isSettings = false;
// 板上那颗 RGB 指示灯。默认关：三个 LED 加起来十几毫安，比屏幕待机还费，
// 而且夜里放在床头一直变色很烦。设置页里可以打开。
bool ledEnabled = false;
char customName[16] = "";
int nameLen = 0;

#define MAX_BMP_FILES 50
String bmpFiles[MAX_BMP_FILES];
int bmpCount = 0;
int currentBmpIndex = 0;

const char keys[5][8] = {
  {'1','2','3','4','5','6','7','8'},
  {'9','0','A','B','C','D','E','F'},
  {'G','H','I','J','K','L','M','N'},
  {'O','P','Q','R','S','T','U','V'},
  {'W','X','Y','Z','-',' ','<','*'} 
};

// --- 画板状态 ---
uint16_t currentColor = TFT_WHITE;
int currentThickness = 2;
int lastX = -1; int lastY = -1;
bool wasTouched = false;
int jumpRun = 0;   // 连续「大跳变」帧数：区分真快写和抬手甩尾
bool zoneLatch = false;  // 顶部按钮本次按下是否已触发，防止按住连跳

void drawMainUI();
void showBmp(int index);

// ----------------------------------------------------
// 工具函数
// ----------------------------------------------------
void setRGB(bool r, bool g, bool b) {
    if (!ledEnabled) { r = false; g = false; b = false; }   // 开关一处生效，不用每个调用点都判断
    digitalWrite(PIN_RED, r ? LED_ON : LED_OFF);
    digitalWrite(PIN_GREEN, g ? LED_ON : LED_OFF);
    digitalWrite(PIN_BLUE, b ? LED_ON : LED_OFF);
}

uint16_t wheel(byte WheelPos) {
    WheelPos = 255 - WheelPos;
    if (WheelPos < 85) return tft.color565(255 - WheelPos * 3, 0, WheelPos * 3);
    if (WheelPos < 170) { WheelPos -= 85; return tft.color565(0, WheelPos * 3, 255 - WheelPos * 3); }
    WheelPos -= 170; return tft.color565(WheelPos * 3, 255 - WheelPos * 3, 0);
}

void drawThicknessSlider() {
    tft.fillRect(80, 210, 60, 30, TFT_DARKGREY); tft.drawRect(80, 210, 60, 30, TFT_WHITE);
    tft.fillTriangle(85, 230, 135, 230, 135, 215, TFT_WHITE);
    int curX = map(currentThickness, 2, 12, 85, 135);
    tft.fillCircle(curX, 222, 4, TFT_RED);
}

// ----------------------------------------------------
// 虚拟内存无损纯净截屏
// ----------------------------------------------------
void captureScreen() {
    if (!sdReady) {
        setRGB(true, false, false);
        tft.fillRect(80, 0, 35, 20, TFT_RED);
        tft.setTextColor(TFT_WHITE); tft.setTextDatum(MC_DATUM); tft.drawString("ERR", 97, 10);
        delay(1000); setRGB(false, false, false); drawMainUI(); return;
    }
    struct tm timeinfo; char filename[32];
    if (getLocalTime(&timeinfo, 10)) strftime(filename, sizeof(filename), "/%Y%m%d_%H%M%S.bmp", &timeinfo);
    else sprintf(filename, "/IMG_%lu.bmp", millis() / 1000);

    File f = SD.open(filename, FILE_WRITE);
    if (!f) return;

    tft.fillRect(80, 0, 35, 20, TFT_WHITE); tft.setTextColor(TFT_BLACK); tft.drawString("...", 97, 10);
    setRGB(true, true, true); 

    uint32_t w = 320; uint32_t h = 190;
    uint32_t fileSize = 54 + (w * h * 3);
    uint8_t header[54] = {
        'B', 'M', (uint8_t)(fileSize), (uint8_t)(fileSize >> 8), (uint8_t)(fileSize >> 16), (uint8_t)(fileSize >> 24),
        0, 0, 0, 0, 54, 0, 0, 0, 40, 0, 0, 0, (uint8_t)(w), (uint8_t)(w >> 8), 0, 0,
        (uint8_t)(h), (uint8_t)(h >> 8), 0, 0, 1, 0, 24, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0
    };
    f.write(header, 54);

    int chunkHeight = 10; int chunks = h / chunkHeight; 
    TFT_eSprite spr = TFT_eSprite(&tft); spr.setColorDepth(16); spr.createSprite(w, chunkHeight);
    uint8_t rgb[3];

    for (int chunk = chunks - 1; chunk >= 0; chunk--) {
        int canvasYStart = 20 + chunk * chunkHeight; 
        spr.fillSprite(TFT_BLACK);

        for (int i = 0; i < historyCount; i++) {
            int x0 = history[i].x0; int y0 = history[i].y0 - canvasYStart;
            int x1 = history[i].x1; int y1 = history[i].y1 - canvasYStart;
            int t = history[i].t; uint16_t c = history[i].color;
            int dx = abs(x1 - x0); int dy = abs(y1 - y0); int dist = max(dx, dy);
            
            if (dist == 0) spr.fillCircle(x0, y0, t, c);
            else {
                int stepSize = max(1, t / 2); int steps = dist / stepSize;
                if (steps == 0) steps = 1;
                for (int s = 0; s <= steps; s++) spr.fillCircle(x0 + (x1 - x0) * s / steps, y0 + (y1 - y0) * s / steps, t, c);
            }
        }
        for (int sy = chunkHeight - 1; sy >= 0; sy--) {
            for (int sx = 0; sx < w; sx++) {
                uint16_t color = spr.readPixel(sx, sy);
                rgb[0] = (color & 0x001F) << 3; rgb[1] = (color & 0x07E0) >> 3; rgb[2] = (color & 0xF800) >> 8;
                f.write(rgb, 3);
            }
        }
    }
    spr.deleteSprite(); f.close();
    setRGB(false, false, false); drawMainUI(); 
}

// ----------------------------------------------------
// 相册逻辑
// ----------------------------------------------------
void loadBmpList() {
    bmpCount = 0; File root = SD.open("/"); if (!root) return;
    File file = root.openNextFile();
    while (file && bmpCount < MAX_BMP_FILES) {
        String name = file.name();
        if (!file.isDirectory() && name.endsWith(".bmp")) {
            if (!name.startsWith("/")) name = "/" + name;
            bmpFiles[bmpCount++] = name;
        }
        file = root.openNextFile();
    }
}

void showBmp(int index) {
    tft.fillScreen(TFT_BLACK);
    if (bmpCount == 0) {
        tft.setTextColor(TFT_WHITE); tft.setTextSize(2); tft.setTextDatum(MC_DATUM);
        tft.drawString("NO IMAGES ON SD", 160, 120);
    } else {
        File f = SD.open(bmpFiles[index], FILE_READ);
        if (f) {
            f.seek(18); uint32_t bmpW = 0, bmpH = 0; f.read((uint8_t*)&bmpW, 4); f.read((uint8_t*)&bmpH, 4); f.seek(54); 
            uint16_t *lineBuffer = new uint16_t[bmpW]; uint8_t *rgbBuffer = new uint8_t[bmpW * 3];
            int startY = 30; if (bmpH < 240) startY = (240 - bmpH) / 2;

            for (int y = bmpH - 1; y >= 0; y--) {
                f.read(rgbBuffer, bmpW * 3);
                for (int x = 0; x < bmpW; x++) lineBuffer[x] = tft.color565(rgbBuffer[x*3+2], rgbBuffer[x*3+1], rgbBuffer[x*3]);
                tft.pushImage(0, startY + y, bmpW, 1, lineBuffer);
            }
            delete[] lineBuffer; delete[] rgbBuffer; f.close();
            
            tft.fillRect(0, 185, 320, 15, TFT_DARKGREY);
            tft.setTextColor(TFT_YELLOW); tft.setTextSize(1); tft.setTextDatum(MC_DATUM);
            tft.drawString(String(index + 1) + " / " + String(bmpCount) + " : " + bmpFiles[index], 160, 192);
        }
    }
    
    tft.fillRect(0, 0, 320, 30, TFT_BLACK);
    tft.fillRect(260, 0, 60, 30, TFT_RED); tft.drawRect(260, 0, 60, 30, TFT_WHITE);
    tft.setTextColor(TFT_WHITE); tft.setTextSize(1); tft.setTextDatum(MC_DATUM); tft.drawString("DEL", 290, 15);

    tft.fillRect(0, 200, 100, 40, TFT_DARKGREY); tft.drawRect(0, 200, 100, 40, TFT_WHITE);
    tft.setTextColor(TFT_WHITE); tft.setTextSize(2); tft.setTextDatum(MC_DATUM); tft.drawString("< PREV", 50, 220);
    tft.fillRect(100, 200, 120, 40, TFT_RED); tft.drawRect(100, 200, 120, 40, TFT_WHITE); tft.drawString("CLOSE", 160, 220);
    tft.fillRect(220, 200, 100, 40, TFT_DARKGREY); tft.drawRect(220, 200, 100, 40, TFT_WHITE); tft.drawString("NEXT >", 270, 220);
}

// ----------------------------------------------------
// 网络支撑逻辑
// ----------------------------------------------------
void updatePeer(const char* name, const uint8_t* mac) {
    unsigned long now = millis();
    for(int i=0; i<MAX_PEERS; i++) {
        if (strcmp(peers[i].name, name) == 0) { peers[i].lastSeen = now; memcpy(peers[i].mac, mac, 6); return; }
    }
    int oldestIdx = 0;
    for(int i=0; i<MAX_PEERS; i++) {
        if (peers[i].name[0] == '\0') {
            strcpy(peers[i].name, name); memcpy(peers[i].mac, mac, 6); peers[i].lastSeen = now; return;
        }
        if (peers[i].lastSeen < peers[oldestIdx].lastSeen) oldestIdx = i;
    }
    strcpy(peers[oldestIdx].name, name); memcpy(peers[oldestIdx].mac, mac, 6); peers[oldestIdx].lastSeen = now;
}

int getOnlineCount() {
    int count = 0; unsigned long now = millis();
    for(int i=0; i<MAX_PEERS; i++) { if (peers[i].name[0] != '\0' && (now - peers[i].lastSeen < 8000)) count++; }
    return count;
}

void addToHistory(sync_data& data) {
    if (historyCount < MAX_HISTORY) history[historyCount++] = data;
    else { memmove(&history[0], &history[1], sizeof(sync_data) * (MAX_HISTORY - 1)); history[MAX_HISTORY - 1] = data; }
}

// ----------------------------------------------------
// 实时笔迹发送：本地逐帧画，发出去的点做合并
// ----------------------------------------------------
// 一条报文 36 字节。写字时每帧（约 10ms）发一条，就是 100 条/秒 ≈ 3.6KB/s，
// 而 BLE 在 MTU 247、连接间隔 30ms 左右时实打实只能扛 1~1.5KB/s。
// 发不完的全堆在发送队列里，越写越滞后，最后整条队列都是陈旧笔画。
// 这里按 32ms 合并一次：本机手感一点不变，对端收到的是「从上次落点到当前点」
// 的一条直线——320 宽的屏、正常手速，32ms 也就 15~20px，看不出折线。
static const unsigned long TX_MERGE_MS = 20;
static unsigned long lastEmitMs = 0;
static int emitX = -1, emitY = -1;      // 上一条真正发出去的终点

void emitStroke(int x0, int y0, int x1, int y1, uint16_t c, uint8_t th) {
    sync_data p;
    memset(&p, 0, sizeof(p));
    p.cmd = CMD_DRAW;
    p.x0 = x0; p.y0 = y0; p.x1 = x1; p.y1 = y1;
    p.color = c; p.t = th;
    memcpy(p.sender, outData.sender, sizeof(p.sender));

    if (emitX < 0) {
        // 起笔：这一条必须立刻发，否则「点一下就抬」什么都留不下
        transport.sendLive((uint8_t*)&p, sizeof(p));
        emitX = x1; emitY = y1; lastEmitMs = millis();
        return;
    }
    if (millis() - lastEmitMs < TX_MERGE_MS) return;   // 攒着，等下一次

    p.x0 = emitX; p.y0 = emitY;
    transport.sendLive((uint8_t*)&p, sizeof(p));
    emitX = x1; emitY = y1; lastEmitMs = millis();
}

// 抬手 / 换笔 / 清屏：把攒着的那一小截补出去，否则笔画尾巴会缺一段
void flushStroke(int x1, int y1, uint16_t c, uint8_t th) {
    if (emitX < 0) return;
    if (emitX != x1 || emitY != y1) {
        sync_data p;
        memset(&p, 0, sizeof(p));
        p.cmd = CMD_DRAW;
        p.x0 = emitX; p.y0 = emitY; p.x1 = x1; p.y1 = y1;
        p.color = c; p.t = th;
        memcpy(p.sender, outData.sender, sizeof(p.sender));
        transport.sendLive((uint8_t*)&p, sizeof(p));
    }
    emitX = -1;
}

// 修复连线渲染
void drawSmoothLine(int x0, int y0, int x1, int y1, int t, uint16_t c) {
    int dx = abs(x1 - x0); int dy = abs(y1 - y0); int dist = max(dx, dy);
    if (dist == 0) { tft.fillCircle(x0, y0, t, c); return; }
    int stepSize = max(1, t / 2); int steps = dist / stepSize;
    if (steps == 0) steps = 1;
    for (int i = 0; i <= steps; i++) {
        int cx = x0 + (x1 - x0) * i / steps; int cy = y0 + (y1 - y0) * i / steps;
        tft.fillCircle(cx, cy, t, c);
    }
}

// ----------------------------------------------------
// UI 组件
// ----------------------------------------------------
void drawKeyboard() {
    tft.fillScreen(TFT_BLACK);
    tft.fillRect(0, 0, 320, 40, TFT_DARKGREY);
    tft.setTextColor(TFT_YELLOW); tft.setTextSize(2); tft.setTextDatum(MC_DATUM);
    if (nameLen == 0) tft.drawString("ENTER YOUR NAME", 160, 20); else tft.drawString(customName, 160, 20);
    tft.setTextColor(TFT_WHITE);
    for (int r = 0; r < 5; r++) {
        for (int c = 0; c < 8; c++) {
            int kx = c * 40 + 2; int ky = 40 + r * 32; char k = keys[r][c];
            if (k != '*') {
                tft.drawRect(kx, ky, 36, 28, TFT_WHITE); char str[3] = {k, '\0'};
                if (k == '<') strcpy(str, "<-"); if (k == ' ') strcpy(str, "_");
                tft.drawString(str, kx + 18, ky + 14);
            }
        }
    }
    tft.fillRect(0, 200, 320, 40, TFT_GREEN); tft.drawRect(0, 200, 320, 40, TFT_WHITE);
    tft.setTextColor(TFT_BLACK); tft.drawString("JOIN CLASS", 160, 220);
}

void drawOnlineList() {
    tft.fillScreen(TFT_BLACK); tft.fillRect(0, 0, 320, 30, TFT_DARKGREY);
    tft.setTextColor(TFT_YELLOW); tft.setTextSize(2); tft.setTextDatum(MC_DATUM);
    tft.drawString("Class Roster (Online)", 160, 15);
    tft.setTextSize(1); tft.setTextDatum(ML_DATUM);
    int yPos = 40; unsigned long now = millis();
    for(int i=0; i<MAX_PEERS; i++) {
        if (peers[i].name[0] != '\0' && (now - peers[i].lastSeen < 8000)) {
            String displayStr = String(peers[i].name) + "   |   BLE";
            tft.setTextColor(TFT_GREEN); tft.drawString(displayStr, 20, yPos); yPos += 15;
            if (yPos > 190) break; 
        }
    }
    tft.fillRect(0, 200, 320, 40, TFT_RED); tft.drawRect(0, 200, 320, 40, TFT_WHITE);
    tft.setTextColor(TFT_WHITE); tft.setTextSize(2); tft.setTextDatum(MC_DATUM); tft.drawString("CLOSE & RETURN", 160, 220);
}

void drawMainUI() {
    tft.fillScreen(TFT_BLACK);
    
    // --- 顶栏：四个入口，状态全部收进设置页 ---
    // 原来这一条上挤着 Me / SNP / GAL / SLP / BT 徽章 / On 人数，320 宽的屏
    // 摆得密密麻麻，写字时手一蹭就点到。现在只留入口，状态进设置。
    tft.fillRect(0, 0, 320, 20, TFT_DARKGREY);
    tft.setTextSize(1); tft.setTextDatum(MC_DATUM);

    tft.fillRect(0, 0, 58, 20, TFT_PURPLE); tft.drawRect(0, 0, 58, 20, TFT_WHITE);
    tft.setTextColor(TFT_WHITE); tft.drawString("SET", 29, 10);

    tft.fillRect(62, 0, 38, 20, TFT_ORANGE); tft.drawRect(62, 0, 38, 20, TFT_WHITE);
    tft.setTextColor(TFT_BLACK); tft.drawString("SNP", 81, 10);

    tft.fillRect(104, 0, 38, 20, TFT_CYAN); tft.drawRect(104, 0, 38, 20, TFT_WHITE);
    tft.setTextColor(TFT_BLACK); tft.drawString("GAL", 123, 10);

    tft.fillRect(146, 0, 38, 20, TFT_DARKGREEN); tft.drawRect(146, 0, 38, 20, TFT_WHITE);
    tft.setTextColor(TFT_WHITE); tft.drawString("USR", 165, 10);

    tft.setTextDatum(ML_DATUM); tft.setTextColor(TFT_LIGHTGREY);
    tft.drawString(String("Me:") + outData.sender, 192, 10);

    // 底部工具栏
    // 上面画 "Me:名字" 时把 datum 改成了 ML_DATUM（左对齐），这里必须掰回来。
    // 底部几处 drawString 的坐标是**框心**，左对齐画出来整段文字会从框心往右排，
    // 于是 CLR 压到右边框、ERA 直接溢出到框外 —— 就是「下面的字没对上」。
    tft.setTextDatum(MC_DATUM);
    tft.fillRect(0, 210, 35, 30, TFT_RED); tft.drawRect(0, 210, 35, 30, TFT_WHITE);
    tft.setTextColor(TFT_WHITE); tft.drawString("CLR", 17, 225);

    tft.fillRect(40, 210, 35, 30, TFT_DARKGREY); tft.drawRect(40, 210, 35, 30, TFT_WHITE);
    tft.drawString("ERA", 57, 225);

    drawThicknessSlider();

    for (int i = 0; i < 175; i++) { uint16_t c = wheel((i * 255) / 174); tft.drawFastVLine(145 + i, 210, 30, c); }
    tft.drawRect(144, 209, 177, 32, TFT_WHITE); 

    for(int i = 0; i < historyCount; i++) drawSmoothLine(history[i].x0, history[i].y0, history[i].x1, history[i].y1, history[i].t, history[i].color);
}

// ----------------------------------------------------
// 设置页：顶栏原来那些状态（名字 / 蓝牙 / 在线人数 / 息屏 / 指示灯）都收在这里
// ----------------------------------------------------
// 五行的 y 起点，行高 38
static const int SET_ROW_Y[5] = {34, 72, 110, 148, 186};

void drawSettings() {
    tft.fillScreen(TFT_BLACK);
    tft.fillRect(0, 0, 320, 30, TFT_PURPLE);
    tft.setTextSize(2); tft.setTextColor(TFT_WHITE); tft.setTextDatum(ML_DATUM);
    tft.drawString("SET", 12, 15);

    tft.fillRect(250, 4, 62, 22, TFT_RED); tft.drawRect(250, 4, 62, 22, TFT_WHITE);
    // 字号 2 时 "CLOSE" 约 60px 宽，塞进 62px 的框几乎贴到框线，看着像溢出来。
    tft.setTextSize(1); tft.setTextDatum(MC_DATUM); tft.drawString("CLOSE", 281, 15);

    String values[5];
    values[0] = ledEnabled ? "ON" : "OFF";
    if (sleepTimeout == 0)            values[1] = "NEVER";
    else if (sleepTimeout == 30000)   values[1] = "30s";
    else if (sleepTimeout == 60000)   values[1] = "1m";
    else                              values[1] = "5m";
    values[2] = outData.sender;
    values[3] = transport.isConnected() ? (String("BT ") + transport.mtu()) : "--";
    values[4] = String(getOnlineCount()) + " ppl";

    const char* labels[5] = {"LED", "SLEEP", "NAME", "BLE", "ROOM"};
    for (int i = 0; i < 5; i++) {
        if (i % 2 == 0) tft.fillRect(0, SET_ROW_Y[i], 320, 38, tft.color565(16, 22, 30));
        tft.setTextDatum(ML_DATUM);
        tft.setTextSize(1); tft.setTextColor(TFT_DARKGREY);
        tft.drawString(labels[i], 12, SET_ROW_Y[i] + 10);
        tft.setTextSize(2); tft.setTextColor(TFT_YELLOW);
        tft.drawString(values[i], 12, SET_ROW_Y[i] + 26);
        tft.drawFastHLine(0, SET_ROW_Y[i] + 37, 320, TFT_DARKGREY);
    }

    tft.setTextSize(1); tft.setTextColor(TFT_DARKGREY); tft.setTextDatum(MC_DATUM);
    tft.drawString("tap a row to change", 160, 232);
}

// 由传输层的 poll() 在主任务里回调，所以用 xQueueSend（不是 FromISR 版本）
void OnPacket(const uint8_t* pkt, size_t len) {
    if (len < sizeof(sync_data)) return;
    sync_data packet;
    memcpy(&packet, pkt, sizeof(packet));
    xQueueSend(dataQueue, &packet, 0);
}

void setup() {
    Serial.begin(115200);

    pinMode(PIN_RED, OUTPUT); pinMode(PIN_GREEN, OUTPUT); pinMode(PIN_BLUE, OUTPUT);
    // 共阳接法：LED_ON 是 LOW，所以 pinMode 之后默认电平就是「全亮」。
    // 先主动灭掉，否则开机那一下三色一起亮，晚上相当刺眼。
    digitalWrite(PIN_RED, LED_OFF);
    digitalWrite(PIN_GREEN, LED_OFF);
    digitalWrite(PIN_BLUE, LED_OFF);
    pinMode(21, OUTPUT); digitalWrite(21, HIGH); // 初始化背光
    tft.init(); tft.setRotation(1); tft.invertDisplay(false);

    touchSPI.begin(TOUCH_CLK, TOUCH_MISO, TOUCH_MOSI, ETOUCH_CS);
    ts.begin(touchSPI); ts.setRotation(1);

    sdSPI.begin(SD_SCK_PIN, SD_MISO_PIN, SD_MOSI_PIN, SD_CS_PIN);
    if (SD.begin(SD_CS_PIN, sdSPI, 20000000)) { sdReady = true; } 
    else { sdReady = false; }

    dataQueue = xQueueCreate(100, sizeof(sync_data));
    for(int i=0; i<MAX_PEERS; i++) peers[i].name[0] = '\0';

    // --- 蓝牙：设备作为 peripheral，手机作为 central 连接进来 ---
    transport.setPacketHandler(OnPacket);
    // ESP.getEfuseMac() 是小端：byte0 是 MAC 第一字节。
    // 原实现取 byte0/byte1，那是 Espressif 的 OUI 段（同批次板子全是 20:50），
    // 导致所有板子都叫 KingVer-2050、互相分不清。改取 byte4/byte5（芯片唯一段）。
    uint64_t chipMac = ESP.getEfuseMac();
    char devName[24];
    snprintf(devName, sizeof(devName), "KingVer-%02X%02X",
             (uint8_t)((chipMac >> 32) & 0xFF), (uint8_t)((chipMac >> 40) & 0xFF));
    transport.begin(devName);
    Serial.printf("[BLE] advertising as %s\n", devName);

    prefs.begin("chat_app", false);
    sleepTimeout = prefs.getUInt("sleep", 0); // 读取熄屏时间，默认常亮
    // 指示灯默认关：三个 LED 加起来十几毫安，比屏幕待机还费；夜里变色也吵。
    // 设置页第一行可以打开，选择存在 prefs 里，重刷固件也不会丢。
    ledEnabled = prefs.getBool("led", false);
    setRGB(false, false, false);

    String savedName = prefs.getString("username", "");
    if (savedName.length() > 0) {
        strcpy(outData.sender, savedName.c_str()); strcpy(customName, savedName.c_str());
        nameLen = strlen(customName); isNaming = false; drawMainUI();
        outData.cmd = CMD_REQ_SYNC; transport.sendPacket((uint8_t*)&outData, sizeof(outData));
    } else {
        isNaming = true; drawKeyboard();
    }
    
    lastTouchTime = millis();
}

void loop() {
    // 0. 传输层轮询：解析收包、分帧发送、断线后重开广播
    transport.poll();

    // 手机连上后主动向房间索取画面（等价于原来上电时的 REQ_SYNC）
    if (transport.popConnectEvent()) {
        outData.cmd = CMD_REQ_SYNC;
        transport.sendPacket((uint8_t*)&outData, sizeof(outData));
    }

    // 1. 网络数据处理
    sync_data packet;
    // 每轮最多处理 20 条：补历史时对面积压上千条，一次全画完会把循环按死几秒，
    // 触摸跟着没反应。剩下留在队列里（容量 100），下一轮接着画。
    int rxBudget = 20;
    while (rxBudget-- > 0 && xQueueReceive(dataQueue, &packet, 0) == pdTRUE) {
        if (packet.cmd != CMD_REQ_SYNC) updatePeer(packet.sender, packet.mac); 

        if (packet.cmd == CMD_DRAW || packet.cmd == CMD_SYNC_DATA) {
            addToHistory(packet); 
            if (!isNaming && !isViewingOnline && !isViewingGallery) drawSmoothLine(packet.x0, packet.y0, packet.x1, packet.y1, packet.t, packet.color);
            if (packet.cmd == CMD_DRAW) {
                lastRecvTime = millis();
                
                // 收到他人画画信息，智能亮屏唤醒
                if (isScreenOff) {
                    digitalWrite(21, HIGH);
                    isScreenOff = false;
                    lastTouchTime = millis();
                }

                if (!isNaming && !isViewingOnline && !isViewingGallery) {
                    tft.fillRect(200, 0, 65, 20, TFT_DARKGREY);
                    tft.setTextColor(TFT_YELLOW); tft.setTextSize(1); tft.setTextDatum(ML_DATUM);
                    tft.drawString(String("By:") + packet.sender, 202, 10);
                }
            }
            if (packet.cmd == CMD_SYNC_DATA || packet.cmd == CMD_SYNC_CLEAR) { shouldSendSync = false; syncing = false; }
        } 
        else if (packet.cmd == CMD_CLEAR || packet.cmd == CMD_SYNC_CLEAR) {
            historyCount = 0; 
            emitX = -1;   // 别人清屏了，合并器的锚点也作废
            if (!isNaming && !isViewingOnline && !isViewingGallery) tft.fillRect(0, 20, 320, 190, TFT_BLACK);
            if (packet.cmd == CMD_SYNC_CLEAR) { shouldSendSync = false; syncing = false; }
        } 
        else if (packet.cmd == CMD_REQ_SYNC) {
            if (historyCount > 0 && !isNaming) { shouldSendSync = true; syncDelayTime = millis() + random(100, 600); }
        }
    }

    // 2. 发送历史缓存：分片推进，别一口气把队列塞满
    //
    // 原来是一个 for 循环 1500 条同步发完，sendPacket 满了就在里面 delay。
    // 连上 App 的那一刻正是要补历史的时候，于是主循环被按住几百毫秒到几秒，
    // 触摸完全没有响应——"连上 app 之后不太行"有一半是这个。
    // 现在每轮最多 24 条，队列接近满就停，剩下的下一轮接着来。
    if (shouldSendSync && millis() > syncDelayTime) {
        shouldSendSync = false;
        syncCursor = 0;
        syncing = true;
        sync_data clrData;
        memset(&clrData, 0, sizeof(clrData));
        clrData.cmd = CMD_SYNC_CLEAR;
        transport.sendPacket((uint8_t*)&clrData, sizeof(clrData));
    }
    if (syncing) {
        int budget = 24;
        size_t cap = TX_PKT_CAP - 40;          // 给实时笔画留余量
        while (budget-- > 0 && syncCursor < historyCount && transport.queued() < cap) {
            sync_data p = history[syncCursor];
            p.cmd = CMD_SYNC_DATA;
            transport.sendPacket((uint8_t*)&p, sizeof(p));
            syncCursor++;
        }
        if (syncCursor >= historyCount) syncing = false;
    }

    // 3. 心跳、在线监测与灯光控制
    if (millis() - lastHeartbeat >= 2500 && nameLen > 0) {
        lastHeartbeat = millis(); outData.cmd = CMD_HEARTBEAT;
        transport.sendPacket((uint8_t*)&outData, sizeof(outData));
    }

    // 发送压力观测：连上之后每 2 秒一行，用来判断合并间隔是不是还能再压
    static unsigned long lastStatMs = 0;
    if (millis() - lastStatMs >= 2000) {
        lastStatMs = millis();
        if (transport.isConnected()) transport.printStats();
    }

    // 顶栏不再显示在线人数和蓝牙徽章（都挪进设置页了），这里不再每帧刷那一角

    if (millis() - lastRecvTime < 1000) {
        if (millis() - lastFlashTime >= 150) {
            lastFlashTime = millis(); flashState = !flashState; setRGB(flashState, !flashState, false);
        }
    } else {
        int phase = (millis() / 2000) % 3; setRGB(phase == 0, phase == 1, phase == 2);
    }

    // 4. 触控中心与息屏唤醒逻辑
    if (ts.touched()) {
        lastTouchTime = millis(); // 更新最后触摸时间
        
        // --- 屏幕唤醒拦截 ---
        if (isScreenOff) {
            digitalWrite(21, HIGH); // 点亮背光
            isScreenOff = false;
            wasTouched = false;     // 点亮这一下别算成落笔
            delay(300); // 延时防抖，避免点亮屏幕的瞬间画出一个点
            return; 
        }

        TS_Point p = ts.getPoint();

        // 校准只在 300..3800 之间成立，超出去的全是线性外推的假值。
        // 电阻屏边缘按压、抬手那一下都会掉到这个区段。
        // 这里必须按校准区间卡死：只要放过 250 这种值，map 出来就是负数，
        // 被 constrain 成 0 之后正好落进 y<20（顶栏），照样误触。
        if (p.x < 300 || p.x > 3800 || p.y < 300 || p.y > 3800) {
            wasTouched = false;     // 断笔，别把这条尾巴连到上一个点
            jumpRun = 0;
            return;
        }

        int x = map(p.x, 300, 3800, 0, 320); int y = map(p.y, 300, 3800, 0, 240);
        x = constrain(x, 0, 319); y = constrain(y, 0, 239);
        
        // --- 设置页 ---
        // 顶栏原来挤着 Me / SNP / GAL / SLP / BT 徽章 / On 人数，全挪到这里。
        if (isSettings) {
            if (y < 30 && x >= 250) {                       // CLOSE
                isSettings = false; drawMainUI(); delay(250); return;
            }
            if (y >= 34 && y < 224) {
                int row = (y - 34) / 38;
                if (row > 4) row = 4;
                switch (row) {
                    case 0:                                  // LED 指示灯
                        ledEnabled = !ledEnabled;
                        prefs.putBool("led", ledEnabled);
                        setRGB(false, false, false);         // 关掉时立刻灭，别等下一次闪烁
                        break;
                    case 1:                                  // 自动息屏
                        if (sleepTimeout == 0) sleepTimeout = 30000;
                        else if (sleepTimeout == 30000) sleepTimeout = 60000;
                        else if (sleepTimeout == 60000) sleepTimeout = 300000;
                        else sleepTimeout = 0;
                        prefs.putUInt("sleep", sleepTimeout);
                        break;
                    case 2:                                  // 用户名：转去键盘
                        isSettings = false; isNaming = true; drawKeyboard();
                        delay(250); return;
                    case 3:                                  // 蓝牙：只显示
                        break;
                    case 4:                                  // 房间在线：看名单
                        isSettings = false; isViewingOnline = true; drawOnlineList();
                        delay(250); return;
                }
                drawSettings();                              // 重画，新值立刻可见
                delay(250);                                  // 防连点
            }
            return;
        }

        // --- 键盘模式 ---
        if (isNaming) {
            if (y > 40 && y < 200) {
                int r = (y - 40) / 32; int c = x / 40;
                if (c < 8 && r < 5) {
                    char k = keys[r][c]; if (k == '*') return;
                    if (k == '<' && nameLen > 0) customName[--nameLen] = '\0';
                    else if (k == ' ' && nameLen < 14) { customName[nameLen++] = ' '; customName[nameLen] = '\0'; }
                    else if (k != '<' && k != ' ' && nameLen < 14) { customName[nameLen++] = k; customName[nameLen] = '\0'; }
                    tft.fillRect(0, 0, 320, 40, TFT_DARKGREY);
                    tft.setTextColor(TFT_YELLOW); tft.setTextDatum(MC_DATUM); tft.drawString(customName, 160, 20); delay(200);
                }
            } else if (y >= 200 && nameLen > 0) {
                strcpy(outData.sender, customName); prefs.putString("username", customName);
                isNaming = false; drawMainUI(); delay(300);
                outData.cmd = CMD_REQ_SYNC; transport.sendPacket((uint8_t*)&outData, sizeof(outData));
            }
            return;
        }

        // --- 名单模式 ---
        if (isViewingOnline) {
            if (y > 200) { isViewingOnline = false; drawMainUI(); delay(300); }
            return;
        }

        // --- 相册模式 ---
        if (isViewingGallery) {
            if (y < 40) {
                if (x > 250) { 
                    if(bmpCount > 0) {
                        SD.remove(bmpFiles[currentBmpIndex]); loadBmpList();
                        if(bmpCount > 0) { currentBmpIndex = 0; showBmp(currentBmpIndex); }
                        else { isViewingGallery = false; drawMainUI(); }
                    }
                    delay(300);
                }
            } else if (y > 200) {
                if (x < 100) { 
                    currentBmpIndex--; if (currentBmpIndex < 0) currentBmpIndex = bmpCount - 1;
                    if (bmpCount > 0) showBmp(currentBmpIndex); delay(300);
                } else if (x >= 100 && x <= 220) { 
                    isViewingGallery = false; drawMainUI(); delay(300);
                } else if (x > 220) { 
                    currentBmpIndex++; if (currentBmpIndex >= bmpCount) currentBmpIndex = 0;
                    if (bmpCount > 0) showBmp(currentBmpIndex); delay(300);
                }
            }
            return; 
        }

        // --- 主画板交互与动态空气墙 ---
        // 笔画中途划过顶部/底部工具栏时不算点按钮，只断笔。
        // 以前这里不区分「起笔」和「路过」，一笔从画区扫到顶栏就会触发截图，
        // 扫到底栏就改了颜色/粗细 —— 写字时最烦的就是这个。
        if (wasTouched && (y < 20 || y >= 210)) {
            wasTouched = false;
            jumpRun = 0;
            return;
        }

        if (y < 20) { // 顶部：SET / SNP / GAL / USR
            // 按住不放只算点一次，否则手指按久一点会连着触发。
            if (zoneLatch) return;
            zoneLatch = true;
            if (x < 58) { isSettings = true; drawSettings(); delay(300); }
            else if (x < 100) { captureScreen(); delay(500); }
            else if (x < 142) {
                if (sdReady) { loadBmpList(); isViewingGallery = true; showBmp(currentBmpIndex); delay(300); } 
                else { tft.fillRect(62, 0, 38, 20, TFT_RED); tft.setTextColor(TFT_WHITE); tft.setTextDatum(MC_DATUM); tft.drawString("ERR", 81, 10); delay(1000); drawMainUI(); }
            } 
            else if (x < 184) { isViewingOnline = true; drawOnlineList(); delay(300); }
            return;
        } 
        else if (y >= 210) { // 底部
            if (x < 35) { 
                tft.fillRect(0, 20, 320, 190, TFT_BLACK); historyCount = 0;
                emitX = -1;   // 画布清了，合并器的锚点也必须作废
                outData.cmd = CMD_CLEAR; transport.sendPacket((uint8_t*)&outData, sizeof(outData)); delay(200);
            } else if (x >= 40 && x < 75) { currentColor = TFT_BLACK; currentThickness = 12; 
            } else if (x >= 80 && x <= 140) {
                currentThickness = constrain(map(x, 80, 140, 2, 12), 2, 12);
                if (currentColor == TFT_BLACK) currentColor = TFT_WHITE; 
                drawThicknessSlider(); 
            } else if (x >= 145) { 
                int pos = (x - 145) * 255 / 174; if (pos > 255) pos = 255;
                currentColor = wheel(pos);
            }
            wasTouched = false; 
        } 
        else { // 绘画区 (动态约束边界，防止污染功能区)
            // 画区四周再留一道死区。电阻屏贴着边框读数最不稳，手掌蹭到边缘
            // 常给出 0 或 319；这里不是把坐标钳到边界硬凑一条贴边的线，
            // 而是整笔断掉——边缘那一圈宁可不画，也不要画错。
            // 死区取 max(5, 笔宽)：笔触中心让开半个笔宽，才不会压进工具栏。
            int margin = currentThickness > 5 ? currentThickness : 5;
            if (x < margin || x > 319 - margin || y < 20 + margin || y > 209 - margin) {
                wasTouched = false;
                jumpRun = 0;
                return;
            }
            int safeX = x, safeY = y;

            if (wasTouched) {
                int dx = abs(safeX - lastX), dy = abs(safeY - lastY);
                int jump = dx > dy ? dx : dy;
                // 一帧（约 10ms）跳 45px ≈ 4500px/s，手写根本做不到，
                // 这是抬手甩尾或者采样毛刺。连续两帧都大跳才认（手指真的挪了位置），
                // 只跳一帧就直接丢，否则笔尖会拖出一条横穿半个屏幕的飞线。
                if (jump > 45) {
                    if (++jumpRun >= 2) { lastX = safeX; lastY = safeY; jumpRun = 0; }
                } else {
                    jumpRun = 0;
                    if (dx || dy) {
                        drawSmoothLine(lastX, lastY, safeX, safeY, currentThickness, currentColor);
                        outData.cmd = CMD_DRAW;
                        outData.x0 = lastX; outData.y0 = lastY; outData.x1 = safeX; outData.y1 = safeY;
                        outData.color = currentColor; outData.t = currentThickness;
                        addToHistory(outData);   // 历史保持逐帧，resync 补的画面才完整
                        emitStroke(lastX, lastY, safeX, safeY, currentColor, currentThickness);
                        lastX = safeX; lastY = safeY; 
                    }
                }
            } else { 
                jumpRun = 0;
                tft.fillCircle(safeX, safeY, currentThickness, currentColor); lastX = safeX; lastY = safeY; 
                outData.cmd = CMD_DRAW;
                outData.x0 = safeX; outData.y0 = safeY; outData.x1 = safeX; outData.y1 = safeY;
                outData.color = currentColor; outData.t = currentThickness;
                addToHistory(outData);
                emitStroke(safeX, safeY, safeX, safeY, currentColor, currentThickness);
            }
            wasTouched = true; delay(2); 
        }
    } else {
        // 抬手：把合成器里攒着的那一小截补发出去（没有在画时内部直接返回）
        flushStroke(lastX, lastY, currentColor, currentThickness);
        wasTouched = false; // 手指离开屏幕
        zoneLatch = false;  // 抬手才允许下一次点顶部按钮
        
        // --- 屏幕超时自动熄屏检测 ---
        if (!isScreenOff && sleepTimeout > 0 && (millis() - lastTouchTime > sleepTimeout)) {
            digitalWrite(21, LOW); // 关闭背光
            isScreenOff = true;
        }
    }
}