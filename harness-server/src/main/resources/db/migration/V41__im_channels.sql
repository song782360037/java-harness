-- Bidirectional IM channels (WeChat ClawBot/iLink, WeCom WS, Feishu WS, Telegram, QQ OneBot v11 & Official WS),
-- authorized peers, 4-digit pairing requests, isolated IM sessions, interactive short codes, and delivery audit logs.

CREATE TABLE harness_im_channel (
    id VARCHAR(36) PRIMARY KEY,
    name VARCHAR(100) NOT NULL,
    platform VARCHAR(32) NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT FALSE,
    target_mode VARCHAR(16) NOT NULL DEFAULT 'BOT',
    target_bot_id VARCHAR(36) NOT NULL DEFAULT '',
    target_workspace_id VARCHAR(36) NOT NULL DEFAULT '',
    model_profile_id VARCHAR(64) NOT NULL DEFAULT 'default',
    approval_mode VARCHAR(24) NOT NULL DEFAULT 'SMART',
    group_require_mention BOOLEAN NOT NULL DEFAULT TRUE,
    allow_remote_approval BOOLEAN NOT NULL DEFAULT TRUE,
    config_json CLOB NOT NULL DEFAULT '{}',
    secrets_enc CLOB NOT NULL DEFAULT '',
    subscribed_events_json CLOB NOT NULL DEFAULT '[]',
    state_json CLOB NOT NULL DEFAULT '{}',
    revision BIGINT NOT NULL DEFAULT 1,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE TABLE harness_im_peer (
    id VARCHAR(36) PRIMARY KEY,
    channel_id VARCHAR(36) NOT NULL REFERENCES harness_im_channel(id) ON DELETE CASCADE,
    peer_type VARCHAR(16) NOT NULL,
    peer_id VARCHAR(160) NOT NULL,
    sender_id VARCHAR(160) NOT NULL DEFAULT '',
    display_name VARCHAR(120) NOT NULL DEFAULT '',
    push_enabled BOOLEAN NOT NULL DEFAULT TRUE,
    context_token VARCHAR(512) NOT NULL DEFAULT '',
    active_bot_id VARCHAR(36) NOT NULL DEFAULT '',
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    last_seen_at TIMESTAMP WITH TIME ZONE NOT NULL,
    UNIQUE (channel_id, peer_type, peer_id)
);
CREATE INDEX ix_im_peer_channel ON harness_im_peer(channel_id, last_seen_at DESC);

CREATE TABLE harness_im_session (
    channel_id VARCHAR(36) NOT NULL REFERENCES harness_im_channel(id) ON DELETE CASCADE,
    peer_type VARCHAR(16) NOT NULL,
    peer_id VARCHAR(160) NOT NULL,
    session_id VARCHAR(36) NOT NULL,
    bot_id VARCHAR(36) NOT NULL DEFAULT '',
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    PRIMARY KEY (channel_id, peer_type, peer_id)
);
CREATE INDEX ix_im_session_session_id ON harness_im_session(session_id);

CREATE TABLE harness_im_pairing (
    id VARCHAR(36) PRIMARY KEY,
    channel_id VARCHAR(36) NOT NULL REFERENCES harness_im_channel(id) ON DELETE CASCADE,
    code VARCHAR(8) NOT NULL,
    peer_type VARCHAR(16) NOT NULL,
    peer_id VARCHAR(160) NOT NULL,
    sender_id VARCHAR(160) NOT NULL DEFAULT '',
    sender_name VARCHAR(120) NOT NULL DEFAULT '',
    context_token VARCHAR(512) NOT NULL DEFAULT '',
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    expires_at TIMESTAMP WITH TIME ZONE NOT NULL
);
CREATE INDEX ix_im_pairing_channel ON harness_im_pairing(channel_id, expires_at DESC);

CREATE TABLE harness_im_interaction (
    short_code VARCHAR(16) PRIMARY KEY,
    kind VARCHAR(24) NOT NULL,
    target_id VARCHAR(64) NOT NULL,
    channel_id VARCHAR(36) NOT NULL DEFAULT '',
    summary VARCHAR(300) NOT NULL DEFAULT '',
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    resolved BOOLEAN NOT NULL DEFAULT FALSE
);
CREATE INDEX ix_im_interaction_target ON harness_im_interaction(kind, target_id);

CREATE TABLE harness_im_delivery (
    id VARCHAR(36) PRIMARY KEY,
    channel_id VARCHAR(36) NOT NULL REFERENCES harness_im_channel(id) ON DELETE CASCADE,
    direction VARCHAR(16) NOT NULL,
    event_kind VARCHAR(32) NOT NULL,
    peer_id VARCHAR(160) NOT NULL DEFAULT '',
    status VARCHAR(16) NOT NULL,
    summary VARCHAR(300) NOT NULL DEFAULT '',
    detail VARCHAR(1000) NOT NULL DEFAULT '',
    created_at TIMESTAMP WITH TIME ZONE NOT NULL
);
CREATE INDEX ix_im_delivery_channel ON harness_im_delivery(channel_id, created_at DESC);
