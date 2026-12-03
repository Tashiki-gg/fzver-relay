#pragma once
/*
 * KingVer 协议内核 —— 固件侧 C 接口。
 *
 * 实现在 core/src/capi.rs（同一份 Rust 代码也编进 Android App 的 .so），
 * 帧格式、报文偏移、MTU 规则都只在那边定义一次。改协议请改 core/，
 * 不要在 C 里另写一份。
 *
 * 线程安全：所有对象都不是线程安全的。蓝牙回调（BT 任务）只做拷贝，
 * 解析放在主任务的 poll() 里做——和原来的做法一致。
 */

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* ---- 常量 ---- */
/* 编译期常量（数组长度要用），与下面函数的返回值一致；
   固件启动时 core_glue 会 assert 两者相等，防止哪天改了 core 忘了同步这里。 */
#define KV_PKT_SIZE     36
#define KV_MAX_PAYLOAD  512

size_t kv_pkt_size(void);       /* 固定 36 */
size_t kv_max_payload(void);    /* 帧载荷上限 512 */

/* MTU -> 一帧载荷字节数；内部保证 >= 一个报文（MTU=23 时也不会卡死） */
size_t kv_payload_limit(int32_t mtu);
/* 一帧最多几个报文 */
size_t kv_packets_per_frame(size_t max_payload);
/* 写 3 字节帧头（0xAA len_lo len_hi），n_pkts 个报文一帧；返回 3，失败 0 */
size_t kv_write_header(uint8_t* out, size_t cap, size_t n_pkts);

/* ---- 解码器 ---- */
typedef struct kv_decoder kv_decoder;

kv_decoder* kv_dec_new(void);
void kv_dec_free(kv_decoder* d);
void kv_dec_reset(kv_decoder* d);

/*
 * 喂入原始字节流，切出的完整报文按 36 字节首尾相接写进 out。
 * 返回写入字节数（36 的倍数）。半截报文留在解码器内部等下次。
 * out 建议 >= kv_pkt_size() * 8。
 */
size_t kv_dec_feed(kv_decoder* d, const uint8_t* data, size_t len,
                   uint8_t* out, size_t cap);

/* ---- 报文读写（替代 C 侧自己算 offset） ---- */
uint8_t  kv_pkt_cmd(const uint8_t* pkt);
void     kv_pkt_set_cmd(uint8_t* pkt, uint8_t cmd);
int32_t  kv_pkt_coord(const uint8_t* pkt, size_t which); /* 0..3 -> x0,y0,x1,y1 */
void     kv_pkt_set_coord(uint8_t* pkt, size_t which, int32_t v);
uint16_t kv_pkt_color565(const uint8_t* pkt);
void     kv_pkt_set_color565(uint8_t* pkt, uint16_t c);
uint8_t  kv_pkt_thickness(const uint8_t* pkt);
void     kv_pkt_set_thickness(uint8_t* pkt, uint8_t t);
uint32_t kv_rgb565_to_argb(uint16_t c);

/* ---- 指令码（与 core/src/packet.rs 一致） ---- */
#define KV_CMD_DRAW        1
#define KV_CMD_CLEAR       2
#define KV_CMD_HEARTBEAT   3
#define KV_CMD_REQ_SYNC    4
#define KV_CMD_SYNC_DATA   5
#define KV_CMD_SYNC_CLEAR  6

#ifdef __cplusplus
}
#endif
