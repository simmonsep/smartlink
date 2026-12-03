#!/usr/bin/env python3
"""Lint the generated SVG charts: out-of-canvas elements, overflowing labels, overlapping text.

Crude but useful without a rasteriser: CJK glyphs count as ~1em wide, ASCII as ~0.55em.
"""
import pathlib
import re
import sys

ASSETS = pathlib.Path(__file__).parent


def estimate_width(text, size):
    width = 0.0
    for char in text:
        if ord(char) > 0x2E80:
            width += size * 1.0
        elif char.isupper() or char.isdigit():
            width += size * 0.62
        else:
            width += size * 0.52
    return width


def lint(path):
    svg = path.read_text(encoding="utf-8")
    width = float(re.search(r'viewBox="0 0 ([\d.]+) ([\d.]+)"', svg).group(1))
    height = float(re.search(r'viewBox="0 0 ([\d.]+) ([\d.]+)"', svg).group(2))
    problems, boxes = [], []

    for match in re.finditer(r'<text ([^>]*)>(.*?)</text>', svg):
        attrs, raw = match.group(1), match.group(2)
        x = float(re.search(r'\bx="([-\d.]+)"', attrs).group(1))
        y = float(re.search(r'\by="([-\d.]+)"', attrs).group(1))
        size = float(re.search(r'font-size="([\d.]+)"', attrs).group(1)) if "font-size" in attrs else 12
        anchor = (re.search(r'text-anchor="(\w+)"', attrs) or [None, "start"])[1]
        text = re.sub(r"<[^>]+>", "", raw)
        w = estimate_width(text, size)

        if anchor == "middle":
            x0, x1 = x - w / 2, x + w / 2
        elif anchor == "end":
            x0, x1 = x - w, x
        else:
            x0, x1 = x, x + w
        y0, y1 = y - size * 0.8, y + size * 0.25
        if "rotate(-90" in attrs:  # 竖直轴标题：旋转后占位宽高互换
            cx, cy = x, y
            x0, x1 = cx - size * 0.8, cx + size * 0.25
            y0, y1 = cy - w / 2, cy + w / 2

        if x0 < 0 or x1 > width or y1 > height or y0 < 0:
            problems.append(f"越界: {text[:30]!r} x[{x0:.0f},{x1:.0f}] y[{y0:.0f},{y1:.0f}] 画布 {width:.0f}x{height:.0f}")
        boxes.append((text, x0, y0, x1, y1))

    for i in range(len(boxes)):
        for j in range(i + 1, len(boxes)):
            t1, a0, b0, a1, b1 = boxes[i]
            t2, c0, d0, c1, d1 = boxes[j]
            if min(a1, c1) - max(a0, c0) > 2 and min(b1, d1) - max(b0, d0) > 2:
                problems.append(f"文字重叠: {t1[:22]!r} ↔ {t2[:22]!r}")

    for match in re.finditer(r'<circle cx="([-\d.]+)" cy="([-\d.]+)"', svg):
        cx, cy = float(match.group(1)), float(match.group(2))
        if not (0 <= cx <= width and 0 <= cy <= height):
            problems.append(f"数据点越界: ({cx:.0f},{cy:.0f})")

    print(f"== {path.name} == {width:.0f}x{height:.0f}，文字 {len(boxes)} 个")
    for item in problems:
        print("   !", item)
    if not problems:
        print("   OK：无越界、无重叠")


for name in ("hero.svg", "chart-throughput.svg", "chart-p99.svg", "chart-cache.svg"):
    lint(ASSETS / name)
