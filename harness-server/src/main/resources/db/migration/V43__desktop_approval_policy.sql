-- Autonomous-first desktop control approval policy: AUTONOMOUS (default), PER_APP, or MANUAL.

ALTER TABLE harness_desktop_control_settings
    ADD COLUMN approval_policy VARCHAR(32) NOT NULL DEFAULT 'AUTONOMOUS';
