# 把 core/ 编译成 ESP32 用的静态库，产出 lib/kingver_core/libkingver_core.a
#
# 为什么需要单独的 xtensa 工具链：
#   上游 rustc 的 xtensa 后端还是 tier-3 试验状态，`-Z build-std` 编到
#   compiler_builtins 的数学函数时会报 "Cannot select ... TargetConstantPool"，
#   编不出 core。esp-rs 维护的 LLVM 分支修好了这个问题，用它的工具链编。
#
# 一次性准备（已装可跳过）：
#   1. 下载 https://github.com/esp-rs/rust-build/releases 里的
#      rust-<ver>-x86_64-pc-windows-msvc.zip，解压到 D:\esp32\.tools\esp-rust
#   2. rustup toolchain link esp-rust D:\esp32\.tools\esp-rust
#
# 用法：powershell -ExecutionPolicy Bypass -File scripts\build-core-esp32.ps1

param(
    [string]$Toolchain = "esp-rust",
    [string]$Target = "xtensa-esp32-none-elf"
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
$core = Join-Path $root "core"
$out = Join-Path $root "lib\kingver_core"

Write-Host "==> 编译 core/ -> $Target (toolchain: $Toolchain)"

# 脚本可能在没有 cargo 的 PATH 下被调起（比如从 IDE 里），显式找一下
$cargo = (Get-Command cargo -ErrorAction SilentlyContinue).Source
if (-not $cargo) { $cargo = Join-Path $env:USERPROFILE ".cargo\bin\cargo.exe" }
if (-not (Test-Path $cargo)) { throw "找不到 cargo，请先安装 Rust 工具链" }

Push-Location $core
try {
    # build-std 走 -Z，esp 工具链版本号是 stable，需要 RUSTC_BOOTSTRAP 才允许
    $env:RUSTC_BOOTSTRAP = "1"
    & $cargo "+$Toolchain" rustc --crate-type staticlib `
        --release --target $Target `
        -Z build-std=core,alloc `
        --features fw
    if ($LASTEXITCODE -ne 0) { throw "cargo 编译失败 (exit $LASTEXITCODE)" }
}
finally {
    Pop-Location
}

$artifact = Join-Path $core "target\$Target\release\libkingver_core.a"
if (-not (Test-Path $artifact)) { throw "没找到产物：$artifact" }

New-Item -ItemType Directory -Force -Path $out | Out-Null
$dest = Join-Path $out "libkingver_core.a"
Copy-Item $artifact $dest -Force

# ---- 摘掉 compiler_builtins 自带的 mem* 弱符号 ----
# 不摘的后果（真机实测过）：固件一上电就 "Cache disabled but cached memory region accessed"。
# 原因：build-std 会强制启用 compiler_builtins 的 mem 特性（-Z build-std-features= 关不掉），
# 它导出 memcpy/memmove/memset/memcmp/bcmp 弱符号，且落在 flash 里。链接器优先挑中它们，
# 顶掉了 IDF 原本的（ROM/IRAM）实现；而 esp_flash_init 在缓存关闭的状态下会调 memmove，
# 一执行就取指失败 → 复位循环，根本跑不到 setup()。
# objcopy 的 --strip-symbol 会被 "named in a relocation" 挡下，所以改用 --redefine-sym：
# 对象内部的引用跟着改名（只在 cache 打开的应用态执行，安全），外部引用则回落到 IDF 的实现。
$objcopy = Join-Path $env:USERPROFILE ".platformio\packages\toolchain-xtensa-esp-elf\bin\xtensa-esp32-elf-objcopy.exe"
if (-not (Test-Path $objcopy)) {
    $objcopy = (Get-ChildItem (Join-Path $env:USERPROFILE ".platformio\packages") -Filter "xtensa-esp32-elf-objcopy.exe" -Recurse -ErrorAction SilentlyContinue |
                Select-Object -First 1).FullName
}
if (-not $objcopy) { throw "找不到 xtensa-esp32-elf-objcopy.exe（PlatformIO 的 esp-elf 工具链）" }

foreach ($sym in @("memcpy", "memmove", "memset", "memcmp", "bcmp")) {
    & $objcopy --redefine-sym "$sym=kv_rs_$sym" $dest
    if ($LASTEXITCODE -ne 0) { throw "objcopy 改名 $sym 失败" }
}

# 校验：改名后不应再残留裸的 mem* 定义
$nm = Join-Path (Split-Path $objcopy) "xtensa-esp32-elf-nm.exe"
$leaked = & $nm --defined-only $dest 2>$null | Select-String -Pattern " [TtWw] (memcpy|memmove|memset|memcmp|bcmp)$"
if ($leaked) {
    throw "还有 mem* 符号残留，固件会崩在 flash 初始化：`n$leaked"
}

$size = (Get-Item $dest).Length
Write-Host ("==> 完成：lib\kingver_core\libkingver_core.a  {0:N0} 字节（mem* 弱符号已隔离）" -f $size)
Write-Host "    接着直接 pio run 即可，PlatformIO 会自动链接 lib/ 下的静态库"
