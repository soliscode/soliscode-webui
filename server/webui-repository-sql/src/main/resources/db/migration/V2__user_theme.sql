-- User-owned color themes (ADR-0017; repository-and-audit.md §ThemeRepository). Owner-scoped, keyed by
-- (user_id, app_id, id): a theme follows the user across devices but is scoped per app. Standard SQL
-- only — the identical migration runs on H2 (dev/CI) and PostgreSQL (prod), the portability gate.
--
-- Cross-module Flyway numbering: migrations from every module merge at classpath:db/migration and the
-- version numbers must be globally unique. V1 belongs to webui-audit (V1__audit_event); this is V2.
-- Any future module adding a migration must take the next free number (coordinate across modules).
--
-- Brand-new table = pure "expand" (no existing column touched), so it is rolling-upgrade safe (doc 11).
-- document_json holds the opaque serialized color-theme definition (three-tier tokens, doc 07);
-- portable types only (VARCHAR/BIGINT), no vendor UUID/partition syntax.
CREATE TABLE user_theme (
    id            VARCHAR(64)    NOT NULL,
    user_id       VARCHAR(255)   NOT NULL,
    app_id        VARCHAR(128)   NOT NULL,
    name          VARCHAR(256)   NOT NULL,
    document_json VARCHAR(65536) NOT NULL,
    revision      BIGINT         NOT NULL,
    modified_ms   BIGINT         NOT NULL,
    PRIMARY KEY (user_id, app_id, id)
);

-- The list() access path: all of a user's themes for one app.
CREATE INDEX idx_user_theme_owner ON user_theme (user_id, app_id);
