//! 引擎：把两侧的字节流收进来交给共享内核，再把结果分发给 Java。
//!
//! 真正干活的是 `kingver_core::link::Link`（和固件编译的是同一份代码），
//! 这一层只负责三件事：
//!   - 线程安全（`Mutex<Link>`，BLE 线程和 WebSocket 线程都会进来）
//!   - 把笔画压成 int 数组、把帧复制成 byte 数组
//!   - 调 Java 回调，并且保证**锁已经放掉**才回调（Java 侧重入不会死锁）

use jni::errors::Result as JniResult;
use jni::objects::{GlobalRef, JObject, JValue};
use jni::JavaVM;
use kingver_core::codec::{encode_into, packets_per_frame, payload_limit, PKT};
use kingver_core::link::{Link, Side, Stats};
use kingver_core::packet::Stroke;
use std::sync::{Arc, Mutex};

/// 回调到 Java 的通知类型（与 NativeCore.NOTICE_* 对齐）
pub const NOTICE_PEER_JOIN: i32 = 1;
pub const NOTICE_PEER_LEAVE: i32 = 2;

/// 画布历史条数上限，超了从最老的丢
const HISTORY_CAP: usize = 8000;

/// 引擎的所有出口
pub trait Sink: Send + Sync {
    fn out_up(&self, frame: &[u8]);
    fn out_down(&self, frame: &[u8]);
    fn strokes(&self, flat: &[i32]);
    fn notice(&self, kind: i32, text: &str);
}

/// 持有 Java 侧 callback 对象。任意线程都能调用，内部自己 attach。
pub struct Callbacks {
    vm: JavaVM,
    obj: GlobalRef,
}

impl Callbacks {
    pub fn new(vm: JavaVM, obj: GlobalRef) -> Self {
        Self { vm, obj }
    }

    /// 调用 Java 方法。异常一律吞掉并清理，绝不让 JNI 异常漏回 Rust——
    /// 一旦漏过去，下一次 JNI 调用会带着未决异常失败，症状很难查。
    fn call<F>(&self, f: F)
    where
        F: FnOnce(&mut jni::JNIEnv, &JObject) -> JniResult<()>,
    {
        let mut guard = match self.vm.attach_current_thread_as_daemon() {
            Ok(g) => g,
            Err(_) => return,
        };
        let env: &mut jni::JNIEnv = &mut guard;
        if f(env, self.obj.as_obj()).is_err() {
            let _ = env.exception_clear();
        }
    }
}

impl Sink for Callbacks {
    fn out_up(&self, frame: &[u8]) {
        self.call(|env, obj| {
            let arr = env.byte_array_from_slice(frame)?;
            env.call_method(obj, "onOutUp", "([B)V", &[JValue::Object(arr.as_ref())])?;
            Ok(())
        });
    }

    fn out_down(&self, frame: &[u8]) {
        self.call(|env, obj| {
            let arr = env.byte_array_from_slice(frame)?;
            env.call_method(obj, "onOutDown", "([B)V", &[JValue::Object(arr.as_ref())])?;
            Ok(())
        });
    }

    fn strokes(&self, flat: &[i32]) {
        if flat.is_empty() {
            return;
        }
        self.call(|env, obj| {
            let arr = env.new_int_array(flat.len() as i32)?;
            env.set_int_array_region(&arr, 0, flat)?;
            env.call_method(obj, "onStrokes", "([I)V", &[JValue::Object(arr.as_ref())])?;
            Ok(())
        });
    }

    fn notice(&self, kind: i32, text: &str) {
        self.call(|env, obj| {
            let s = env.new_string(text)?;
            env.call_method(
                obj,
                "onNotice",
                "(ILjava/lang/String;)V",
                &[JValue::Int(kind), JValue::Object(&s)],
            )?;
            Ok(())
        });
    }
}

pub struct Engine {
    sink: Arc<dyn Sink>,
    link: Mutex<Link>,
    /// 上一次把画布整份推给对端时的画布版本号。
    ///
    /// 设备刚连上会每 400ms 发一次 `REQ_SYNC`（最多 8 次，因为它不知道哪一条
    /// 是在 CCCD 打开前发的、被丢了）。如果每次都老老实实重推一份完整画布，
    /// 1400 条 × 8 遍在队列里堆成几千条，对端只能收到中间的一段，画面就是残缺的。
    /// 画布内容没变就没有重推的意义 —— 版本号没变直接跳过。
    synced_version: Mutex<Option<u64>>,
}

impl Engine {
    pub fn new(sink: Arc<dyn Sink>) -> Self {
        Self {
            sink,
            link: Mutex::new(Link::new(HISTORY_CAP)),
            synced_version: Mutex::new(None),
        }
    }

    fn run(&self, side: Side, data: &[u8], mtu: i32, show: bool) {
        let mut strokes: Vec<Stroke> = Vec::with_capacity(8);
        let mut frames: Vec<Vec<u8>> = Vec::new();
        let asked;
        let version;
        {
            let mut link = match self.link.lock() {
                Ok(l) => l,
                // 别的线程 panic 过也别把引擎锁死，接着用
                Err(p) => p.into_inner(),
            };
            link.ingest(side, data, mtu, &mut strokes, &mut frames);
            asked = side == Side::Ble && link.take_resync_request();
            version = link.canvas_version();
        }

        // 到这里锁已经放掉，再回调 Java。
        //
        // `show` 为 false 时只更新画布、不通知界面：一台手机连多块板时，同一条报文
        // 会被喂给每个引擎（好让每块板都能补全画面），但界面上只能画一次。
        if show && !strokes.is_empty() {
            let mut flat: Vec<i32> = Vec::with_capacity(strokes.len() * 7);
            for s in &strokes {
                s.push_into(&mut flat);
            }
            self.sink.strokes(&flat);
        }

        match side {
            Side::Ble => {
                for f in &frames {
                    self.sink.out_up(f);
                }
            }
            Side::Cloud => {
                for f in &frames {
                    self.sink.out_down(f);
                }
            }
        }

        // 设备发 REQ_SYNC（刚连上、或它自己复位过）—— 本机画面补给它是这里的责任。
        // 放在上行帧之后：先把请求转给房间，再回答，顺序和下行的语义一致。
        //
        // 同一份画布只答一次：设备会连发好几次请求（怕第一条在订阅前被丢），
        // 每答一次都是整份画布，重推几遍就把发送队列撑爆，对端只收到半截。
        if asked && self.claim_resync(version) {
            self.resync_inner(mtu);
        }
    }

    /// 这份画布版本还没推过 → 占位并返回 true。已经不是这个版本了才放行。
    fn claim_resync(&self, version: u64) -> bool {
        let mut g = match self.synced_version.lock() {
            Ok(g) => g,
            Err(p) => p.into_inner(),
        };
        if *g == Some(version) {
            return false;
        }
        *g = Some(version);
        true
    }

    /// 记下「当前画布已经推给对端了」。
    ///
    /// Java 侧走快照路径（从别的板拿画面灌进来）时不会经过 `resync`，
    /// 但要告诉引擎别再把同一份内容答一遍。
    pub fn mark_synced(&self) {
        let v = {
            let link = match self.link.lock() {
                Ok(l) => l,
                Err(p) => p.into_inner(),
            };
            link.canvas_version()
        };
        self.claim_resync(v);
    }

    /// 把本机画布整屏推给设备。
    ///
    /// 两个触发点：设备发 `REQ_SYNC`（它刚连上，屏幕是空的）、App 侧 BLE 链路就绪
    /// （手机刚连上，设备可能是上一轮留下的旧画面）。
    ///
    /// 返回写下去的报文条数。
    pub fn resync(&self, mtu: i32) -> usize {
        self.mark_synced();     // 推完之后同一版本不再推第二遍
        self.resync_inner(mtu)
    }

    fn resync_inner(&self, mtu: i32) -> usize {
        let mut pkts: Vec<[u8; PKT]> = Vec::new();
        {
            let link = match self.link.lock() {
                Ok(l) => l,
                Err(p) => p.into_inner(),
            };
            link.resync_packets(b"sync", &mut pkts);
        }
        if pkts.is_empty() {
            return 0;
        }

        let limit = payload_limit(mtu);
        let per = packets_per_frame(limit);
        for chunk in pkts.chunks(per) {
            let mut f = Vec::with_capacity(payload_limit(mtu) + 3);
            encode_into(chunk, limit, &mut f);
            self.sink.out_down(&f);
        }
        pkts.len()
    }

    /// 设备 -> 上行（发往服务器 / 其它设备）
    pub fn feed_ble(&self, data: &[u8], mtu: i32, show: bool) {
        self.run(Side::Ble, data, mtu, show);
    }

    /// 服务器（或本机另一台设备）-> 下行（写回设备）
    pub fn feed_cloud(&self, data: &[u8], mtu: i32, show: bool) {
        self.run(Side::Cloud, data, mtu, show);
    }

    pub fn snapshot(&self) -> Vec<i32> {
        let link = match self.link.lock() {
            Ok(l) => l,
            Err(p) => p.into_inner(),
        };
        let mut flat: Vec<i32> = Vec::new();
        link.snapshot_into(&mut flat);
        flat
    }

    /// 画布上有多少条笔画。界面只想知道「空不空」，不必把几万个 int 拷一遍。
    pub fn canvas_len(&self) -> usize {
        let link = match self.link.lock() {
            Ok(l) => l,
            Err(p) => p.into_inner(),
        };
        link.canvas_len()
    }

    /// 把画布导出成按目标 MTU 分好组的帧（喂给另一个引擎用）。
    pub fn snapshot_frames(&self, mtu: i32) -> Vec<Vec<u8>> {
        let mut pkts: Vec<[u8; PKT]> = Vec::new();
        {
            let link = match self.link.lock() {
                Ok(l) => l,
                Err(p) => p.into_inner(),
            };
            link.resync_packets(b"sync", &mut pkts);
        }
        let limit = payload_limit(mtu);
        let per = packets_per_frame(limit);
        let mut out = Vec::new();
        for chunk in pkts.chunks(per) {
            let mut f = Vec::with_capacity(3 + chunk.len() * PKT);
            encode_into(chunk, limit, &mut f);
            out.push(f);
        }
        out
    }

    pub fn clear(&self) {
        if let Ok(mut link) = self.link.lock() {
            link.clear_canvas();
        }
    }

    /// [上行报文, 下行报文, 笔画数, 清屏次数]
    pub fn stats(&self) -> [i64; 4] {
        let s: Stats = match self.link.lock() {
            Ok(l) => l.stats,
            Err(p) => p.into_inner().stats,
        };
        [
            s.up_packets as i64,
            s.down_packets as i64,
            s.strokes as i64,
            s.clears as i64,
        ]
    }

    pub fn reset_links(&self) {
        if let Ok(mut link) = self.link.lock() {
            link.reset_links();
        }
    }

    pub fn notice(&self, kind: i32, text: &str) {
        self.sink.notice(kind, text);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use kingver_core::codec::PKT;
    use kingver_core::packet::{set_cmd, set_coord, CMD_DRAW, CMD_REQ_SYNC};

    #[derive(Default)]
    struct Mock {
        up: Mutex<Vec<Vec<u8>>>,
        down: Mutex<Vec<Vec<u8>>>,
        strokes: Mutex<Vec<i32>>,
    }

    impl Sink for Mock {
        fn out_up(&self, frame: &[u8]) {
            self.up.lock().unwrap().push(frame.to_vec());
        }
        fn out_down(&self, frame: &[u8]) {
            self.down.lock().unwrap().push(frame.to_vec());
        }
        fn strokes(&self, flat: &[i32]) {
            self.strokes.lock().unwrap().extend_from_slice(flat);
        }
        fn notice(&self, _kind: i32, _text: &str) {}
    }

    fn frame_of(packets: &[[u8; PKT]]) -> Vec<u8> {
        let mut f = vec![0xAAu8, 0, 0];
        let plen = packets.len() * PKT;
        f[1] = (plen & 0xFF) as u8;
        f[2] = (plen >> 8) as u8;
        for p in packets {
            f.extend_from_slice(p);
        }
        f
    }

    fn draw(x0: i16) -> [u8; PKT] {
        let mut p = [0u8; PKT];
        set_cmd(&mut p, CMD_DRAW);
        set_coord(&mut p, 0, x0);
        set_coord(&mut p, 2, x0 + 1);
        p
    }

    #[test]
    fn ble_in_notifies_java_then_cloud() {
        let mock = Arc::new(Mock::default());
        let e = Engine::new(mock.clone());
        e.feed_ble(&frame_of(&[draw(1), draw(2)]), 247, true);

        assert_eq!(mock.strokes.lock().unwrap().len(), 14);
        assert_eq!(mock.up.lock().unwrap().len(), 1);
        assert_eq!(e.stats()[0], 2);
        assert_eq!(e.snapshot().len(), 14);
    }

    #[test]
    fn cloud_in_goes_down() {
        let mock = Arc::new(Mock::default());
        let e = Engine::new(mock.clone());
        e.feed_cloud(&frame_of(&[draw(5)]), 247, true);
        assert_eq!(mock.down.lock().unwrap().len(), 1);
        assert_eq!(e.stats()[1], 1);
    }

    #[test]
    fn device_req_sync_pushes_canvas_down() {
        // 设备连上后发 REQ_SYNC，手机必须把自己的画面补过去，否则板子一直是空的
        let mock = Arc::new(Mock::default());
        let e = Engine::new(mock.clone());

        // 先让画布有两条线（从服务器来的）
        e.feed_cloud(&frame_of(&[draw(3), draw(4)]), 247, true);
        let down_before = mock.down.lock().unwrap().len();
        assert_eq!(down_before, 1);

        let mut req = [0u8; PKT];
        set_cmd(&mut req, CMD_REQ_SYNC);
        e.feed_ble(&frame_of(&[req]), 247, true);

        // 1 条 REQ_SYNC 上行 + 1 帧 SYNC_CLEAR/SYNC_DATA 下行
        assert_eq!(mock.up.lock().unwrap().len(), 1);
        assert_eq!(mock.down.lock().unwrap().len(), down_before + 1);
    }

    #[test]
    fn repeated_req_sync_pushes_once_per_canvas_version() {
        // 设备连上后会连发好几次 REQ_SYNC（怕第一条在 CCCD 打开前被丢）。
        // 每次回一整份画布的话，1400 条 × 8 遍在发送队列里堆成几千条，
        // 对端只能收到中间一段——「App 上有画，板子上不同步」就是这来的。
        let mock = Arc::new(Mock::default());
        let e = Engine::new(mock.clone());
        e.feed_cloud(&frame_of(&[draw(3), draw(4)]), 247, true);

        let before = mock.down.lock().unwrap().len();
        let mut req = [0u8; PKT];
        set_cmd(&mut req, CMD_REQ_SYNC);

        for _ in 0..8 {
            e.feed_ble(&frame_of(&[req]), 247, true);
        }
        // 八次请求，只答一次
        assert_eq!(mock.down.lock().unwrap().len(), before + 1);

        // 画布变了之后，再来一次请求要重新答（这是设备真正需要的）
        e.feed_cloud(&frame_of(&[draw(5)]), 247, true);
        let after_change = mock.down.lock().unwrap().len();
        e.feed_ble(&frame_of(&[req]), 247, true);
        assert_eq!(mock.down.lock().unwrap().len(), after_change + 1);
    }

    #[test]
    fn resync_is_noop_on_empty_canvas() {
        let mock = Arc::new(Mock::default());
        let e = Engine::new(mock.clone());
        assert_eq!(e.resync(247), 0);
        assert!(mock.down.lock().unwrap().is_empty());
    }

    #[test]
    fn silent_feed_updates_canvas_without_touching_ui() {
        // 一台手机连多块板时，同一条报文喂给每个引擎（各自画布要全，才能给自己那块板
        // 补画面），但界面只画一遍。show=false 的路径必须更新画布、不回调 strokes。
        let mock = Arc::new(Mock::default());
        let e = Engine::new(mock.clone());
        e.feed_cloud(&frame_of(&[draw(6), draw(7)]), 247, false);

        assert!(mock.strokes.lock().unwrap().is_empty());
        assert_eq!(e.snapshot().len(), 14);
        assert_eq!(e.stats()[1], 2);
    }

    #[test]
    fn two_devices_hub_forward_has_no_loop_and_no_double_draw() {
        // 一台手机连两块板：A 画 → A 的引擎上行 → Hub 喂给 B 的引擎「下行」。
        // 期望：B 的画布有这两笔、B 的下行有帧（会写进板 B）、B 不回调界面（界面已经
        // 由 A 的 onStrokes 画过了）、B 不产生上行（否则会绕服务器回来形成回环）。
        let a_mock = Arc::new(Mock::default());
        let b_mock = Arc::new(Mock::default());
        let a = Engine::new(a_mock.clone());
        let b = Engine::new(b_mock.clone());

        a.feed_ble(&frame_of(&[draw(1), draw(2)]), 247, true);
        assert_eq!(a_mock.strokes.lock().unwrap().len(), 14);
        assert_eq!(a_mock.up.lock().unwrap().len(), 1);

        let up_frame = a_mock.up.lock().unwrap()[0].clone();
        b.feed_cloud(&up_frame, 247, false);

        assert!(b_mock.strokes.lock().unwrap().is_empty(), "界面不该重复画");
        assert_eq!(b_mock.down.lock().unwrap().len(), 1, "要有一帧写进板 B");
        assert!(b_mock.up.lock().unwrap().is_empty(), "不能回环上行");
        assert_eq!(b.snapshot().len(), 14, "B 的画布要有全部历史");
    }

    #[test]
    fn snapshot_frames_carry_whole_canvas() {
        // 后连上的板要从先连上那台拿画面：导出的帧喂进新引擎后，新引擎能给自己那块板
        // 补出同样多的报文。
        let a_mock = Arc::new(Mock::default());
        let b_mock = Arc::new(Mock::default());
        let a = Engine::new(a_mock.clone());
        let b = Engine::new(b_mock.clone());

        a.feed_cloud(&frame_of(&[draw(1), draw(2), draw(3)]), 247, true);
        let frames = a.snapshot_frames(247);
        assert_eq!(frames.len(), 1);

        for f in &frames {
            b.feed_cloud(f, 247, false);
        }
        assert_eq!(b.snapshot().len(), 21);
    }
}
