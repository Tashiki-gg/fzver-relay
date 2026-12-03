#!/usr/bin/env python3
"""
盯串口里的发送压力行。

用法：python tools/tx_watch.py COM7 [秒数]

固件每 2 秒打一行，数值都是这 2 秒的增量：
  [TX] q=12/455 int=16ms drop=0 busy=0 frames=59 mtu=247

  q      队列积压（容量 455）。贴着上限 = 写得比发得快
  int    当前发送间隔。往上爬说明控制器一直拒
  drop   被挤掉、真的丢了的报文条数
  busy   notify 被拒次数
  frames 成功发出的帧数，MTU 247 时一帧最多 6 条

判读：
  drop 一直是 0、q 在低位 → 间隔还能再压
  q 持续爬升 / drop 开始非 0 → 已经到 BLE 吞吐上限，别再加了
"""
import sys
import time

import serial

port = sys.argv[1] if len(sys.argv) > 1 else "COM7"
dur = float(sys.argv[2]) if len(sys.argv) > 2 else 120.0

ser = serial.Serial(port, 115200, timeout=0.3)
t0 = time.time()
print(f"# 监听 {port}，{dur:.0f} 秒", flush=True)

while time.time() - t0 < dur:
    raw = ser.readline()
    if not raw:
        continue
    line = raw.decode("utf8", "replace").rstrip()
    if "[TX]" in line:
        print(line, flush=True)
