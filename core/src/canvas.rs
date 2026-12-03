//! 画布历史：App 侧靠它重建整屏（Activity 重建、切后台回来都要重放）。
//!
//! 固件不用这个——它自己那份 history 存的是完整 sync_data（带 sender/mac，用于
//! 给对端补数据），语义不同。共享的是**协议**，不是业务状态。

use crate::packet::{Stroke, CMD_CLEAR, CMD_SYNC_CLEAR};
use alloc::vec::Vec;

/// 超过这个条数就从最老的开始丢——留最近的部分，界面还能用。
pub const DEFAULT_CAP: usize = 8000;

pub struct History {
    items: Vec<Stroke>,
    cap: usize,
    /// 内容版本号：每次真正改动 +1。
    ///
    /// 用来判断「现在这份画布，和上次推给对端的是不是同一份」。设备连上后每
    /// 400ms 发一次 REQ_SYNC（最多 8 次），内容没变时不该重推——一份 1400 条的
    /// 画布要发好几秒，叠几遍队列就爆了，对端只收到残缺的一段。
    version: u64,
}

impl Default for History {
    fn default() -> Self {
        Self::new(DEFAULT_CAP)
    }
}

impl History {
    pub fn new(cap: usize) -> Self {
        Self {
            items: Vec::with_capacity(cap.min(1024)),
            cap: cap.max(1),
            version: 0,
        }
    }

    pub fn clear(&mut self) {
        self.items.clear();
        self.version = self.version.wrapping_add(1);
    }

    /// 当前内容版本。内容变化一次加一，调用方拿它比对「是否已经推过这份」。
    pub fn version(&self) -> u64 {
        self.version
    }

    pub fn len(&self) -> usize {
        self.items.len()
    }

    pub fn is_empty(&self) -> bool {
        self.items.is_empty()
    }

    /// 应用一条指令，返回 true 表示这条是清屏。
    pub fn apply(&mut self, s: &Stroke) -> bool {
        self.version = self.version.wrapping_add(1);
        if s.cmd == CMD_CLEAR || s.cmd == CMD_SYNC_CLEAR {
            self.items.clear();
            return true;
        }
        if self.items.len() >= self.cap {
            let drop = self.cap / 4;
            self.items.drain(..drop.max(1));
        }
        self.items.push(*s);
        false
    }

    /// 按时间顺序遍历（补发给对端时用）
    pub fn iter(&self) -> impl Iterator<Item = &Stroke> {
        self.items.iter()
    }

    /// 整屏重放用：每条 7 个 int
    pub fn snapshot_into(&self, out: &mut Vec<i32>) {
        out.reserve(self.items.len() * 7);
        for s in &self.items {
            s.push_into(out);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::packet::CMD_DRAW;

    fn stroke(x: i32) -> Stroke {
        Stroke {
            cmd: CMD_DRAW,
            x0: x,
            ..Stroke::EMPTY
        }
    }

    #[test]
    fn clear_empties_history() {
        let mut h = History::new(16);
        h.apply(&stroke(1));
        assert_eq!(h.len(), 1);
        assert!(h.apply(&Stroke {
            cmd: CMD_CLEAR,
            ..Stroke::EMPTY
        }));
        assert!(h.is_empty());
    }

    #[test]
    fn cap_drops_oldest_quarter() {
        let mut h = History::new(8);
        for i in 0..8 {
            h.apply(&stroke(i));
        }
        h.apply(&stroke(99));
        assert_eq!(h.len(), 7); // 丢了 2 条，又进 1 条
        let mut flat = Vec::new();
        h.snapshot_into(&mut flat);
        assert_eq!(flat[0], CMD_DRAW as i32);
        assert_eq!(flat[1], 2); // 最老的是 2 了
    }
}
