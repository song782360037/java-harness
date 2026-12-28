ALTER TABLE harness_run ADD COLUMN verification_of VARCHAR(36);
ALTER TABLE harness_run ADD COLUMN interactive BOOLEAN NOT NULL DEFAULT FALSE;
CREATE TABLE harness_follow_up (
    session_id VARCHAR(36) NOT NULL,
    request_id VARCHAR(36) NOT NULL,
    run_id VARCHAR(36) NOT NULL REFERENCES harness_run(id) ON DELETE CASCADE,
    wait_for VARCHAR(36) NOT NULL,
    kind VARCHAR(10) NOT NULL CHECK (kind IN ('STEER','QUEUE')),
    prompt VARCHAR(4000) NOT NULL,
    state VARCHAR(12) NOT NULL CHECK (state IN ('PENDING','DELIVERED','PAUSED','SENT','DELETED')),
    position_no BIGINT NOT NULL,
    revision BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY(session_id, request_id)
);
CREATE INDEX ix_follow_up_run ON harness_follow_up(run_id,kind,state);
CREATE INDEX ix_follow_up_wait ON harness_follow_up(wait_for,state);
