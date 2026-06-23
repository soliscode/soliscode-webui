-- Audit trail (repository-and-audit.md; doc 10 §User-action audit). Append-only; no updates, no
-- deletes except retention. Standard SQL only — the identical migration runs on H2 (dev/CI) and
-- PostgreSQL (prod), the portability gate. PostgreSQL time-partitioning + the retention job are a
-- later step (this is the plain-table form valid on both); ids/timestamps use portable types
-- (VARCHAR/BIGINT) rather than vendor UUID/partition syntax.
CREATE TABLE audit_event (
    id          VARCHAR(36)   NOT NULL PRIMARY KEY,
    ts          BIGINT        NOT NULL,
    server_ts   BIGINT        NOT NULL,
    user_id     VARCHAR(255)  NOT NULL,
    session_id  VARCHAR(64)   NOT NULL,
    app_id      VARCHAR(128)  NOT NULL,
    action      VARCHAR(128)  NOT NULL,
    severity    VARCHAR(16)   NOT NULL,
    detail_json VARCHAR(8192) NOT NULL
);

CREATE INDEX idx_audit_event_server_ts ON audit_event (server_ts);
CREATE INDEX idx_audit_event_user_server_ts ON audit_event (user_id, server_ts);
CREATE INDEX idx_audit_event_session ON audit_event (session_id);
