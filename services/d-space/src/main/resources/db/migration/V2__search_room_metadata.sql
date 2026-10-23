-- Search needs explicit master data; legacy floors are unknown, never guessed.
-- REQ-D-007 / REQ-M1-002. Existing merged V1 remains unchanged.
ALTER TABLE room ADD COLUMN IF NOT EXISTS floor INTEGER
    CHECK (floor IS NULL OR floor >= 1);
ALTER TABLE room ADD COLUMN IF NOT EXISTS visibility VARCHAR(16) NOT NULL DEFAULT 'DEPARTMENT'
    CHECK (visibility IN ('CAMPUS', 'DEPARTMENT'));
