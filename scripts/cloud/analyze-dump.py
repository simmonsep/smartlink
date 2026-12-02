#!/usr/bin/env python3
"""Summarises a JVM thread dump: states per thread group and where the request threads block."""
import collections
import re
import sys

path = sys.argv[1] if len(sys.argv) > 1 else "/tmp/dump.txt"
lines = open(path, encoding="utf-8", errors="replace").read().splitlines()

threads, current = [], None
for line in lines:
    if line.startswith('"'):
        current = {"name": line.split('"')[1], "state": "", "frames": [], "waiting_on": ""}
        match = re.search(r"java\.lang\.Thread\.State: (\w+)", line)
        if match:
            current["state"] = match.group(1)
        if "waiting on condition" in line:
            current["state"] = current["state"] or "WAITING"
        if "waiting to lock" in line or "parking to wait for" in line:
            current["waiting_on"] = line.split("parking to wait for")[-1].strip()[:80]
        threads.append(current)
    elif current is not None:
        if line.strip().startswith("at "):
            current["frames"].append(line.strip()[3:])
        elif "waiting to lock" in line and not current["waiting_on"]:
            current["waiting_on"] = line.strip()[:80]

print("总线程数:", len(threads))
print("状态分布:", dict(collections.Counter(t["state"] for t in threads)))

http = [t for t in threads if t["name"].startswith("http-nio")]
print(f"http-nio 线程: {len(http)}，其中非空栈 {sum(1 for t in http if t['frames'])}")

tops = collections.Counter()
for thread in http:
    for frame in thread["frames"][:6]:
        if any(k in frame for k in ("simmonsep", "lettuce", "kafka", "redisson", "springframework", "bucket4j", "hikari")):
            tops[frame.split("(")[0]] += 1
            break

print("\n=== 业务线程最上层框架 ===")
for frame, count in tops.most_common(10):
    print(f"  {count:4d}  {frame}")

print("\n=== 阻塞原因（parking to wait for / waiting to lock）===")
reasons = collections.Counter(t["waiting_on"] for t in http if t["waiting_on"])
for reason, count in reasons.most_common(6):
    print(f"  {count:4d}  {reason}")

print("\n=== 第一个业务线程的完整栈 ===")
for thread in http:
    if thread["frames"]:
        print(thread["name"], "|", thread["state"])
        for frame in thread["frames"][:14]:
            print("   ", frame)
        break
