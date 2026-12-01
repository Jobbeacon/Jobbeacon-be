-- Recrawl scheduling for a posting already on file: when its content was last confirmed to have changed, when to
-- fetch it again, and whether it has been confirmed gone from this source (as opposed to merely past its own
-- expired_date, which an employer can extend). See com.jobbeacon.recrawl.BackoffEngine.
ALTER TABLE job_source_mapping ADD COLUMN IF NOT EXISTS last_changed_at TIMESTAMP;
ALTER TABLE job_source_mapping ADD COLUMN IF NOT EXISTS next_recrawl_at DATE;
ALTER TABLE job_source_mapping ADD COLUMN IF NOT EXISTS confirmed_removed_at TIMESTAMP;

UPDATE job_source_mapping SET last_changed_at = crawled_at WHERE last_changed_at IS NULL;

CREATE INDEX IF NOT EXISTS idx_job_source_mapping_next_recrawl_at
    ON job_source_mapping (next_recrawl_at)
    WHERE confirmed_removed_at IS NULL;
