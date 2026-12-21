#!/usr/bin/env python3
"""Draws the Glide logo, README banner and GitHub social preview into docs/images/.
Needs Pillow:  pip install pillow   then   python3 scripts/make-logo.py
"""
import math, os
from PIL import Image, ImageDraw, ImageFilter, ImageFont

OUT = os.path.join(os.path.dirname(__file__), "..", "docs", "images")
os.makedirs(OUT, exist_ok=True)
BG, DISC, CYAN, ICE, WHITE = (5, 11, 18), (13, 42, 58), (41, 216, 255), (155, 239, 255), (255, 255, 255)
S = 4  # supersampling for smooth edges

def font(size, bold=True):
    for p in ["/usr/share/fonts/truetype/noto/NotoSans-Bold.ttf", "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf"]:
        if os.path.exists(p): return ImageFont.truetype(p, size)
    return ImageFont.load_default()

def arc(d, c, r, start, end, w, color):
    d.arc([c[0] - r, c[1] - r, c[0] + r, c[1] + r], start, end, fill=color, width=w)
    for a in (start, end):  # round caps
        x, y = c[0] + r * math.cos(math.radians(a)), c[1] + r * math.sin(math.radians(a))
        d.ellipse([x - w / 2, y - w / 2, x + w / 2, y + w / 2], fill=color)

def orb(size, rounded=True, with_bg=True):
    """The app icon: dark disc, cyan ring, a smile and two eyes. Same shapes as res/drawable/ic_launcher.xml."""
    n = size * S; u = n / 108
    glow = Image.new("RGBA", (n, n), (0, 0, 0, 0)); gd = ImageDraw.Draw(glow)
    c = (54 * u, 54 * u)
    arc(gd, c, 30 * u, 180, 360, int(7 * u), CYAN + (255,))
    glow = glow.filter(ImageFilter.GaussianBlur(5 * u))
    img = Image.new("RGBA", (n, n), (0, 0, 0, 0)); d = ImageDraw.Draw(img)
    if with_bg:
        d.rounded_rectangle([0, 0, n - 1, n - 1], radius=int(n * 0.22) if rounded else 0, fill=BG + (255,))
    img.alpha_composite(glow)
    d = ImageDraw.Draw(img)
    d.ellipse([c[0] - 34 * u, c[1] - 34 * u, c[0] + 34 * u, c[1] + 34 * u], fill=DISC + (255,))
    arc(d, c, 30 * u, 180, 360, int(5 * u), CYAN + (255,))
    arc(d, c, 22 * u, 0, 180, int(3 * u), ICE + (255,))
    for x in (38, 58):
        d.rounded_rectangle([x * u, 46 * u, (x + 12) * u, 58 * u], radius=3 * u, fill=WHITE + (255,))
    return img.resize((size, size), Image.LANCZOS)

def background(w, h):
    img = Image.new("RGB", (w, h), BG)
    px = Image.new("RGBA", (w, h), (0, 0, 0, 0)); d = ImageDraw.Draw(px)
    d.ellipse([w * 0.55, -h * 0.9, w * 1.25, h * 1.2], fill=CYAN + (40,))
    px = px.filter(ImageFilter.GaussianBlur(min(w, h) * 0.12))
    img.paste(px, (0, 0), px)
    return img

def banner(w, h, tagline_size):
    img = background(w, h).convert("RGBA")
    icon = orb(int(h * 0.74))
    pad = int(h * 0.16)
    img.alpha_composite(icon, (int(w * 0.09), (h - icon.height) // 2))
    d = ImageDraw.Draw(img)
    x = int(w * 0.09) + icon.width + pad
    big = font(int(h * 0.30))
    d.text((x, int(h * 0.17)), "Glide", font=big, fill=WHITE)
    d.text((x + 4, int(h * 0.17) + int(h * 0.42)), "Say “Hey Jarvis”. Your phone does the rest.", font=font(tagline_size), fill=ICE)
    return img.convert("RGB")

orb(512).save(f"{OUT}/logo.png")
orb(512, with_bg=False).save(f"{OUT}/logo-transparent.png")
banner(1280, 320, 30).save(f"{OUT}/banner.png")
banner(1280, 640, 44).save(f"{OUT}/social-preview.png")
print("wrote", sorted(os.listdir(OUT)))
