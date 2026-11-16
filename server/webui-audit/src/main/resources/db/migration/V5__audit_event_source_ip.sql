-- The socket's source address (ADR-0053), as the container's forwarded-header policy resolved it.
-- '' when a row has no one socket (command.outcome, auth.failure.window) and for every row written before
-- this migration; 'invalid' when the container's value was not an IP literal. 64 = the longest value the
-- server keeps (SourceAddress.MAX_LENGTH). Standard SQL: the same statement runs on H2 and PostgreSQL, and
-- on PostgreSQL a constant default makes it a metadata-only change.
ALTER TABLE audit_event ADD COLUMN source_ip VARCHAR(64) DEFAULT '' NOT NULL;
