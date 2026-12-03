#!/usr/bin/env python3
"""Generate the README figures: an animated hero banner and three charts.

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


def hero():
    """Animated banner: a request crosses the redirect path while one event rides the async lane."""
    w, h, cycle = 900, 340, 4.0
    parts = [
        f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {w} {h}" width="{w}" height="{h}" role="img" '
        f'aria-label="SmartLink: redirect path and asynchronous analytics">',
        "<title>SmartLink</title>",
        "<desc>A request travels from the browser through the redirect service and on to the target "
        "site, while one access event flows to a queue, Kafka and the database.</desc>",
        f'<rect width="{w}" height="{h}" rx="18" fill="#0b1220"/>',
    ]

    for gx in range(0, w, 36):
        parts.append(f'<line x1="{gx}" y1="0" x2="{gx}" y2="{h}" stroke="#ffffff" stroke-opacity="0.03"/>')
    for gy in range(0, h, 36):
        parts.append(f'<line x1="0" y1="{gy}" x2="{w}" y2="{gy}" stroke="#ffffff" stroke-opacity="0.03"/>')

    parts.append('<defs><radialGradient id="glow" cx="50%" cy="50%" r="50%">'
                 '<stop offset="0%" stop-color="#2563eb" stop-opacity="0.28"/>'
                 '<stop offset="100%" stop-color="#2563eb" stop-opacity="0"/></radialGradient></defs>')
    parts.append('<ellipse cx="600" cy="150" rx="300" ry="120" fill="url(#glow)"/>')

    parts.append(f'<text x="48" y="112" font-size="46" font-weight="700" fill="#f8fafc" '
                 f'letter-spacing="-0.5" {FONT}>SmartLink</text>')
    parts.append(f'<text x="48" y="146" font-size="15" fill="#94a3b8" {FONT}>'
                 f'URL shortener · measured, not claimed</text>')

    chips = [("5,734", "req/s"), ("88,916 → 0", "DB lookups"), ("112", "tests"), ("0", "lost events")]
    cx = 48
    for value, label in chips:
        width = 26 + len(value) * 7.4 + len(label) * 6.0
        parts.append(f'<rect x="{cx:.0f}" y="176" width="{width:.0f}" height="46" rx="10" fill="#ffffff" '
                     f'fill-opacity="0.05" stroke="#ffffff" stroke-opacity="0.10"/>')
        parts.append(f'<text x="{cx + 13:.0f}" y="197" font-size="15" font-weight="600" fill="#e2e8f0" {FONT}>{value}</text>')
        parts.append(f'<text x="{cx + 13:.0f}" y="213" font-size="11" fill="#7c8ba1" {FONT}>{label}</text>')
        cx += width + 10

    parts.append(f'<text x="48" y="268" font-size="12" fill="#64748b" {FONT}>'
                 f'bloom filter · single-flight lock · switchable rate limiting · Kafka pipeline</text>')
    parts.append(f'<text x="48" y="290" font-size="12" fill="#475569" {FONT}>'
                 f'evidence-grounded AI reports over MCP</text>')

    box_fill, box_stroke, label = "#111c31", "#27405f", "#dbe4f0"
    for x, y, bw, bh, text in ((318, 96, 92, 44, "Browser"), (462, 96, 132, 44, "SmartLink"), (646, 96, 92, 44, "Target")):
        parts.append(f'<rect x="{x}" y="{y}" width="{bw}" height="{bh}" rx="10" fill="{box_fill}" '
                     f'stroke="{box_stroke}" stroke-width="1"/>')
        parts.append(f'<text x="{x + bw / 2}" y="{y + bh / 2 + 5}" text-anchor="middle" font-size="13" '
                     f'font-weight="500" fill="{label}" {FONT}>{text}</text>')

    parts.append('<line x1="410" y1="118" x2="462" y2="118" stroke="#3b5a86" stroke-width="1.5"/>')
    parts.append('<line x1="594" y1="118" x2="646" y2="118" stroke="#3b5a86" stroke-width="1.5"/>')
    parts.append('<text x="594" y="84" text-anchor="middle" font-size="11" fill="#5b7ba8" '
                 f'{FONT}>302<animate attributeName="fill" values="#5b7ba8;#34d399;#5b7ba8" '
                 'keyTimes="0;0.28;0.4" dur="4s" repeatCount="indefinite"/></text>')

    parts.append(
        '<circle cy="118" r="5" fill="#60a5fa">'
        '<animate attributeName="cx" values="418;418;456;456;456" keyTimes="0;0.02;0.2;0.22;1" '
        f'dur="{cycle}s" repeatCount="indefinite"/>'
        '<animate attributeName="opacity" values="0;1;1;0;0" keyTimes="0;0.02;0.18;0.21;1" '
        f'dur="{cycle}s" repeatCount="indefinite"/>'
        '</circle>')

    parts.append(
        '<circle cy="118" r="5" fill="#34d399">'
        '<animate attributeName="cx" values="602;602;640;640;640" keyTimes="0;0.33;0.5;0.52;1" '
        f'dur="{cycle}s" repeatCount="indefinite"/>'
        '<animate attributeName="opacity" values="0;0;1;1;0;0" keyTimes="0;0.33;0.36;0.48;0.51;1" '
        f'dur="{cycle}s" repeatCount="indefinite"/>'
        '</circle>')

    lane_y = 236
    parts.append(f'<text x="534" y="176" font-size="10.5" fill="#64748b" {FONT}>async</text>')
    parts.append(f'<path d="M528 140 L528 {lane_y - 26}" stroke="#3b5a86" stroke-width="1.5" '
                 f'stroke-dasharray="4 4" fill="none"/>')

    for x, y, bw, bh, text in ((318, 218, 96, 40, "Queue"), (446, 218, 96, 40, "Kafka"), (574, 218, 116, 40, "Postgres")):
        parts.append(f'<rect x="{x}" y="{y}" width="{bw}" height="{bh}" rx="10" fill="{box_fill}" '
                     f'stroke="{box_stroke}" stroke-width="1"/>')
        parts.append(f'<text x="{x + bw / 2}" y="{y + bh / 2 + 5}" text-anchor="middle" font-size="12.5" '
                     f'fill="#b6c4d8" {FONT}>{text}</text>')

    parts.append('<line x1="414" y1="238" x2="446" y2="238" stroke="#3b5a86" stroke-width="1.5" stroke-dasharray="4 3"/>')
    parts.append('<line x1="542" y1="238" x2="574" y2="238" stroke="#3b5a86" stroke-width="1.5" stroke-dasharray="4 3"/>')

    parts.append(
        '<circle cy="238" r="4.5" fill="#fbbf24">'
        '<animate attributeName="cx" values="342;342;410;446;542;574;690;690" '
        'keyTimes="0;0.28;0.4;0.44;0.56;0.6;0.74;1" '
        f'dur="{cycle}s" repeatCount="indefinite"/>'
        '<animate attributeName="opacity" values="0;0;1;1;1;1;0;0" keyTimes="0;0.28;0.31;0.6;0.66;0.72;0.76;1" '
        f'dur="{cycle}s" repeatCount="indefinite"/>'
        '</circle>')

    parts.append(
        '<text x="700" y="238" font-size="14" font-weight="700" fill="#fbbf24">+1'
        '<animate attributeName="opacity" values="0;0;1;1;0;0" keyTimes="0;0.74;0.78;0.86;0.9;1" '
        f'dur="{cycle}s" repeatCount="indefinite"/></text>')

    parts.append("</svg>\n")
    (OUT / "hero.svg").write_text("".join(parts), encoding="utf-8")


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


hero()
throughput_chart()
latency_chart()
cache_chart()
for name in ("hero.svg", "chart-throughput.svg", "chart-p99.svg", "chart-cache.svg"):
    path = OUT / name
    print(f"{name}: {path.stat().st_size / 1024:.1f} KB")
