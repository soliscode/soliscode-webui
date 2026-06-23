-- Test-only migration: proves FlywayMigrations.migrate applies classpath db/migration to a
-- DataSources.hikari pool (the substrate the audit + future repos build on).
CREATE TABLE substrate_probe (
    id VARCHAR(36) NOT NULL PRIMARY KEY
);
