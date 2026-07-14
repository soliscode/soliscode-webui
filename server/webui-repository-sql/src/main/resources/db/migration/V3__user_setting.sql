-- Per-user settings documents (issue #54; settings-framework.md §Persistence). Owner-scoped, keyed by
-- (user_id, id) where id is the scope PATH ('global' or 'app:<appId>') — NOT (user_id, app_id, id) like
-- user_theme, because the 'global' scope is shared across every app the user runs, so app-ness is folded
-- into the id by the client and this table stays scope-agnostic. Standard SQL only — the identical
-- migration runs on H2 (dev/CI) and PostgreSQL (prod), the portability gate.
--
-- Cross-module Flyway numbering: migrations from every module merge at classpath:db/migration and the
-- version numbers must be globally unique. V1 = webui-audit (V1__audit_event), V2 = webui-repository-sql
-- (V2__user_theme); this is V3. Any future module adding a migration takes the next free number.
--
-- Brand-new table = pure "expand" (no existing column touched), so it is rolling-upgrade safe (doc 11).
-- document_json holds the opaque {settingId: value} map for one scope path; portable types only
-- (VARCHAR/BIGINT), no vendor syntax. id is sized for 'app:' + an app id (user_theme.app_id is
-- VARCHAR(128); the client may percent-encode the app id, so allow generous headroom).
CREATE TABLE user_setting (
    id            VARCHAR(191)   NOT NULL,
    user_id       VARCHAR(255)   NOT NULL,
    name          VARCHAR(256)   NOT NULL,
    document_json VARCHAR(65536) NOT NULL,
    revision      BIGINT         NOT NULL,
    modified_ms   BIGINT         NOT NULL,
    PRIMARY KEY (user_id, id)
);

-- The list() access path: all of a user's settings documents.
CREATE INDEX idx_user_setting_owner ON user_setting (user_id);
