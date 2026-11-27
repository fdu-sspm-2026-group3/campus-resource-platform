-- REQ-D-018: persistent admission budget, contains keyed hashes rather than client addresses.
CREATE TABLE IF NOT EXISTS registration_budget (
    bucket TEXT PRIMARY KEY,
    window_start TIMESTAMPTZ NOT NULL,
    attempts BIGINT NOT NULL CHECK (attempts > 0)
);
COMMENT ON TABLE registration_budget IS
    'Public registration request budget; no raw IP, passwords, or user profile data.';
