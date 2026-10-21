-- G2-02 / REQ-D-001、REQ-D-006：RBAC 五张核心表（含用户）加院系，共六张表。
-- 仅建立 D-identity 自有结构；角色种子、审计、配置和幂等结果属于后续独立迁移。
CREATE TABLE IF NOT EXISTS department (
    id BIGSERIAL PRIMARY KEY CHECK (id > 0),
    code TEXT NOT NULL CHECK (code ~ '[^[:space:]]'),
    name TEXT NOT NULL CHECK (name ~ '[^[:space:]]'),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at TIMESTAMPTZ,
    CONSTRAINT uq_department_code UNIQUE (code)
);

CREATE TABLE IF NOT EXISTS app_user (
    id BIGSERIAL PRIMARY KEY CHECK (id > 0),
    username TEXT NOT NULL CHECK (username ~ '[^[:space:]]'),
    password_hash TEXT NOT NULL CHECK (password_hash ~ '[^[:space:]]'),
    display_name TEXT NOT NULL CHECK (display_name ~ '[^[:space:]]'),
    department_id BIGINT,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at TIMESTAMPTZ,
    CONSTRAINT uq_app_user_username UNIQUE (username),
    CONSTRAINT fk_app_user_department FOREIGN KEY (department_id)
        REFERENCES department (id) ON DELETE RESTRICT
);

CREATE TABLE IF NOT EXISTS rbac_role (
    id BIGSERIAL PRIMARY KEY CHECK (id > 0),
    code TEXT NOT NULL CHECK (code ~ '[^[:space:]]'),
    name TEXT NOT NULL CHECK (name ~ '[^[:space:]]'),
    description TEXT,
    built_in BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at TIMESTAMPTZ,
    CONSTRAINT uq_rbac_role_code UNIQUE (code)
);

CREATE TABLE IF NOT EXISTS rbac_permission (
    id BIGSERIAL PRIMARY KEY CHECK (id > 0),
    code TEXT NOT NULL CHECK (code ~ '[^[:space:]]'),
    name TEXT NOT NULL CHECK (name ~ '[^[:space:]]'),
    description TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at TIMESTAMPTZ,
    CONSTRAINT uq_rbac_permission_code UNIQUE (code)
);

CREATE TABLE IF NOT EXISTS user_role (
    id BIGSERIAL PRIMARY KEY CHECK (id > 0),
    user_id BIGINT NOT NULL,
    role_id BIGINT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at TIMESTAMPTZ,
    CONSTRAINT fk_user_role_user FOREIGN KEY (user_id)
        REFERENCES app_user (id) ON DELETE RESTRICT,
    CONSTRAINT fk_user_role_role FOREIGN KEY (role_id)
        REFERENCES rbac_role (id) ON DELETE RESTRICT
);

CREATE TABLE IF NOT EXISTS role_permission (
    id BIGSERIAL PRIMARY KEY CHECK (id > 0),
    role_id BIGINT NOT NULL,
    permission_id BIGINT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at TIMESTAMPTZ,
    CONSTRAINT fk_role_permission_role FOREIGN KEY (role_id)
        REFERENCES rbac_role (id) ON DELETE RESTRICT,
    CONSTRAINT fk_role_permission_permission FOREIGN KEY (permission_id)
        REFERENCES rbac_permission (id) ON DELETE RESTRICT
);

-- 解绑只标记 deleted_at；重新授权创建新行，保留以往的授权/撤销时间。
CREATE UNIQUE INDEX IF NOT EXISTS uq_user_role_live
    ON user_role (user_id, role_id) WHERE deleted_at IS NULL;

CREATE UNIQUE INDEX IF NOT EXISTS uq_role_permission_live
    ON role_permission (role_id, permission_id) WHERE deleted_at IS NULL;

CREATE INDEX IF NOT EXISTS idx_app_user_department_live
    ON app_user (department_id) WHERE deleted_at IS NULL;

CREATE INDEX IF NOT EXISTS idx_user_role_role_live
    ON user_role (role_id, user_id) WHERE deleted_at IS NULL;

CREATE INDEX IF NOT EXISTS idx_role_permission_permission_live
    ON role_permission (permission_id, role_id) WHERE deleted_at IS NULL;

COMMENT ON TABLE department IS
    'REQ-D-006：院系主数据；其他服务只通过 HTTP 使用院系标识，不跨库关联。';
COMMENT ON TABLE app_user IS
    'REQ-D-001/006：用户主数据；enabled 与 deleted_at 由后续授权实现共同判断。';
COMMENT ON TABLE rbac_role IS
    'REQ-D-001：角色允许自定义；内置角色由 G2-05 的幂等种子提供。';
COMMENT ON TABLE rbac_permission IS
    'REQ-D-001：权限码不在数据库枚举中冻结，完整清单需按 GAP-003 评审。';
COMMENT ON TABLE user_role IS
    'REQ-D-001：有效绑定唯一，软删除保留历史；应用必须过滤已删除用户或角色。';
COMMENT ON TABLE role_permission IS
    'REQ-D-001：有效绑定唯一，软删除保留历史；应用必须过滤已删除角色或权限。';

-- 主标识包含软删除记录仍保持唯一；不隐式归一化大小写，不将标识让给另一记录。
COMMENT ON COLUMN app_user.username IS
    '个人标识：可能含学号；仅按授权最小化返回，禁止完整写日志。';
COMMENT ON COLUMN app_user.display_name IS
    '个人数据：显示名；按业务必要性返回，不复制为其他服务的用户主数据。';
COMMENT ON COLUMN app_user.password_hash IS
    '敏感凭据：只能存密码哈希，格式和算法由认证实现校验；禁止明文、对外返回及日志输出。';
COMMENT ON COLUMN app_user.department_id IS
    '允许未关联院系，与身份契约 departmentId 可空一致；角色相关规则由后续业务校验。';

COMMENT ON COLUMN department.updated_at IS
    '仅插入时有默认值；后续更新由应用在同一事务中显式维护。';
COMMENT ON COLUMN app_user.updated_at IS
    '仅插入时有默认值；后续更新由应用在同一事务中显式维护。';
COMMENT ON COLUMN rbac_role.updated_at IS
    '仅插入时有默认值；后续更新由应用在同一事务中显式维护。';
COMMENT ON COLUMN rbac_permission.updated_at IS
    '仅插入时有默认值；后续更新由应用在同一事务中显式维护。';
COMMENT ON COLUMN user_role.updated_at IS
    '仅插入时有默认值；后续更新由应用在同一事务中显式维护。';
COMMENT ON COLUMN role_permission.updated_at IS
    '仅插入时有默认值；后续更新由应用在同一事务中显式维护。';
