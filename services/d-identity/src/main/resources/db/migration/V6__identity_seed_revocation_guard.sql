-- REQ-P-023 / REQ-D-001: retain existing revoke history without changing old seeds.
-- The callback marks only seed transactions. Ordinary explicit grants remain legal.
CREATE OR REPLACE FUNCTION identity_guard_seed_grant() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF current_setting('csp.identity_seed', TRUE) IS DISTINCT FROM 'on'
       OR NEW.deleted_at IS NOT NULL THEN
        RETURN NEW;
    END IF;
    IF TG_TABLE_NAME = 'user_role' THEN
        IF EXISTS (SELECT 1 FROM user_role
                    WHERE user_id = NEW.user_id AND role_id = NEW.role_id
                      AND deleted_at IS NOT NULL) THEN
            RETURN NULL;
        END IF;
    ELSIF TG_TABLE_NAME = 'role_permission' THEN
        IF EXISTS (SELECT 1 FROM role_permission
                    WHERE role_id = NEW.role_id AND permission_id = NEW.permission_id
                      AND deleted_at IS NOT NULL) THEN
            RETURN NULL;
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

CREATE INDEX IF NOT EXISTS idx_user_role_revoked
    ON user_role(user_id, role_id) WHERE deleted_at IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_role_permission_revoked
    ON role_permission(role_id, permission_id) WHERE deleted_at IS NOT NULL;

CREATE OR REPLACE TRIGGER identity_seed_user_role_guard
    BEFORE INSERT ON user_role
    FOR EACH ROW EXECUTE FUNCTION identity_guard_seed_grant();
CREATE OR REPLACE TRIGGER identity_seed_role_permission_guard
    BEFORE INSERT ON role_permission
    FOR EACH ROW EXECUTE FUNCTION identity_guard_seed_grant();

COMMENT ON FUNCTION identity_guard_seed_grant() IS
    'REQ-P-023：仅标记的种子事务不得恢复已撤权关系；显式管理重授保留旧历史。';
