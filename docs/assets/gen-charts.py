#!/usr/bin/env python3
"""Generate the README charts from the recorded experiment data.

No plotting library: the three figures are hand-written SVG so that they render on GitHub without
any external dependency, and so that every number in them can be traced back to
docs/evidence/capacity-cloud-summary.txt and benchmarks/RESULTS.md.

    python docs/assets/gen-charts.py
"""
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


def head(width, height, title, desc):
    return (
        f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {width} {height}" width="{width}" '
        f'height="{height}" role="img" aria-label="{title}">\n'
        f"<title>{title}</title>\n<desc>{desc}</desc>\n"
        f'<rect width="{width}" height="{height}" fill="#ffffff"/>\n'
    )


def throughput_chart():
    w, h = 720, 320
    left, right, top, bottom = 72, 660, 40, 250
    ymax = 7000
    parts = [head(w, h, "Throughput versus concurrency",
                  "Two rate limiter implementations at 20 to 400 concurrent requests on 8 vCPU.")]

    def x(i):
        return left + i * (right - left) / 4

    def y(v):
        return bottom - v / ymax * (bottom - top)

    # grid + y labels
    for v in range(0, ymax + 1, 1000):
        parts.append(f'<line x1="{left}" y1="{y(v):.1f}" x2="{right}" y2="{y(v):.1f}" stroke="{GRID}" stroke-width="1"/>')
        parts.append(f'<text x="{left - 10}" y="{y(v) + 4:.1f}" text-anchor="end" font-size="11" fill="{MUTED}" {FONT}>{v:,}</text>')

    # client ceiling
    parts.append(f'<line x1="{left}" y1="{y(CLIENT_CEILING):.1f}" x2="{right}" y2="{y(CLIENT_CEILING):.1f}" '
                 f'stroke="{SLATE}" stroke-width="1" stroke-dasharray="5 4"/>')
    parts.append(f'<text x="{left + 6}" y="{y(CLIENT_CEILING) - 8:.1f}" font-size="11" fill="{MUTED}" {FONT}>'
                 f'load generator ceiling ≈ 6,600 req/s</text>')

    for values, color, label in ((CAS_QPS, SLATE, "Token bucket (CAS)"), (LUA_QPS, BLUE, "Atomic Lua fixed window")):
        points = " ".join(f"{x(i):.1f},{y(v):.1f}" for i, v in enumerate(values))
        parts.append(f'<polyline points="{points}" fill="none" stroke="{color}" stroke-width="2.5" stroke-linejoin="round"/>')
        for i, v in enumerate(values):
            parts.append(f'<circle cx="{x(i):.1f}" cy="{y(v):.1f}" r="4" fill="#ffffff" stroke="{color}" stroke-width="2.5"/>')

    parts.append(f'<text x="{x(4) - 6:.1f}" y="{y(LUA_QPS[-1]) - 12:.1f}" text-anchor="end" font-size="13" font-weight="600" fill="{BLUE}" {FONT}>5,734</text>')
    parts.append(f'<text x="{x(4) - 12:.1f}" y="{y(CAS_QPS[-1]) - 10:.1f}" text-anchor="end" font-size="13" font-weight="600" fill="{MUTED}" {FONT}>392</text>')

    for i, t in enumerate(THREADS):
        parts.append(f'<text x="{x(i):.1f}" y="{bottom + 20}" text-anchor="middle" font-size="12" fill="{MUTED}" {FONT}>{t}</text>')
    parts.append(f'<text x="{(left + right) / 2}" y="{bottom + 44}" text-anchor="middle" font-size="12" fill="{MUTED}" {FONT}>concurrent requests</text>')
    parts.append(f'<text x="18" y="{(top + bottom) / 2}" text-anchor="middle" font-size="12" fill="{MUTED}" '
                 f'transform="rotate(-90 18 {(top + bottom) / 2})" {FONT}>requests / second</text>')

    # legend
    parts.append(f'<rect x="{left}" y="8" width="12" height="3" fill="{SLATE}"/>')
    parts.append(f'<text x="{left + 18}" y="14" font-size="12" fill="{INK}" {FONT}>Token bucket (CAS retries)</text>')
    parts.append(f'<rect x="{left + 210}" y="8" width="12" height="3" fill="{BLUE}"/>')
    parts.append(f'<text x="{left + 228}" y="14" font-size="12" fill="{INK}" {FONT}>Atomic Lua fixed window</text>')
    parts.append("</svg>\n")
    (OUT / "chart-throughput.svg").write_text("".join(parts), encoding="utf-8")


def latency_chart():
    """P99 on a log axis: the interesting part is two orders of magnitude."""
    import math

    w, h = 720, 300
    left, right, top, bottom = 72, 660, 44, 232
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
        parts.append(f'<text x="{left - 10}" y="{y(v) + 4:.1f}" text-anchor="end" font-size="11" fill="{MUTED}" {FONT}>{v:,} ms</text>')

    for values, color in ((CAS_P99, SLATE), (LUA_P99, BLUE)):
        points = " ".join(f"{x(i):.1f},{y(v):.1f}" for i, v in enumerate(values))
        parts.append(f'<polyline points="{points}" fill="none" stroke="{color}" stroke-width="2.5" stroke-linejoin="round"/>')
        for i, v in enumerate(values):
            parts.append(f'<circle cx="{x(i):.1f}" cy="{y(v):.1f}" r="4" fill="#ffffff" stroke="{color}" stroke-width="2.5"/>')

    parts.append(f'<text x="{x(4) - 6:.1f}" y="{y(CAS_P99[-1]) - 10:.1f}" text-anchor="end" font-size="13" font-weight="600" fill="{MUTED}" {FONT}>2,998 ms</text>')
    parts.append(f'<text x="{x(4) - 6:.1f}" y="{y(LUA_P99[-1]) + 18:.1f}" text-anchor="end" font-size="13" font-weight="600" fill="{BLUE}" {FONT}>123 ms</text>')

    for i, t in enumerate(THREADS):
        parts.append(f'<text x="{x(i):.1f}" y="{bottom + 20}" text-anchor="middle" font-size="12" fill="{MUTED}" {FONT}>{t}</text>')
    parts.append(f'<text x="{(left + right) / 2}" y="{bottom + 44}" text-anchor="middle" font-size="12" fill="{MUTED}" {FONT}>concurrent requests</text>')

    parts.append(f'<rect x="{left}" y="12" width="12" height="3" fill="{SLATE}"/>')
    parts.append(f'<text x="{left + 18}" y="18" font-size="12" fill="{INK}" {FONT}>Token bucket (CAS retries)</text>')
    parts.append(f'<rect x="{left + 210}" y="12" width="12" height="3" fill="{BLUE}"/>')
    parts.append(f'<text x="{left + 228}" y="18" font-size="12" fill="{INK}" {FONT}>Atomic Lua fixed window</text>')
    parts.append("</svg>\n")
    (OUT / "chart-p99.svg").write_text("".join(parts), encoding="utf-8")


def cache_chart():
    """Two small panels: database lookups for missing codes, and refills on a cold burst."""
    w, h = 720, 220
    parts = [head(w, h, "Cache protection: before and after",
                  "Database lookups for missing codes drop from 88,916 to 0; refills on a cold burst drop from 15 to 1.")]

    panels = [
        ("Missing short codes (10 threads, 30 s)", 88916, 0, "88,916", "0", "DB queries"),
        ("Cold burst on a hot code (30 threads, 2 s)", 15, 1, "15", "1", "DB refills"),
    ]
    for index, (title, before, after, before_label, after_label, unit) in enumerate(panels):
        ox = 24 + index * 360
        base_y = 158
        parts.append(f'<text x="{ox}" y="34" font-size="13" font-weight="600" fill="{INK}" {FONT}>{title}</text>')
        # bars: fixed max width per panel, heights scaled by value
        max_h = 96
        top_before = before if before else 1
        height_before = max_h * (before / top_before) if before else 4
        height_after = max_h * (after / top_before) if before else 4
        for offset, height, color, label in ((0, height_before, SLATE, f"before {before_label}"),
                                             (150, max(height_after, 3), BLUE, f"after {after_label}")):
            bx = ox + offset
            parts.append(f'<rect x="{bx}" y="{base_y - height:.1f}" width="86" height="{height:.1f}" rx="3" fill="{color}"/>')
            parts.append(f'<text x="{bx + 43}" y="{base_y - height - 8:.1f}" text-anchor="middle" font-size="12" '
                         f'font-weight="600" fill="{INK}" {FONT}>{before_label if offset == 0 else after_label}</text>')
            parts.append(f'<text x="{bx + 43}" y="{base_y + 18}" text-anchor="middle" font-size="11" fill="{MUTED}" {FONT}>'
                         f'{"baseline" if offset == 0 else "with protection"}</text>')
        parts.append(f'<line x1="{ox}" y1="{base_y}" x2="{ox + 240}" y2="{base_y}" stroke="{GRID}" stroke-width="1"/>')
        parts.append(f'<text x="{ox}" y="202" font-size="11" fill="{MUTED}" {FONT}>{unit} per run</text>')

    parts.append("</svg>\n")
    (OUT / "chart-cache.svg").write_text("".join(parts), encoding="utf-8")


throughput_chart()
latency_chart()
cache_chart()
for name in ("chart-throughput.svg", "chart-p99.svg", "chart-cache.svg"):
    path = OUT / name
    print(f"{name}: {path.stat().st_size / 1024:.1f} KB")
