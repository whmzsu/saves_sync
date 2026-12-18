# -*- coding: utf-8 -*-
"""生成 SaveSync 的自适应图标资源（产物写进 composeApp/src/androidMain/res）。

设计：Material 3 默认主色 #6750A4 底 + 白色云朵 + 云内上下同步箭头（镂空）。
坐标系 108x108（adaptive icon 规范；中间 66dp 圆形是安全区）。
运行（本机 py3.10 带 Pillow 8.4）：py -3.10 savesync/tools/gen_icon.py
产物：drawable-*/ic_launcher_foreground.png、mipmap-*/ic_launcher[_round].png
      （mipmap-anydpi-v26 的 adaptive-icon XML 与 colors.xml 手写、不覆盖）
"""
import os
import tempfile
from PIL import Image, ImageDraw

TOOLS = os.path.dirname(os.path.abspath(__file__))
RES = os.path.normpath(os.path.join(TOOLS, "..", "composeApp", "src", "androidMain", "res"))
PREVIEW = os.path.join(tempfile.gettempdir(), "savesync-icon-preview")
os.makedirs(PREVIEW, exist_ok=True)
BG = (103, 80, 164)      # #6750A4 Material 3 baseline primary
WHITE = (255, 255, 255)
SS = 4                    # 超采样倍数

DENS = {"mdpi": 1, "hdpi": 1.5, "xhdpi": 2, "xxhdpi": 3, "xxxhdpi": 4}


def fg_mask(px):
    """前景 alpha 蒙版：白云 + 云内镂空的两个同步箭头。"""
    W = px * SS
    k = W / 108.0
    m = Image.new("L", (W, W), 0)
    d = ImageDraw.Draw(m)

    def ellipse(cx, cy, r):
        d.ellipse([(cx - r) * k, (cy - r) * k, (cx + r) * k, (cy + r) * k], fill=255)

    # 云朵：左球 + 顶中球 + 右球 + 底部圆角底座（整体落在画布中心附近）
    ellipse(40, 55, 11)
    ellipse(55, 47, 13.5)
    ellipse(70, 55, 11)
    d.rounded_rectangle([34 * k, 50 * k, 78 * k, 66 * k], radius=8 * k, fill=255)

    # 镂空：左 ↑  / 右 ↓
    def tri(pts):
        d.polygon([(x * k, y * k) for x, y in pts], fill=0)

    # 上箭头（cx=49）
    tri([(49, 41), (44, 49), (54, 49)])
    d.rounded_rectangle([46.4 * k, 48 * k, 51.6 * k, 61 * k], radius=2.4 * k, fill=0)
    # 下箭头（cx=61）
    d.rounded_rectangle([58.4 * k, 44 * k, 63.6 * k, 57 * k], radius=2.4 * k, fill=0)
    tri([(56, 56), (66, 56), (61, 64)])

    return m.resize((px, px), Image.LANCZOS)


def rounded_square_mask(px, radius=24):
    W = px * SS
    k = W / 108.0
    m = Image.new("L", (W, W), 0)
    ImageDraw.Draw(m).rounded_rectangle([0, 0, W - 1, W - 1], radius=radius * k, fill=255)
    return m.resize((px, px), Image.LANCZOS)


def circle_mask(px):
    W = px * SS
    m = Image.new("L", (W, W), 0)
    ImageDraw.Draw(m).ellipse([0, 0, W - 1, W - 1], fill=255)
    return m.resize((px, px), Image.LANCZOS)


def make_foreground(px):
    mask = fg_mask(px)
    img = Image.new("RGBA", (px, px), WHITE + (0,))
    img.putalpha(mask)
    return img


def make_legacy(px, round_icon=False):
    """legacy 图标：背景 + 前景；圆角方形或圆形。前景按 108 画布全幅放（图形本身已在中间）。"""
    mask = fg_mask(px)
    shape = circle_mask(px) if round_icon else rounded_square_mask(px)
    bg = Image.new("RGBA", (px, px), BG + (255,))
    bg.putalpha(shape)
    fg = Image.new("RGBA", (px, px), WHITE + (255,))
    fg.putalpha(mask)
    out = Image.alpha_composite(bg, fg)
    return out


def save_png(img, rel):
    p = os.path.join(RES, rel)
    os.makedirs(os.path.dirname(p), exist_ok=True)
    img.save(p, "PNG", optimize=True)


def main():
    # 前景（透明底白图形）——5 个密度
    for name, f in DENS.items():
        px = int(108 * f)
        save_png(make_foreground(px), f"drawable-{name}/ic_launcher_foreground.png")

    # legacy 图标（API 24/25）：圆角方形 + 圆形两套，5 个密度
    for name, f in DENS.items():
        px = int(48 * f)
        save_png(make_legacy(px), f"mipmap-{name}/ic_launcher.png")
        save_png(make_legacy(px, round_icon=True), f"mipmap-{name}/ic_launcher_round.png")

    # 预览用大图（写到系统临时目录 PREVIEW，不进仓库）
    make_foreground(432).save(os.path.join(PREVIEW, "icon_fg_preview.png"))
    make_legacy(432).save(os.path.join(PREVIEW, "icon_preview.png"))
    bg = Image.new("RGBA", (432, 432), BG + (255,))
    bg.alpha_composite(make_foreground(432))
    bg.save(os.path.join(PREVIEW, "icon_preview_on_bg.png"))

    # 模拟 adaptive 裁切：可见区是中心 72/108，套圆形遮罩
    crop = bg.crop((72, 72, 360, 360)).resize((288, 288), Image.LANCZOS)
    cm = Image.new("L", (288, 288), 0)
    ImageDraw.Draw(cm).ellipse([0, 0, 287, 287], fill=255)
    masked = Image.new("RGBA", (288, 288), (0, 0, 0, 0))
    masked.paste(crop, (0, 0), cm)
    sheet = Image.new("RGBA", (288 * 2 + 24, 288), (238, 238, 238, 255))
    sheet.alpha_composite(masked, (0, 0))
    # 小尺寸读感检查：96px 圆形
    small = masked.resize((96, 96), Image.LANCZOS)
    sheet.alpha_composite(small, (288 + 12, 96))
    sheet.save(os.path.join(PREVIEW, "icon_preview_masked.png"))
    print("generated ok -> previews in", PREVIEW)


if __name__ == "__main__":
    main()
