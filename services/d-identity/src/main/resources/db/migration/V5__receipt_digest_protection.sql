-- REQ-D-002/004/005, ADR-0013. Never rewrite an existing migration or stored response.
ALTER TABLE login_receipt ADD COLUMN IF NOT EXISTS protection_version SMALLINT NOT NULL DEFAULT 0;
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conrelid='login_receipt'::regclass
                   AND conname='ck_login_receipt_protection_version') THEN
        ALTER TABLE login_receipt ADD CONSTRAINT ck_login_receipt_protection_version
            CHECK (protection_version IN (0,1));
    END IF;
END $$;

-- The public digest binds this database to its independent, externally backed-up secret.
CREATE TABLE IF NOT EXISTS receipt_secret_binding (
    id SMALLINT PRIMARY KEY CHECK (id=1),
    key_fingerprint VARCHAR(64) NOT NULL CHECK (key_fingerprint ~ '^[0-9a-f]{64}$'),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
