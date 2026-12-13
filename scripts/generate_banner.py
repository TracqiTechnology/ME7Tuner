#!/usr/bin/env python3
"""Generate branded banner for README using the MxT wordmark (mxt-wordmark.png) on a dark card."""

from pathlib import Path
from PIL import Image, ImageDraw

ROOT = Path(__file__).resolve().parent.parent
OUT = ROOT / "documentation" / "images" / "banner.png"
WORDMARK_PATH = ROOT / "src" / "main" / "resources" / "brand" / "mxt-wordmark.png"

BG = (11, 10, 18, 255)  # #0B0A12 (TqDarkColors.bg)
W, H = 840, 200
RADIUS = 24

img = Image.new("RGBA", (W, H), (0, 0, 0, 0))
draw = ImageDraw.Draw(img)
draw.rounded_rectangle((0, 0, W - 1, H - 1), radius=RADIUS, fill=BG)

wordmark = Image.open(WORDMARK_PATH).convert("RGBA")
target_h = 104
scale = target_h / wordmark.height
wordmark = wordmark.resize((int(round(wordmark.width * scale)), target_h), Image.LANCZOS)

x = (W - wordmark.width) // 2
y = (H - wordmark.height) // 2
img.paste(wordmark, (x, y), wordmark)

OUT.parent.mkdir(parents=True, exist_ok=True)
img.save(OUT, "PNG")
print(f"✓ banner.png ({img.size[0]}x{img.size[1]}) saved to {OUT}")
