#!/usr/bin/env python3
"""列出附近所有 BLE 广播设备（不过滤），用于区分"设备没广播"和"扫描器坏了"。"""
import asyncio
from bleak import BleakScanner


async def main():
    print("扫描 12 秒，列出全部广播设备…")
    devs = await BleakScanner.discover(timeout=12.0, return_adv=True)
    print(f"共发现 {len(devs)} 个")
    for addr, (d, adv) in sorted(devs.items(), key=lambda kv: -(kv[1][1].rssi or -999)):
        name = d.name or "(无名)"
        print(f"  {name:24s} {addr}  RSSI={adv.rssi}  svc={len(adv.service_uuids or [])}")


if __name__ == "__main__":
    asyncio.run(main())
