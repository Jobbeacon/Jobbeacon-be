-- Where each skill of a CV profile came from: 'cv' (extracted from the uploaded CV, replaced by the next upload) or
-- 'manual' (added by the user, kept across uploads).
ALTER TABLE cv_skill_mapping ADD COLUMN IF NOT EXISTS source VARCHAR(10) NOT NULL DEFAULT 'cv';

-- Skills added by hand so far carry none of the extraction data.
UPDATE cv_skill_mapping
SET source = 'manual'
WHERE confidence IS NULL AND experience_months IS NULL AND last_used_at IS NULL AND evidence_text IS NULL;

ALTER TABLE cv_skill_mapping DROP CONSTRAINT IF EXISTS ck_cv_skill_mapping_source;
ALTER TABLE cv_skill_mapping ADD CONSTRAINT ck_cv_skill_mapping_source CHECK (source IN ('cv', 'manual'));
