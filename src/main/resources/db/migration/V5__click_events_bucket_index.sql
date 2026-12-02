-- Functional index for the windowed statistics query.
--
-- The query groups by the truncated UTC bucket:
--     date_trunc(:unit, clicked_at AT TIME ZONE 'UTC')
-- Without an index on that expression PostgreSQL has to sort every matching row, and on a busy link
-- (measured: 782k rows in a 24h window) the sort spills to disk - about 9.6 MB of temporary files per
-- query, which grows with the number of concurrent analytics requests.
--
-- With this index the plan becomes a plain index scan with no sort and no spill:
--     before: GroupAggregate -> Sort (external merge, Disk: 9832kB)   ~260 ms
--     after : Index Scan using idx_click_events_url_bucket            ~240 ms, temp I/O 0
--
-- The latency gain is modest; the real win is that the per-query temporary I/O disappears.
-- The price is on the write path: one more index to maintain, measured at about 10 microseconds per
-- inserted event (20k rows: 434 ms with the index versus 226 ms without) and 5.8 MB of index size.
-- That is acceptable for a background consumer, but it is a real trade-off and not a free win.
--
-- Scope: the index serves the HOUR granularity, which is the default. The DAY granularity still sorts,
-- because its grouping key is a different expression; covering it would need a second index or the
-- pre-aggregated hourly table, both out of scope for now.
--
-- Note for large deployments: this statement takes a write lock while it builds the index. Use
-- CREATE INDEX CONCURRENTLY (outside a transaction) when the table is large and the service is live.
CREATE INDEX IF NOT EXISTS idx_click_events_url_bucket
    ON click_events (url_id, date_trunc('hour', clicked_at AT TIME ZONE 'UTC'));

COMMENT ON INDEX idx_click_events_url_bucket IS
    'serves the HOUR granularity of the windowed statistics query; removes the per-query sort spill';
