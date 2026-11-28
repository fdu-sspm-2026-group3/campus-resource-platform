-- REQ-D-019：本人可选资料与使用偏好；身份和权限继续由原有账号目录管理。
CREATE TABLE IF NOT EXISTS own_profile (
    user_id BIGINT PRIMARY KEY REFERENCES app_user(id),
    phone TEXT,
    email TEXT,
    avatar TEXT,
    preferences JSONB NOT NULL,
    version BIGINT NOT NULL CHECK (version > 0),
    updated_at TIMESTAMPTZ NOT NULL,
    deleted_at TIMESTAMPTZ
);
COMMENT ON COLUMN own_profile.phone IS '本人可选未验证手机号，仅本人接口返回，禁止记录原值到通用历史或日志。';
COMMENT ON COLUMN own_profile.email IS '本人可选未验证邮箱，不用于找回密码，仅本人接口返回。';
COMMENT ON COLUMN own_profile.avatar IS '本人裁剪的限尺寸PNG/JPEG数据；不接受外部地址或SVG。';
