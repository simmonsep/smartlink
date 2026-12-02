#!/usr/bin/env bash
# Prints the span tree of the most recent redirect trace (and the linked consumer span if present).
# Requires the observability profile: docker compose --profile observability up -d
set -euo pipefail

JAEGER="${JAEGER:-http://localhost:16686}"
SERVICE="${SERVICE:-urlshortener}"

echo "== services =="
curl -s "${JAEGER}/api/services"
echo

echo "== latest traces =="
curl -s "${JAEGER}/api/traces?service=${SERVICE}&limit=25" | python -c '
import json
import sys

data = json.load(sys.stdin).get("data") or []
picked = []
for trace in data:
    spans = trace["spans"]
    kinds = []
    for span in spans:
        tags = {t["key"]: t["value"] for t in span["tags"]}
        kinds.append(tags.get("span.kind") or "")
    has_producer = "producer" in kinds
    has_consumer = "consumer" in kinds
    if has_producer:
        picked.append(trace)
    elif has_consumer and len(picked) < 3:
        picked.append(trace)

for trace in picked[:2]:
    trace_id = trace["traceID"]
    spans = trace["spans"]
    print("--- trace %s (%d spans)" % (trace_id, len(spans)))
    by_id = {s["spanID"]: s for s in spans}
    ordered = sorted(spans, key=lambda s: s["duration"], reverse=True)
    for span in ordered:
        tags = {t["key"]: t["value"] for t in span["tags"]}
        kind = (tags.get("span.kind") or "").ljust(9)
        peer = tags.get("peer.service") or ""
        op = tags.get("messaging.operation") or ""
        parent = "ROOT"
        for ref in span.get("references") or []:
            parent = by_id.get(ref["spanID"], {}).get("operationName", "?")
        print("    %s %-38s %-12s parent=%s" % (kind, span["operationName"], peer, parent))
    print()
'
echo "UI: ${JAEGER}/search?service=${SERVICE}"
