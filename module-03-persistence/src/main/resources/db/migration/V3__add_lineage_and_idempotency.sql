-- Iteration 6: end-to-end lineage + ingestion idempotency.
--
-- All lineage columns are nullable so pre-existing rows and callers that do not
-- send the new headers keep working. The composite UNIQUE constraint treats
-- NULLs as distinct on both PostgreSQL and H2, so non-idempotent inserts
-- (idempotency_key IS NULL) never collide.
ALTER TABLE persisted_record ADD COLUMN IF NOT EXISTS correlation_id VARCHAR(64);
ALTER TABLE persisted_record ADD COLUMN IF NOT EXISTS batch_id VARCHAR(64);
ALTER TABLE persisted_record ADD COLUMN IF NOT EXISTS idempotency_key VARCHAR(128);
ALTER TABLE persisted_record ADD COLUMN IF NOT EXISTS content_hash VARCHAR(64);

ALTER TABLE persisted_record
    ADD CONSTRAINT uq_record_source_idempotency UNIQUE (source, idempotency_key);

CREATE INDEX IF NOT EXISTS idx_record_correlation_id ON persisted_record(correlation_id);
CREATE INDEX IF NOT EXISTS idx_record_batch_id ON persisted_record(batch_id);
CREATE INDEX IF NOT EXISTS idx_record_content_hash ON persisted_record(content_hash);

-- The outbox row carries the same correlation id so the relay can attach it to
-- the Kafka record headers. IF EXISTS keeps this migration safe for module
-- slices that have the record table but not the outbox table on the classpath.
ALTER TABLE IF EXISTS outbox_event ADD COLUMN IF NOT EXISTS correlation_id VARCHAR(64);
