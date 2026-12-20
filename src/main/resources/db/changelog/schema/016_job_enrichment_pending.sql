-- Jobs saved while Gemini could not be used (quota used up, overload): their category and the skills that were not
-- known yet are filled in later by JobEnrichmentWorker. One row per job while something is missing.
CREATE TABLE IF NOT EXISTS job_enrichment_pending (
    job_id           UUID PRIMARY KEY REFERENCES job(id) ON DELETE CASCADE,
    -- The category still has to be chosen.
    category_pending BOOLEAN NOT NULL DEFAULT FALSE,
    -- From the crawled posting, used for the category; the job table does not keep it.
    industry         TEXT,
    -- Raw skill names of the posting that matched no skill or alias yet.
    raw_skills       TEXT[] NOT NULL DEFAULT '{}',
    -- Failures other than Gemini being unavailable; the row is dropped after app.job-enrichment.max-attempts.
    attempts         INT NOT NULL DEFAULT 0,
    next_attempt_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS idx_job_enrichment_pending_next ON job_enrichment_pending (next_attempt_at);
