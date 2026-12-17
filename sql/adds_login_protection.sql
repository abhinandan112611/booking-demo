-- ADDS login protection (account lockout, IP rate limit, progressive delay, CAPTCHA, IP blocklist).
-- Additive and idempotent: only CREATE ... IF NOT EXISTS. No DROP, no DELETE, no change to existing tables.
-- Run on addsdb_test first, then on addsdb:
--   psql -w -v ON_ERROR_STOP=1 -U booking_app -h localhost -d addsdb_test -f sql\adds_login_protection.sql
-- All windows are measured with the database clock (now()); every time column is timestamptz.

BEGIN;

-- Every login and registration attempt that reached the server (history: never deleted by the app or the scripts).
-- outcome: PENDING while the password is being checked, then SUCCESS / FAILED; BLOCKED = rejected by a protection
-- before the password was looked at (reason = the error code). ERROR = the check itself failed (e.g. DB busy).
CREATE TABLE IF NOT EXISTS login_attempts (
    id           bigserial   PRIMARY KEY,
    attempted_at timestamptz NOT NULL DEFAULT now(),
    action       text        NOT NULL CHECK (action IN ('LOGIN', 'REGISTER')),
    email        text        NOT NULL,           -- trimmed, lower-cased; may be an email that has no account
    ip           inet        NOT NULL,
    user_agent   text,
    outcome      text        NOT NULL CHECK (outcome IN ('PENDING', 'SUCCESS', 'FAILED', 'BLOCKED', 'ERROR')),
    reason       text,
    user_id      integer     REFERENCES users (id) ON DELETE SET NULL
);
CREATE INDEX IF NOT EXISTS login_attempts_ip_time    ON login_attempts (ip, attempted_at);
CREATE INDEX IF NOT EXISTS login_attempts_email_time ON login_attempts (email, attempted_at);

-- Account locks (block_type ACCOUNT, value = normalised email) and IP blocks (block_type IP, value = host(inet)).
-- Active = unblocked_at IS NULL AND (expires_at IS NULL OR expires_at > now()). Rows are kept as history.
CREATE TABLE IF NOT EXISTS security_blocks (
    id           bigserial   PRIMARY KEY,
    block_type   text        NOT NULL CHECK (block_type IN ('ACCOUNT', 'IP')),
    value        text        NOT NULL,
    reason       text        NOT NULL,
    source       text        NOT NULL CHECK (source IN ('AUTOMATIC', 'MANUAL')),
    created_at   timestamptz NOT NULL DEFAULT now(),
    expires_at   timestamptz,                     -- NULL = until unblocked
    unblocked_at timestamptz,
    unblocked_by text
);
CREATE INDEX IF NOT EXISTS security_blocks_lookup ON security_blocks (block_type, value, created_at);

-- "Start counting again from here" marks written by an unblock (admin page or scripts/adds-unblock.ps1),
-- so failure counters restart without deleting any attempt history.
CREATE TABLE IF NOT EXISTS login_counter_resets (
    id         bigserial   PRIMARY KEY,
    reset_type text        NOT NULL CHECK (reset_type IN ('ACCOUNT', 'IP')),
    value      text        NOT NULL,
    reset_at   timestamptz NOT NULL DEFAULT now(),
    reset_by   text        NOT NULL
);
CREATE INDEX IF NOT EXISTS login_counter_resets_lookup ON login_counter_resets (reset_type, value, reset_at);

-- Self-hosted image CAPTCHA: only a salted SHA-256 of the lower-cased answer is stored. Single use, 5 minutes.
CREATE TABLE IF NOT EXISTS captcha_challenges (
    id          uuid        PRIMARY KEY,
    salt        text        NOT NULL,
    answer_hash text        NOT NULL,
    client_ip   inet,
    created_at  timestamptz NOT NULL DEFAULT now(),
    expires_at  timestamptz NOT NULL,
    used_at     timestamptz
);
CREATE INDEX IF NOT EXISTS captcha_challenges_ip_time ON captcha_challenges (client_ip, created_at);

COMMIT;
