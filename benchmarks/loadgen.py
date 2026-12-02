#!/usr/bin/env python3
"""Portable load generator for the SmartLink redirect path (standard library only).

Used when the load generator must run on a second machine so that the client-side concurrency
ceiling no longer limits the measurement. The output is the same JMeter-compatible CSV as
``LoadRunner.java`` produces, and the counter deltas are read from the server's Prometheus
endpoint, so both machines produce interchangeable artefacts.

    python loadgen.py <url> <threads> <durationSeconds> <warmupSeconds> <outFile> <label> [expected] [metricsUrl]

Example on the second machine:

    python loadgen.py http://10.17.152.23:18083/smartdemo 100 60 15 hot-warm-remote.jtl hot-warm-remote 302 \\
        http://10.17.152.23:18083/actuator/prometheus
"""

import csv
import http.client
import json
import statistics
import sys
import threading
import time
import urllib.parse
import urllib.request
from collections import Counter


def counter_value(metrics_url, name, tag):
    if not metrics_url:
        return 0
    try:
        with urllib.request.urlopen(metrics_url, timeout=10) as response:
            body = response.read().decode("utf-8", "replace")
    except Exception:
        return 0
    total = 0
    for line in body.splitlines():
        if line.startswith(name) and tag in line:
            try:
                total += float(line.rsplit(" ", 1)[1])
            except ValueError:
                pass
    return total


def snapshot(metrics_url):
    if not metrics_url:
        return (0, 0, 0, 0)
    return (
        counter_value(metrics_url, "urlshortener_db_lookups_total", 'result="found"'),
        counter_value(metrics_url, "urlshortener_db_lookups_total", 'result="not_found"'),
        counter_value(metrics_url, "urlshortener_cache_requests_total", 'result="miss"'),
        counter_value(metrics_url, "urlshortener_bloom_lookups_total", 'result="blocked"'),
    )


def run(host, port, path, threads, seconds, samples, expected):
    stop_at = time.monotonic() + seconds
    lock = threading.Lock()

    def worker(index):
        local = []
        connection = None
        while time.monotonic() < stop_at:
            start = time.perf_counter()
            status = -1
            try:
                if connection is None:
                    connection = http.client.HTTPConnection(host, port, timeout=10)
                connection.request("GET", path, headers={"User-Agent": "smartlink-benchmark", "Connection": "keep-alive"})
                response = connection.getresponse()
                response.read()
                status = response.status
            except Exception:
                if connection is not None:
                    try:
                        connection.close()
                    except Exception:
                        pass
                connection = None
            elapsed_ms = (time.perf_counter() - start) * 1000.0
            local.append((start, elapsed_ms, status, index))
        if connection is not None:
            try:
                connection.close()
            except Exception:
                pass
        with lock:
            samples.extend(local)

    workers = []
    for i in range(threads):
        thread = threading.Thread(target=worker, args=(i,), daemon=True)
        thread.start()
        workers.append(thread)
    for thread in workers:
        thread.join(seconds + 15)


def percentile(values, fraction):
    if not values:
        return 0
    ordered = sorted(values)
    index = max(0, min(len(ordered) - 1, int(round(fraction * len(ordered) + 0.5)) - 1))
    return ordered[index]


def main():
    if len(sys.argv) < 7:
        print(__doc__)
        return 1
    url = sys.argv[1]
    threads = int(sys.argv[2])
    duration = int(sys.argv[3])
    warmup = int(sys.argv[4])
    out_file = sys.argv[5]
    label = sys.argv[6]
    expected = int(sys.argv[7]) if len(sys.argv) > 7 else 302
    metrics_url = sys.argv[8] if len(sys.argv) > 8 else None

    parsed = urllib.parse.urlparse(url)
    host = parsed.hostname
    port = parsed.port or 80
    path = parsed.path or "/"

    if warmup > 0:
        warm = []
        print(f"warmup {warmup}s @ {threads} threads", flush=True)
        run(host, port, path, threads, warmup, warm, expected)

    before = snapshot(metrics_url)
    samples = []
    started = time.time()
    run(host, port, path, threads, duration, samples, expected)
    elapsed = time.time() - started
    after = snapshot(metrics_url)

    latencies = [sample[1] for sample in samples]
    statuses = Counter(sample[2] for sample in samples)
    errors = sum(count for status, count in statuses.items() if status != expected)
    throughput = len(samples) / elapsed if elapsed else 0

    with open(out_file, "w", newline="", encoding="utf-8") as handle:
        writer = csv.writer(handle)
        writer.writerow([
            "timeStamp", "elapsed", "label", "responseCode", "responseMessage", "threadName",
            "dataType", "success", "failureMessage", "bytes", "sentBytes", "grpThreads",
            "allThreads", "URL", "Latency", "IdleTime", "Connect",
        ])
        for start, elapsed_ms, status, index in samples:
            writer.writerow([
                int(start * 1000), round(elapsed_ms), label, status,
                "expected" if status == expected else "-", f"t{index}", "text",
                "true" if status == expected else "false", "", 0, 0, threads, threads,
                url, round(elapsed_ms), 0, 0,
            ])

    metrics_file = out_file.rsplit(".", 1)[0] + ".metrics"
    with open(metrics_file, "w", encoding="utf-8") as handle:
        handle.write(f"scenario={label} config=remote threads={threads} duration={duration}s expected={expected}\n")
        handle.write(f"db_lookup_found_delta={after[0] - before[0]}\n")
        handle.write(f"db_lookup_not_found_delta={after[1] - before[1]}\n")
        handle.write(f"cache_miss_delta={after[2] - before[2]}\n")
        handle.write(f"bloom_blocked_delta={after[3] - before[3]}\n")

    print(f"label={label} threads={threads} duration={duration}s samples={len(samples)} "
          f"throughput={throughput:.1f} req/s p50={percentile(latencies, 0.50):.0f}ms "
          f"p95={percentile(latencies, 0.95):.0f}ms p99={percentile(latencies, 0.99):.0f}ms "
          f"errors={errors} ({errors * 100.0 / max(1, len(samples)):.2f}%)")
    print(f"status codes: {dict(statuses)}")
    print(f"jtl={out_file} metrics={metrics_file}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
