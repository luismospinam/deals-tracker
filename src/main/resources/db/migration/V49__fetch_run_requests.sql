-- How a run's requests went, so a source that loses most of them while still returning a few items is
-- seen as failing (ops/SourceHealth). Null on runs from before this, and on sources that make no HTTP
-- requests through PoliteHttp (the Amazon browser), which health then judges by items alone.
ALTER TABLE fetch_runs
    ADD COLUMN requests        INTEGER,
    ADD COLUMN failed_requests INTEGER,
    ADD COLUMN failure_note    TEXT;
