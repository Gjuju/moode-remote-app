#!/usr/bin/env python3
"""Generate app icons and splash screens from resources/moode-logotype.png (requires Pillow).

    python3 scripts/generate-icons.py

- removes the trademark sign at the right of the logotype
- dark background (#202020, moOde's default theme), logotype centred
- Android: adaptive icon foreground + legacy square/round icons + splash images
- iOS: 1024x1024 App Store icon (no alpha) + launch screen images
"""
from pathlib import Path

from PIL import Image, ImageDraw

ROOT = Path(__file__).resolve().parent.parent
SOURCE = ROOT / "resources/moode-logotype.png"
BACKGROUND = (32, 32, 32, 255)
RES = ROOT / "android/app/src/main/res"
IOS = ROOT / "ios/App/App/Assets.xcassets"

DENSITIES = {"mdpi": 1, "hdpi": 1.5, "xhdpi": 2, "xxhdpi": 3, "xxxhdpi": 4}


def load_logotype():
    """Source logotype without the trademark sign (small glyphs at the top right)."""
    img = Image.open(SOURCE).convert("RGBA")
    w, h = img.size
    px = img.load()
    seen = [[False] * h for _ in range(w)]
    for sx in range(w):
        for sy in range(h):
            if seen[sx][sy] or px[sx, sy][3] == 0:
                continue
            # Flood fill one connected component of visible pixels.
            stack, comp = [(sx, sy)], []
            seen[sx][sy] = True
            while stack:
                x, y = stack.pop()
                comp.append((x, y))
                for nx, ny in ((x + 1, y), (x - 1, y), (x, y + 1), (x, y - 1), (x + 1, y + 1), (x - 1, y - 1), (x + 1, y - 1), (x - 1, y + 1)):
                    if 0 <= nx < w and 0 <= ny < h and not seen[nx][ny] and px[nx, ny][3] > 0:
                        seen[nx][ny] = True
                        stack.append((nx, ny))
            ys = [y for _, y in comp]
            xs = [x for x, _ in comp]
            small = max(ys) - min(ys) < h * 0.2
            top_right = max(ys) < h * 0.5 and min(xs) > w * 0.75
            if small and top_right:  # the "TM" letters
                for x, y in comp:
                    px[x, y] = (0, 0, 0, 0)
    return img.crop(img.getbbox())


def compose(logo, size, logo_ratio, shape="square", radius_ratio=0.0, background=BACKGROUND):
    """Logotype centred on a background; logo_ratio = logotype width / canvas width."""
    w, h = size if isinstance(size, tuple) else (size, size)
    canvas = Image.new("RGBA", (w, h), (0, 0, 0, 0))
    if background is not None:
        mask = Image.new("L", (w, h), 0)
        draw = ImageDraw.Draw(mask)
        if shape == "circle":
            draw.ellipse((0, 0, w - 1, h - 1), fill=255)
        elif radius_ratio:
            draw.rounded_rectangle((0, 0, w - 1, h - 1), radius=int(min(w, h) * radius_ratio), fill=255)
        else:
            draw.rectangle((0, 0, w, h), fill=255)
        canvas.paste(Image.new("RGBA", (w, h), background), (0, 0), mask)
    lw = round(min(w, h) * logo_ratio) if w <= h else round(w * logo_ratio)
    lh = round(logo.height * lw / logo.width)
    scaled = logo.resize((lw, lh), Image.LANCZOS)
    canvas.alpha_composite(scaled, ((w - lw) // 2, (h - lh) // 2))
    return canvas


def main():
    logo = load_logotype()

    # Android adaptive icon: 108dp canvas, safe zone = 66dp circle -> logotype ~56% wide.
    for name, scale in DENSITIES.items():
        d = RES / f"mipmap-{name}"
        compose(logo, round(108 * scale), 0.56, background=None).save(d / "ic_launcher_foreground.png")
        compose(logo, round(48 * scale), 0.80, radius_ratio=0.18).save(d / "ic_launcher.png")
        compose(logo, round(48 * scale), 0.74, shape="circle").save(d / "ic_launcher_round.png")

    # Android splash images (same sizes as the Capacitor template).
    for path in RES.glob("drawable*/splash.png"):
        w, h = Image.open(path).size
        compose(logo, (w, h), 0.18 if w > h else 0.40).convert("RGB").save(path)

    # iOS: App Store icon must not have an alpha channel (iOS applies the rounded mask).
    compose(logo, 1024, 0.72).convert("RGB").save(IOS / "AppIcon.appiconset/AppIcon-512@2x.png")
    # iOS launch screen: square image, aspect-filled -> ~43% of the screen width in portrait.
    for path in (IOS / "Splash.imageset").glob("splash-*.png"):
        compose(logo, 2732, 0.20).convert("RGB").save(path)

    print("Icons and splash screens generated.")


if __name__ == "__main__":
    main()
