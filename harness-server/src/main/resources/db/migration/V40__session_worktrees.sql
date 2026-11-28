CREATE TABLE harness_session_worktree (
    session_id VARCHAR(64) PRIMARY KEY REFERENCES harness_session(id) ON DELETE CASCADE,
    workspace_id VARCHAR(64) NOT NULL DEFAULT '',
    repo_root VARCHAR(1024) NOT NULL,
    worktree_path VARCHAR(1024) NOT NULL UNIQUE,
    branch_name VARCHAR(256) NOT NULL,
    base_ref VARCHAR(256) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE INDEX idx_session_worktree_workspace ON harness_session_worktree(workspace_id);
