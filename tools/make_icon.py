"""把 love.png 做成 Android 各密度的应用图标。

没有 Pillow，这里自己解 PNG（zlib + 5 种反滤波），做三件事：
  1. 白底转透明（按亮度做软过渡，边缘不留白边）
  2. 垫一层白色圆角方底，图标在任何桌面/圆角裁切下都完整
  3. box filter 下采样到 mdpi..xxxhdpi 五个尺寸

用法： python tools/make_icon.py
"""

import os
import struct
import sys
import zlib

SRC = os.path.join(os.path.dirname(__file__), "..", "love.png")
RES = os.path.join(os.path.dirname(__file__), "..", "android", "app", "src", "main", "res")

CHANNELS = {0: 1, 2: 3, 3: 1, 4: 2, 6: 4}


def read_png(path):
    data = open(path, "rb").read()
    if data[:8] != b"\x89PNG\r\n\x1a\n":
        raise SystemExit("不是 PNG 文件")

    pos, idat = 8, []
    w = h = bd = ct = None
    while pos < len(data):
        ln = struct.unpack(">I", data[pos:pos + 4])[0]
        typ = data[pos + 4:pos + 8]
        body = data[pos + 8:pos + 8 + ln]
        if typ == b"IHDR":
            w, h, bd, ct, _, _, interlace = struct.unpack(">IIBBBBB", body[:13])
            if interlace:
                raise SystemExit("不支持隔行 PNG")
        elif typ == b"IDAT":
            idat.append(body)
        elif typ == b"IEND":
            break
        pos += 12 + ln

    if bd != 8:
        raise SystemExit("只支持 8 位色深，当前 %s" % bd)

    ch = CHANNELS[ct]
    raw = zlib.decompress(b"".join(idat))
    stride = w * ch
    out = bytearray(h * stride)
    prev = bytearray(stride)
    p = 0

    for y in range(h):
        f = raw[p]
        p += 1
        line = bytearray(raw[p:p + stride])
        p += stride
        if f == 1:
            for i in range(ch, stride):
                line[i] = (line[i] + line[i - ch]) & 255
        elif f == 2:
            for i in range(stride):
                line[i] = (line[i] + prev[i]) & 255
        elif f == 3:
            for i in range(stride):
                a = line[i - ch] if i >= ch else 0
                line[i] = (line[i] + ((a + prev[i]) >> 1)) & 255
        elif f == 4:
            for i in range(stride):
                a = line[i - ch] if i >= ch else 0
                b = prev[i]
                c = prev[i - ch] if i >= ch else 0
                pa, pb, pc = abs(b - c), abs(a - c), abs(a + b - 2 * c)
                pr = a if (pa <= pb and pa <= pc) else (b if pb <= pc else c)
                line[i] = (line[i] + pr) & 255
        elif f != 0:
            raise SystemExit("未知的行滤波类型 %s" % f)

        out[y * stride:(y + 1) * stride] = line
        prev = line

    return w, h, ch, out


def to_rgba(w, h, ch, buf):
    """统一成 (r,g,b,a) 的 bytearray。顺手把白底抠成透明。"""
    rgba = bytearray(w * h * 4)
    for i in range(w * h):
        o = i * ch
        if ch >= 3:
            r, g, b = buf[o], buf[o + 1], buf[o + 2]
            a = buf[o + 3] if ch == 4 else 255
        else:
            r = g = b = buf[o]
            a = buf[o + 1] if ch == 2 else 255

        # 白底转透明：亮度 235 以上全透，205 以下全留，中间线性过渡。
        # 直接按阈值切会有锯齿；按 alpha 过渡又能保住蜡笔那种毛边。
        luma = (r * 299 + g * 587 + b * 114) // 1000
        if luma >= 235:
            a = 0
        elif luma <= 205:
            pass
        else:
            a = a * (235 - luma) // 30

        o2 = i * 4
        rgba[o2] = r
        rgba[o2 + 1] = g
        rgba[o2 + 2] = b
        rgba[o2 + 3] = a
    return rgba


def crop_square(w, h, rgba):
    """居中裁成正方形（原图基本就是方的，保险起见）"""
    if w == h:
        return w, h, rgba
    side = min(w, h)
    x0, y0 = (w - side) // 2, (h - side) // 2
    out = bytearray(side * side * 4)
    for y in range(side):
        src = ((y + y0) * w + x0) * 4
        out[y * side * 4:(y + 1) * side * 4] = rgba[src:src + side * 4]
    return side, side, out


def on_round_square(w, h, rgba, side, radius_ratio=0.22, pad_ratio=0.04):
    """垫一层白色圆角方底，图案等比缩放居中放进去"""
    out = bytearray(side * side * 4)
    radius = side * radius_ratio

    # 白底（圆角之外透明）
    for y in range(side):
        for x in range(side):
            dx = min(x, side - 1 - x)
            dy = min(y, side - 1 - y)
            inside = True
            if dx < radius and dy < radius:
                ex, ey = radius - dx, radius - dy
                inside = (ex * ex + ey * ey) <= radius * radius
            if inside:
                o = (y * side + x) * 4
                out[o] = out[o + 1] = out[o + 2] = 255
                out[o + 3] = 255

    # 图案缩放后贴到中间
    inner = int(side * (1 - pad_ratio * 2))
    sw, sh, small = resize(w, h, rgba, inner, inner)
    ox, oy = (side - sw) // 2, (side - sh) // 2
    for y in range(sh):
        for x in range(sw):
            so = (y * sw + x) * 4
            sa = small[so + 3]
            if sa == 0:
                continue
            do = ((y + oy) * side + (x + ox)) * 4
            da = out[do + 3]
            # source-over
            na = sa + da * (255 - sa) // 255
            if na == 0:
                continue
            for k in range(3):
                sc = small[so + k]
                dc = out[do + k]
                out[do + k] = (sc * sa + dc * da * (255 - sa) // 255) // na
            out[do + 3] = na
    return side, side, out


def resize(w, h, rgba, nw, nh):
    """box filter，缩小用面积平均，放大退化为中心采样"""
    out = bytearray(nw * nh * 4)
    for y in range(nh):
        sy0 = y * h // nh
        sy1 = max(sy0 + 1, (y + 1) * h // nh)
        for x in range(nw):
            sx0 = x * w // nw
            sx1 = max(sx0 + 1, (x + 1) * w // nw)
            r = g = b = a = n = 0
            for sy in range(sy0, sy1):
                base = sy * w
                for sx in range(sx0, sx1):
                    o = (base + sx) * 4
                    pa = rgba[o + 3]
                    r += rgba[o] * pa
                    g += rgba[o + 1] * pa
                    b += rgba[o + 2] * pa
                    a += pa
                    n += 1
            o = (y * nw + x) * 4
            if a == 0:
                out[o] = out[o + 1] = out[o + 2] = out[o + 3] = 0
            else:
                out[o] = r // a
                out[o + 1] = g // a
                out[o + 2] = b // a
                out[o + 3] = a // n
    return nw, nh, out


def write_png(path, w, h, rgba):
    raw = bytearray()
    for y in range(h):
        raw.append(0)
        raw += rgba[y * w * 4:(y + 1) * w * 4]

    def chunk(typ, body):
        return (struct.pack(">I", len(body)) + typ + body
                + struct.pack(">I", zlib.crc32(typ + body) & 0xFFFFFFFF))

    png = b"\x89PNG\r\n\x1a\n"
    png += chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 6, 0, 0, 0))
    png += chunk(b"IDAT", zlib.compress(bytes(raw), 9))
    png += chunk(b"IEND", b"")
    os.makedirs(os.path.dirname(path), exist_ok=True)
    open(path, "wb").write(png)


def main():
    w, h, ch, buf = read_png(SRC)
    print("源图 %dx%d  %d 通道" % (w, h, ch))
    rgba = to_rgba(w, h, ch, buf)
    side, _, rgba = crop_square(w, h, rgba)

    # 先做一张 512 的母版，再往下缩，避免每个尺寸各自重采样
    master = on_round_square(side, side, rgba, 512)
    write_png(os.path.join(RES, "drawable-nodpi", "logo_hand.png"), 512, 512, master[2])

    densities = {
        "mipmap-mdpi": 48,
        "mipmap-hdpi": 72,
        "mipmap-xhdpi": 96,
        "mipmap-xxhdpi": 144,
        "mipmap-xxxhdpi": 192,
    }
    for folder, size in densities.items():
        _, _, small = resize(512, 512, master[2], size, size)
        path = os.path.join(RES, folder, "ic_launcher.png")
        write_png(path, size, size, small)
        print("  %-18s %dx%d" % (folder, size, size))

    # 界面上那个圆徽用同一张（不垫底，透明叠在粉色上）
    _, _, plain = resize(side, side, rgba, 256, 256)
    write_png(os.path.join(RES, "drawable-nodpi", "logo_mark.png"), 256, 256, plain)
    print("完成")


if __name__ == "__main__":
    main()
