-- Local cross-platform Computer Use (desktop control): singleton settings, durable layered approvals,
-- per-session app grants, and persisted screenshot thumbnails for run timelines.

CREATE TABLE harness_desktop_control_settings (
    id INT PRIMARY KEY,
    revision BIGINT NOT NULL DEFAULT 1,
    enabled BOOLEAN NOT NULL DEFAULT FALSE,
    driver_mode VARCHAR(32) NOT NULL DEFAULT 'AUTO_MANAGED',
    custom_driver_path VARCHAR(1024) NOT NULL DEFAULT '',
    default_delivery_mode VARCHAR(16) NOT NULL DEFAULT 'BACKGROUND',
    allow_unattended_write BOOLEAN NOT NULL DEFAULT FALSE,
    allow_lan_companion_write BOOLEAN NOT NULL DEFAULT FALSE,
    max_image_edge INT NOT NULL DEFAULT 1280,
    keep_recent_screenshots INT NOT NULL DEFAULT 2,
    sensitive_app_blocklist CLOB NOT NULL,
    allowed_apps CLOB NOT NULL DEFAULT '[]',
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL
);

INSERT INTO harness_desktop_control_settings(
    id,
    revision,
    enabled,
    driver_mode,
    custom_driver_path,
    default_delivery_mode,
    allow_unattended_write,
    allow_lan_companion_write,
    max_image_edge,
    keep_recent_screenshots,
    sensitive_app_blocklist,
    allowed_apps,
    updated_at
) VALUES (
    1,
    1,
    FALSE,
    'AUTO_MANAGED',
    '',
    'BACKGROUND',
    FALSE,
    FALSE,
    1280,
    2,
    '["1Password","Bitwarden","KeePassXC","KeePass","Keychain Access","钥匙串访问","Credential Manager"]',
    '[]',
    CURRENT_TIMESTAMP
);

CREATE TABLE harness_desktop_approval (
    id VARCHAR(36) PRIMARY KEY,
    run_id VARCHAR(36) NOT NULL REFERENCES harness_run(id) ON DELETE CASCADE,
    call_id VARCHAR(128) NOT NULL,
    tool_name VARCHAR(64) NOT NULL,
    target_app VARCHAR(256) NOT NULL DEFAULT '',
    window_title VARCHAR(512) NOT NULL DEFAULT '',
    action_summary VARCHAR(1000) NOT NULL DEFAULT '',
    delivery_mode VARCHAR(16) NOT NULL DEFAULT 'BACKGROUND',
    high_risk BOOLEAN NOT NULL DEFAULT FALSE,
    status VARCHAR(32) NOT NULL,
    grant_scope VARCHAR(32),
    detail VARCHAR(1000) NOT NULL DEFAULT '',
    decided_by VARCHAR(32),
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    UNIQUE (run_id, call_id)
);
CREATE INDEX ix_desktop_approval_run ON harness_desktop_approval(run_id, created_at);
CREATE INDEX ix_desktop_approval_status ON harness_desktop_approval(status);

CREATE TABLE harness_desktop_session_grant (
    session_id VARCHAR(36) NOT NULL REFERENCES harness_session(id) ON DELETE CASCADE,
    app_name VARCHAR(256) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    PRIMARY KEY (session_id, app_name)
);

CREATE TABLE harness_desktop_tool_image (
    id VARCHAR(36) PRIMARY KEY,
    run_id VARCHAR(36) NOT NULL REFERENCES harness_run(id) ON DELETE CASCADE,
    call_id VARCHAR(128) NOT NULL,
    media_type VARCHAR(100) NOT NULL,
    width INT NOT NULL,
    height INT NOT NULL,
    content BLOB NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL
);
CREATE INDEX ix_desktop_tool_image_run ON harness_desktop_tool_image(run_id, created_at);
