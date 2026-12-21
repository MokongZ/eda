-- ============================================================================
-- EDA Core Schema (idempotent, compatible with PostgreSQL 15+ and H2 PG mode)
--   5 core tables:
--     1. extraction_run
--     2. snapshot
--     3. extraction_checkpoint
--     4. external_change
--     5. acquisition_request
-- ============================================================================

CREATE TABLE IF NOT EXISTS extraction_run
(
    id                   BIGSERIAL PRIMARY KEY,
    data_source_id       VARCHAR(128) NOT NULL,
    scope_key            VARCHAR(256) NOT NULL,
    extraction_type      VARCHAR(16)  NOT NULL,
    trigger_type         VARCHAR(16)  NOT NULL,
    snapshot_id          VARCHAR(128),
    previous_snapshot_id VARCHAR(128),
    started_at           TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(),
    finished_at          TIMESTAMP WITH TIME ZONE,
    status               VARCHAR(16)  NOT NULL,
    records_created      BIGINT       NOT NULL DEFAULT 0,
    records_updated      BIGINT       NOT NULL DEFAULT 0,
    records_deleted      BIGINT       NOT NULL DEFAULT 0,
    error_message        TEXT
);
CREATE INDEX IF NOT EXISTS idx_extraction_run_ds
    ON extraction_run (data_source_id, scope_key, started_at DESC);

CREATE TABLE IF NOT EXISTS snapshot
(
    snapshot_id      VARCHAR(128) PRIMARY KEY,
    run_id           BIGINT       NOT NULL REFERENCES extraction_run (id),
    data_source_id   VARCHAR(128) NOT NULL,
    scope_key        VARCHAR(256) NOT NULL,
    status           VARCHAR(16)  NOT NULL,
    storage_location TEXT         NOT NULL,
    checksum         CHAR(64),
    resource_count   BIGINT       NOT NULL DEFAULT 0,
    relation_count   BIGINT       NOT NULL DEFAULT 0,
    source_version   VARCHAR(128),
    created_at       TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(),
    completed_at     TIMESTAMP WITH TIME ZONE
);
CREATE INDEX IF NOT EXISTS idx_snapshot_ds
    ON snapshot (data_source_id, scope_key, created_at DESC);

CREATE TABLE IF NOT EXISTS extraction_checkpoint
(
    id                         BIGSERIAL PRIMARY KEY,
    data_source_id             VARCHAR(128) NOT NULL,
    scope_key                  VARCHAR(256) NOT NULL,
    access_mode                VARCHAR(16)  NOT NULL,
    checkpoint_type            VARCHAR(16)  NOT NULL,
    position                   TEXT,
    last_success_snapshot_id   VARCHAR(128),
    last_attempted_snapshot_id VARCHAR(128),
    last_run_id                BIGINT,
    status                     VARCHAR(16)  NOT NULL,
    error_message              TEXT,
    updated_at                 TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(),
    CONSTRAINT uk_checkpoint UNIQUE (data_source_id, scope_key, access_mode)
);

CREATE TABLE IF NOT EXISTS external_change
(
    id                   BIGSERIAL PRIMARY KEY,
    run_id               BIGINT       NOT NULL REFERENCES extraction_run (id) ON DELETE CASCADE,
    subject_type         VARCHAR(16)  NOT NULL,
    change_type          VARCHAR(8)   NOT NULL,
    source_system        VARCHAR(64)  NOT NULL,
    source_instance_id   VARCHAR(128) NOT NULL,
    resource_type        VARCHAR(64),
    container_key        VARCHAR(512),
    external_id          VARCHAR(255),
    target_resource_type VARCHAR(64),
    target_external_id   VARCHAR(255),
    relation_type        VARCHAR(128),
    before_hash          CHAR(64),
    after_hash           CHAR(64),
    payload_ref          VARCHAR(255)
);
CREATE INDEX IF NOT EXISTS idx_external_change_run
    ON external_change (run_id);
CREATE INDEX IF NOT EXISTS idx_external_change_audit
    ON external_change (source_instance_id, container_key, external_id, change_type, run_id);

CREATE TABLE IF NOT EXISTS acquisition_request
(
    id             BIGSERIAL PRIMARY KEY,
    data_source_id VARCHAR(128) NOT NULL,
    scope_key      VARCHAR(512) NOT NULL,
    trigger_type   VARCHAR(32)  NOT NULL,
    outcome        VARCHAR(32)  NOT NULL,
    run_id         BIGINT,
    message        VARCHAR(1024),
    requested_at   TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_acquisition_request_recent
    ON acquisition_request (id DESC);
CREATE INDEX IF NOT EXISTS idx_acquisition_request_scope
    ON acquisition_request (data_source_id, scope_key, id DESC);
