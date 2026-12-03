# PlatformIO 预构建钩子：core/ 改了就先重编 Rust 静态库。
#
# 没有这个钩子的话，改了 core/ 却忘了跑 build-core-esp32.ps1，pio run 会
# 悄悄链上旧的 .a —— 这是"两端共用一份协议"最容易踩的坑，所以让它自动做。
#
# 失败时：如果已经有旧库就沿用（并打印醒目警告），没有旧库才让构建失败。

import os
import shutil
import subprocess
import sys

Import("env")

PROJ = env.subst("$PROJECT_DIR")
CORE = os.path.join(PROJ, "core")
LIB = os.path.join(PROJ, "lib", "kingver_core", "libkingver_core.a")
SCRIPT = os.path.join(PROJ, "scripts", "build-core-esp32.ps1")


def _newest_source():
    newest = 0.0
    for root, _dirs, files in os.walk(os.path.join(CORE, "src")):
        for f in files:
            if f.endswith(".rs"):
                newest = max(newest, os.path.getmtime(os.path.join(root, f)))
    for extra in ("Cargo.toml", os.path.join("include", "kingver_core.h")):
        p = os.path.join(CORE, extra)
        if os.path.exists(p):
            newest = max(newest, os.path.getmtime(p))
    return newest


def _needs_build():
    if not os.path.exists(LIB):
        return True
    return _newest_source() > os.path.getmtime(LIB)


def _build():
    print("==> core/ 有改动，先编 Rust 静态库 ...")
    subprocess.run(
        [
            "powershell", "-NoProfile", "-ExecutionPolicy", "Bypass",
            "-File", SCRIPT,
        ],
        check=True,
    )


if _needs_build():
    try:
        _build()
    except Exception as exc:  # noqa: BLE001 - 这里就是要兜住所有失败
        if os.path.exists(LIB):
            print("!!! core 编译失败，沿用已有静态库（协议逻辑可能不是最新的）：%s" % exc)
        else:
            print("!!! core 编译失败且没有现成静态库：%s" % exc)
            sys.exit(1)
