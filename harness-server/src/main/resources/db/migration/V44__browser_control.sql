-- Embedded AI/Human shared browser (Electron WebContentsView + native CDP):
-- singleton settings (enabled by default), selective approvals (sensitive domains / file upload / eval),
-- per-session domain grants, and persisted screenshot thumbnails for run timelines.

CREATE TABLE harness_browser_control_settings (
    id INT PRIMARY KEY,
    revision BIGINT NOT NULL DEFAULT 1,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    require_approval_sensitive_domains BOOLEAN NOT NULL DEFAULT TRUE,
    require_approval_upload BOOLEAN NOT NULL DEFAULT TRUE,
    require_approval_eval BOOLEAN NOT NULL DEFAULT TRUE,
    max_image_edge INT NOT NULL DEFAULT 1280,
    keep_recent_screenshots INT NOT NULL DEFAULT 3,
    sensitive_domains CLOB NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL
);

INSERT INTO harness_browser_control_settings(
    id,
    revision,
    enabled,
    require_approval_sensitive_domains,
    require_approval_upload,
    require_approval_eval,
    max_image_edge,
    keep_recent_screenshots,
    sensitive_domains,
    updated_at
) VALUES (
    1,
    1,
    TRUE,
    TRUE,
    TRUE,
    TRUE,
    1280,
    3,
    '["alipay.com","pay.weixin.qq.com","paypal.com","stripe.com","icbc.com.cn","cmbchina.com","ccb.com","abchina.com","boc.cn","chase.com","bankofamerica.com","1password.com","bitwarden.com"]',
    CURRENT_TIMESTAMP
);

CREATE TABLE harness_browser_approval (
    id VARCHAR(36) PRIMARY KEY,
    run_id VARCHAR(36) NOT NULL REFERENCES harness_run(id) ON DELETE CASCADE,
    call_id VARCHAR(128) NOT NULL,
    tool_name VARCHAR(64) NOT NULL,
    target_url VARCHAR(1000) NOT NULL DEFAULT '',
    target_domain VARCHAR(256) NOT NULL DEFAULT '',
    trigger_kind VARCHAR(32) NOT NULL DEFAULT '',
    action_summary VARCHAR(1000) NOT NULL DEFAULT '',
    status VARCHAR(32) NOT NULL,
    grant_scope VARCHAR(32),
    detail VARCHAR(1000) NOT NULL DEFAULT '',
    decided_by VARCHAR(32),
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    UNIQUE (run_id, call_id)
);
CREATE INDEX ix_browser_approval_run ON harness_browser_approval(run_id, created_at);
CREATE INDEX ix_browser_approval_status ON harness_browser_approval(status);

CREATE TABLE harness_browser_session_grant (
    session_id VARCHAR(36) NOT NULL REFERENCES harness_session(id) ON DELETE CASCADE,
    domain_name VARCHAR(256) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    PRIMARY KEY (session_id, domain_name)
);

CREATE TABLE harness_browser_tool_image (
    id VARCHAR(36) PRIMARY KEY,
    run_id VARCHAR(36) NOT NULL REFERENCES harness_run(id) ON DELETE CASCADE,
    call_id VARCHAR(128) NOT NULL,
    media_type VARCHAR(100) NOT NULL,
    width INT NOT NULL,
    height INT NOT NULL,
    content BLOB NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL
);
CREATE INDEX ix_browser_tool_image_run ON harness_browser_tool_image(run_id, created_at);
