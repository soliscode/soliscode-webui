-- Notification history (notification-service.md §Persistence; #51). One row per audience principal:
-- (user_id='', role='') = audience ALL; role rows and user rows carry their principal, the other column
-- empty. Empty string, NOT NULL — the principal participates in the primary key, and NULLs are distinct
-- in SQL unique keys (a nullable principal would let duplicate ALL rows through on PostgreSQL).
-- The PK makes append idempotent under at-least-once bus redelivery. Standard SQL only — the identical
-- migration runs on H2 (dev/CI) and PostgreSQL (prod), the portability gate. Retention (count cap per
-- principal + age sweep) is enforced by the repository, not the schema.
CREATE TABLE notification_history (
    id         VARCHAR(64)   NOT NULL,
    user_id    VARCHAR(255)  NOT NULL,
    role       VARCHAR(255)  NOT NULL,
    app_id     VARCHAR(128)  NOT NULL,
    event_json VARCHAR(8192) NOT NULL,
    server_ts  BIGINT        NOT NULL,
    PRIMARY KEY (id, user_id, role)
);

CREATE INDEX idx_notif_hist_principal_ts ON notification_history (user_id, role, server_ts);
CREATE INDEX idx_notif_hist_app_ts ON notification_history (app_id, server_ts);
CREATE INDEX idx_notif_hist_ts ON notification_history (server_ts);
