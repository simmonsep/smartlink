#!/usr/bin/env python3
"""Generate the README charts.

Everything is hand-written SVG with SMIL animation. Two reasons: GitHub renders `<img src="*.svg">`
natively (scripts are blocked, declarative animation is not), and every number here can be traced to
docs/evidence/capacity-cloud-summary.txt or benchmarks/RESULTS.md instead of being drawn by hand.

Every animated element carries its **final** state in the static attributes and animates from zero, so
an environment that ignores SMIL still shows the finished picture.

    python docs/assets/gen-figures.py
"""
import math
import pathlib

OUT = pathlib.Path(__file__).parent

THREADS = [20, 50, 100, 200, 400]
CAS_QPS = [2358, 1399, 776, 427, 392]
LUA_QPS = [3726, 5231, 5569, 5727, 5734]
CAS_P99 = [33, 162, 597, 2338, 2998]
LUA_P99 = [15, 23, 40, 75, 123]
CLIENT_CEILING = 6600

INK = "#1f2937"
MUTED = "#64748b"
GRID = "#e2e8f0"
BLUE = "#2563eb"
SLATE = "#94a3b8"
FONT = "font-family=\"-apple-system, BlinkMacSystemFont, 'Segoe UI', Helvetica, Arial, sans-serif\""


def head(width, height, title, desc, background="#ffffff"):
    return (
        f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {width} {height}" width="{width}" '
        f'height="{height}" role="img" aria-label="{title}">\n'
        f"<title>{title}</title>\n<desc>{desc}</desc>\n"
        f'<rect width="{width}" height="{height}" fill="{background}"/>\n'
    )


def throughput_chart():
    w, h = 720, 330
    left, right, top, bottom = 74, 656, 52, 262
    ymax = 7000
    parts = [head(w, h, "Throughput versus concurrency",
                  "Two rate limiter implementations at 20 to 400 concurrent requests on 8 vCPU.")]

    def x(i):
        return left + i * (right - left) / 4

    def y(v):
        return bottom - v / ymax * (bottom - top)

    for v in range(0, ymax + 1, 1000):
        parts.append(f'<line x1="{left}" y1="{y(v):.1f}" x2="{right}" y2="{y(v):.1f}" stroke="{GRID}" stroke-width="1"/>')
        parts.append(f'<text x="{left - 12}" y="{y(v) + 4:.1f}" text-anchor="end" font-size="11" fill="{MUTED}" {FONT}>{v:,}</text>')

    parts.append(f'<line x1="{left}" y1="{y(CLIENT_CEILING):.1f}" x2="{right}" y2="{y(CLIENT_CEILING):.1f}" '
                 f'stroke="{SLATE}" stroke-width="1" stroke-dasharray="5 4"/>')
    parts.append(f'<text x="{left + 6}" y="{y(CLIENT_CEILING) - 8:.1f}" font-size="11" fill="{MUTED}" {FONT}>'
                 f'load generator ceiling ≈ 6,600 req/s</text>')

    for values, color in ((CAS_QPS, SLATE), (LUA_QPS, BLUE)):
        points = " ".join(f"{x(i):.1f},{y(v):.1f}" for i, v in enumerate(values))
        parts.append(f'<polyline points="{points}" fill="none" stroke="{color}" stroke-width="2.5" '
                     f'stroke-linejoin="round" pathLength="1" stroke-dasharray="1">'
                     '<animate attributeName="stroke-dashoffset" from="1" to="0" dur="1.6s" fill="freeze"/></polyline>')
        for i, v in enumerate(values):
            parts.append(f'<circle cx="{x(i):.1f}" cy="{y(v):.1f}" r="4" fill="#ffffff" stroke="{color}" stroke-width="2.5">'
                         f'<animate attributeName="opacity" from="0" to="1" begin="{0.4 + i * 0.22:.2f}s" dur="0.35s" fill="freeze"/></circle>')

    parts.append(f'<text x="{x(4) - 8:.1f}" y="{y(LUA_QPS[-1]) - 12:.1f}" text-anchor="end" font-size="13" font-weight="600" fill="{BLUE}" {FONT}>5,734</text>')
    parts.append(f'<text x="{x(4) - 12:.1f}" y="{y(CAS_QPS[-1]) - 10:.1f}" text-anchor="end" font-size="13" font-weight="600" fill="{MUTED}" {FONT}>392</text>')

    for i, t in enumerate(THREADS):
        parts.append(f'<text x="{x(i):.1f}" y="{bottom + 22}" text-anchor="middle" font-size="12" fill="{MUTED}" {FONT}>{t}</text>')
    parts.append(f'<text x="{(left + right) / 2}" y="{bottom + 46}" text-anchor="middle" font-size="12" fill="{MUTED}" {FONT}>concurrent requests</text>')
    parts.append(f'<text x="20" y="{(top + bottom) / 2}" text-anchor="middle" font-size="12" fill="{MUTED}" '
                 f'transform="rotate(-90 20 {(top + bottom) / 2})" {FONT}>requests / second</text>')

    parts.append(f'<rect x="{left}" y="20" width="14" height="3" fill="{SLATE}"/>')
    parts.append(f'<text x="{left + 20}" y="26" font-size="12" fill="{INK}" {FONT}>Token bucket (CAS retries)</text>')
    parts.append(f'<rect x="{left + 214}" y="20" width="14" height="3" fill="{BLUE}"/>')
    parts.append(f'<text x="{left + 234}" y="26" font-size="12" fill="{INK}" {FONT}>Atomic Lua fixed window</text>')
    parts.append("</svg>\n")
    (OUT / "chart-throughput.svg").write_text("".join(parts), encoding="utf-8")


def latency_chart():
    w, h = 720, 310
    left, right, top, bottom = 74, 656, 56, 244
    lo, hi = 10.0, 4000.0
    parts = [head(w, h, "P99 latency versus concurrency",
                  "99th percentile response time for the two rate limiter implementations, log scale.")]

    def x(i):
        return left + i * (right - left) / 4

    def y(v):
        ratio = (math.log10(v) - math.log10(lo)) / (math.log10(hi) - math.log10(lo))
        return bottom - ratio * (bottom - top)

    for v in (10, 100, 1000):
        parts.append(f'<line x1="{left}" y1="{y(v):.1f}" x2="{right}" y2="{y(v):.1f}" stroke="{GRID}" stroke-width="1"/>')
        parts.append(f'<text x="{left - 12}" y="{y(v) + 4:.1f}" text-anchor="end" font-size="11" fill="{MUTED}" {FONT}>{v:,} ms</text>')

    for values, color in ((CAS_P99, SLATE), (LUA_P99, BLUE)):
        points = " ".join(f"{x(i):.1f},{y(v):.1f}" for i, v in enumerate(values))
        parts.append(f'<polyline points="{points}" fill="none" stroke="{color}" stroke-width="2.5" '
                     f'stroke-linejoin="round" pathLength="1" stroke-dasharray="1">'
                     '<animate attributeName="stroke-dashoffset" from="1" to="0" dur="1.6s" fill="freeze"/></polyline>')
        for i, v in enumerate(values):
            parts.append(f'<circle cx="{x(i):.1f}" cy="{y(v):.1f}" r="4" fill="#ffffff" stroke="{color}" stroke-width="2.5">'
                         f'<animate attributeName="opacity" from="0" to="1" begin="{0.4 + i * 0.22:.2f}s" dur="0.35s" fill="freeze"/></circle>')

    parts.append(f'<text x="{x(4) - 8:.1f}" y="{y(CAS_P99[-1]) - 10:.1f}" text-anchor="end" font-size="13" font-weight="600" fill="{MUTED}" {FONT}>2,998 ms</text>')
    parts.append(f'<text x="{x(4) - 8:.1f}" y="{y(LUA_P99[-1]) + 20:.1f}" text-anchor="end" font-size="13" font-weight="600" fill="{BLUE}" {FONT}>123 ms</text>')

    for i, t in enumerate(THREADS):
        parts.append(f'<text x="{x(i):.1f}" y="{bottom + 22}" text-anchor="middle" font-size="12" fill="{MUTED}" {FONT}>{t}</text>')
    parts.append(f'<text x="{(left + right) / 2}" y="{bottom + 46}" text-anchor="middle" font-size="12" fill="{MUTED}" {FONT}>concurrent requests</text>')

    parts.append(f'<rect x="{left}" y="22" width="14" height="3" fill="{SLATE}"/>')
    parts.append(f'<text x="{left + 20}" y="28" font-size="12" fill="{INK}" {FONT}>Token bucket (CAS retries)</text>')
    parts.append(f'<rect x="{left + 214}" y="22" width="14" height="3" fill="{BLUE}"/>')
    parts.append(f'<text x="{left + 234}" y="28" font-size="12" fill="{INK}" {FONT}>Atomic Lua fixed window</text>')
    parts.append("</svg>\n")
    (OUT / "chart-p99.svg").write_text("".join(parts), encoding="utf-8")


def cache_chart():
    w, h = 720, 230
    parts = [head(w, h, "Cache protection: before and after",
                  "Database lookups for missing codes drop from 88,916 to 0; refills on a cold burst drop from 15 to 1.")]

    panels = [
        ("Missing short codes", "10 threads, 30 s", 88916, 0, "88,916", "0", "DB queries per run"),
        ("Cold burst on a hot code", "30 threads, 2 s", 15, 1, "15", "1", "DB refills per run"),
    ]
    for index, (title, sub, before, after, before_label, after_label, unit) in enumerate(panels):
        ox = 26 + index * 356
        base_y = 172
        parts.append(f'<text x="{ox}" y="30" font-size="13" font-weight="600" fill="{INK}" {FONT}>{title}</text>')
        parts.append(f'<text x="{ox}" y="48" font-size="11" fill="{MUTED}" {FONT}>{sub}</text>')
        for offset, value, color, label, caption in (
            (0, before, SLATE, before_label, "baseline"),
            (140, after, BLUE, after_label, "with protection"),
        ):
            max_h = 92
            height = max(max_h * (value / before) if before else max_h, 3)
            bx = ox + offset
            parts.append(f'<rect x="{bx}" y="{base_y - height:.1f}" width="92" height="{height:.1f}" rx="4" fill="{color}">'
                         f'<animate attributeName="height" from="0" to="{height:.1f}" dur="0.9s" fill="freeze"/>'
                         f'<animate attributeName="y" from="{base_y}" to="{base_y - height:.1f}" dur="0.9s" fill="freeze"/>'
                         '</rect>')
            parts.append(f'<text x="{bx + 46}" y="{base_y - height - 9:.1f}" text-anchor="middle" font-size="13" '
                         f'font-weight="600" fill="{INK}" {FONT}>{label}</text>')
            parts.append(f'<text x="{bx + 46}" y="{base_y + 18}" text-anchor="middle" font-size="11" fill="{MUTED}" {FONT}>{caption}</text>')
        parts.append(f'<line x1="{ox}" y1="{base_y}" x2="{ox + 250}" y2="{base_y}" stroke="{GRID}" stroke-width="1"/>')
        parts.append(f'<text x="{ox}" y="212" font-size="11" fill="{MUTED}" {FONT}>{unit}</text>')

    parts.append("</svg>\n")
    (OUT / "chart-cache.svg").write_text("".join(parts), encoding="utf-8")


throughput_chart()
latency_chart()
cache_chart()
for name in ("chart-throughput.svg", "chart-p99.svg", "chart-cache.svg"):
    path = OUT / name
    print(f"{name}: {path.stat().st_size / 1024:.1f} KB")
