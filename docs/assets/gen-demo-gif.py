#!/usr/bin/env python3
"""Render docs/assets/demo.gif from docs/assets/demo-session.txt.

The session file is the source of truth: it is a real `scripts/demo.sh` run, so the text can be
reviewed and diffed in the repository, and the GIF can be regenerated after any change to the script
without re-recording. ASCII uses a monospaced font, CJK falls back to a system CJK font, and lines wrap
by rendered width so nothing runs past the canvas.

    python docs/assets/gen-demo-gif.py
"""
import pathlib
import re

from PIL import Image, ImageDraw, ImageFont

HERE = pathlib.Path(__file__).parent
SESSION = HERE / "demo-session.txt"
OUTPUT = HERE / "demo.gif"

WIDTH = 1000
PAD_X, PAD_Y = 26, 22
LINE_HEIGHT = 23
FONT_SIZE = 14

BG = "#0b0f17"
FG = "#c9d1d9"
DIM = "#6e7681"
BLUE = "#79b8ff"
GREEN = "#7ee787"
RED = "#f97583"
PURPLE = "#d2a8ff"
AMBER = "#e3b341"

MONO_CANDIDATES = (
    r"C:\Windows\Fonts\consola.ttf",
    r"C:\Windows\Fonts\CascadiaMono.ttf",
    r"C:\Windows\Fonts\lucon.ttf",
)
CJK_CANDIDATES = (
    r"C:\Windows\Fonts\msyh.ttc",
    r"C:\Windows\Fonts\simhei.ttf",
    r"C:\Windows\Fonts\simsun.ttc",
)

CODE_LINE = re.compile(r"^(?:\d{3}\s+)+$")


def load_fonts():
    mono = ImageFont.load_default()
    mono_name = "default"
    for candidate in MONO_CANDIDATES:
        if pathlib.Path(candidate).exists():
            mono = ImageFont.truetype(candidate, FONT_SIZE)
            mono_name = pathlib.Path(candidate).name
            break
    cjk = mono
    for candidate in CJK_CANDIDATES:
        if pathlib.Path(candidate).exists():
            cjk = ImageFont.truetype(candidate, FONT_SIZE)
            break
    return mono, cjk, mono_name


def is_wide(char):
    return ord(char) > 0x2E7F


def measure(text, mono, cjk):
    return sum((cjk if is_wide(char) else mono).getlength(char) for char in text)


def draw_text(draw, x, y, text, mono, cjk, colour):
    cursor = x
    for char in text:
        font = cjk if is_wide(char) else mono
        draw.text((cursor, y), char, font=font, fill=colour)
        cursor += font.getlength(char)
    return cursor


def colour_for(line):
    text = line.strip()
    if text.startswith("----"):
        return PURPLE
    if text.startswith("HTTP/1.1 302"):
        return GREEN
    if "-> 200" in text or "-> 201" in text:
        return GREEN
    if "-> 404" in text or "-> 410" in text:
        return AMBER
    if text.startswith(("waiting", '{"status"')):
        return DIM
    if text.startswith(("status=", "token:")):
        return BLUE
    return FG


def wrap_pixels(text, mono, cjk, limit):
    out, current = [], ""
    for char in text:
        candidate = current + char
        if measure(candidate, mono, cjk) > limit and current:
            out.append(current)
            current = "  " + char
        else:
            current = candidate
    out.append(current)
    return out or [""]


def build_lines(mono, cjk):
    lines = []
    for raw in SESSION.read_text(encoding="utf-8").splitlines():
        if raw.startswith("#"):
            continue
        if not raw.strip():
            lines.append(("", FG))
            continue
        for part in wrap_pixels(raw, mono, cjk, WIDTH - 2 * PAD_X):
            lines.append((part, colour_for(part)))
    return lines


def draw_codes(draw, x, y, text, mono):
    for token in text.split(" "):
        if not token:
            x += mono.getlength(" ")
            continue
        colour = GREEN if token.startswith("2") else RED if token.startswith("4") else FG
        draw.text((x, y), token, font=mono, fill=colour)
        x += mono.getlength(token + " ")


def render_frame(lines, visible, mono, cjk, height):
    image = Image.new("RGB", (WIDTH, height), BG)
    draw = ImageDraw.Draw(image)
    y = PAD_Y
    for index in range(visible):
        text, colour = lines[index]
        if CODE_LINE.match(text.strip()):
            draw_codes(draw, PAD_X, y, text.strip(), mono)
        else:
            draw_text(draw, PAD_X, y, text, mono, cjk, colour)
        y += LINE_HEIGHT
    if visible and y - LINE_HEIGHT + 4 < height:
        last = lines[visible - 1][0]
        offset = PAD_X + int(measure(last, mono, cjk)) + 3
        draw.rectangle([offset, y - LINE_HEIGHT + 4, offset + 8, y - 6], fill=FG)
    return image


def main():
    mono, cjk, font_name = load_fonts()
    lines = build_lines(mono, cjk)
    height = PAD_Y * 2 + len(lines) * LINE_HEIGHT + 10

    steps, visible = [], 1
    while visible < len(lines):
        steps.append(visible)
        visible += 2 if visible < len(lines) * 0.55 else 3
    steps.append(len(lines))

    frames = [render_frame(lines, count, mono, cjk, height) for count in steps]
    durations = [230] * len(frames)
    durations[-2] = 900
    durations[-1] = 3000

    frames[0].save(OUTPUT, save_all=True, append_images=frames[1:], duration=durations, loop=0, optimize=True)
    print(f"{OUTPUT.name}: {len(frames)} 帧, {WIDTH}x{height}, {OUTPUT.stat().st_size / 1024:.0f} KB, 字体 {font_name}")


if __name__ == "__main__":
    main()
