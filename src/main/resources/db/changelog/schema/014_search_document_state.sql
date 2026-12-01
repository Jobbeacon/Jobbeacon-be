-- Which shape of job search document (JobSearchDocuments.VERSION) the outbox has last been rewritten with.
-- On start the BE rewrites every job once when its code expects a newer shape, then records it here.
CREATE TABLE IF NOT EXISTS search_document_state (
    id         SMALLINT PRIMARY KEY,
    version    INT NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- 1 = documents written before places (map pins) existed.
INSERT INTO search_document_state (id, version) VALUES (1, 1) ON CONFLICT (id) DO NOTHING;
