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


-- ============================================================================
-- EDA Platform Vertical Slice (M1-Lite: multi-instance ingest, receipt dedup,
-- mapping/quarantine, cross-system linking, manual decisions, and traceability)
-- ============================================================================

CREATE TABLE IF NOT EXISTS eda_instance
(
    id             BIGSERIAL PRIMARY KEY,
    instance_key   VARCHAR(128) NOT NULL,
    project_code   VARCHAR(128) NOT NULL,
    connector_type VARCHAR(64)  NOT NULL,
    base_url       VARCHAR(512),
    scope_key      VARCHAR(256) NOT NULL,
    stream_key     VARCHAR(128) NOT NULL,
    enabled        BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at     TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(),
    CONSTRAINT uk_eda_instance UNIQUE (project_code, instance_key)
);

CREATE TABLE IF NOT EXISTS eda_batch
(
    id             BIGSERIAL PRIMARY KEY,
    project_code   VARCHAR(128) NOT NULL,
    instance_key   VARCHAR(128) NOT NULL,
    scope_key      VARCHAR(256) NOT NULL,
    stream_key     VARCHAR(128) NOT NULL,
    batch_key      VARCHAR(256) NOT NULL,
    kind           VARCHAR(16)  NOT NULL, -- FULL / DELTA / EVENT
    channel        VARCHAR(16)  NOT NULL, -- PULL / PUSH
    window_version VARCHAR(128),
    declared_count BIGINT       NOT NULL DEFAULT 0,
    valid_count    BIGINT       NOT NULL DEFAULT 0,
    issue_count    BIGINT       NOT NULL DEFAULT 0,
    complete       BOOLEAN      NOT NULL DEFAULT FALSE,
    digest         CHAR(64),
    status         VARCHAR(16)  NOT NULL, -- STAGED / PUBLISHED / REVIEW / REJECTED / FAILED
    error_message  TEXT,
    created_at     TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(),
    CONSTRAINT uk_eda_batch UNIQUE (project_code, instance_key, scope_key, stream_key, batch_key)
);
CREATE INDEX IF NOT EXISTS idx_eda_batch_proj
    ON eda_batch (project_code, id DESC);

CREATE TABLE IF NOT EXISTS eda_receipt
(
    id           BIGSERIAL PRIMARY KEY,
    project_code VARCHAR(128) NOT NULL,
    instance_key VARCHAR(128) NOT NULL,
    scope_key    VARCHAR(256) NOT NULL,
    stream_key   VARCHAR(128) NOT NULL,
    event_id     VARCHAR(256) NOT NULL,
    revision     BIGINT,
    digest       CHAR(64)     NOT NULL,
    outcome      VARCHAR(16)  NOT NULL, -- APPLIED / DUPLICATE / STALE / CONFLICT / REVIEW
    batch_id     BIGINT,
    message      TEXT,
    created_at   TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(),
    CONSTRAINT uk_eda_receipt UNIQUE (project_code, instance_key, scope_key, stream_key, event_id)
);

CREATE TABLE IF NOT EXISTS eda_entity
(
    id              BIGSERIAL PRIMARY KEY,
    project_code    VARCHAR(128) NOT NULL,
    entity_type     VARCHAR(64)  NOT NULL, -- REQUIREMENT / TASK
    instance_key    VARCHAR(128) NOT NULL,
    scope_key       VARCHAR(256) NOT NULL,
    stream_key      VARCHAR(128) NOT NULL,
    container_key   VARCHAR(256) NOT NULL,
    external_id     VARCHAR(256) NOT NULL,
    code            VARCHAR(256),
    title           TEXT,
    req_ref         VARCHAR(256),
    status          VARCHAR(64),
    source_revision BIGINT,
    source_version  VARCHAR(128),
    batch_id        BIGINT,
    raw_json        TEXT         NOT NULL,
    mapped_json     TEXT         NOT NULL,
    deleted         BOOLEAN      NOT NULL DEFAULT FALSE,
    version_seq     INT          NOT NULL DEFAULT 1,
    updated_at      TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(),
    CONSTRAINT uk_eda_entity UNIQUE (project_code, instance_key, scope_key, stream_key, container_key, external_id)
);
CREATE INDEX IF NOT EXISTS idx_eda_entity_match
    ON eda_entity (project_code, entity_type, code);

CREATE TABLE IF NOT EXISTS eda_quality_issue
(
    id             BIGSERIAL PRIMARY KEY,
    project_code   VARCHAR(128) NOT NULL,
    batch_id       BIGINT,
    instance_key   VARCHAR(128) NOT NULL,
    record_ref     VARCHAR(256) NOT NULL,
    field_path     VARCHAR(256) NOT NULL,
    expected_type  VARCHAR(64)  NOT NULL,
    actual_value   TEXT,
    reason         TEXT         NOT NULL,
    status         VARCHAR(16)  NOT NULL, -- OPEN / RESOLVED
    raw_json       TEXT         NOT NULL,
    created_at     TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_eda_issue_proj
    ON eda_quality_issue (project_code, id DESC);

CREATE TABLE IF NOT EXISTS eda_relation_rule
(
    id               BIGSERIAL PRIMARY KEY,
    project_code     VARCHAR(128) NOT NULL,
    rule_key         VARCHAR(128) NOT NULL,
    name             VARCHAR(256) NOT NULL,
    from_type        VARCHAR(64)  NOT NULL,
    to_type          VARCHAR(64)  NOT NULL,
    relation_type    VARCHAR(128) NOT NULL,
    cardinality      VARCHAR(16)  NOT NULL, -- 1:N
    match_from_field VARCHAR(128) NOT NULL,
    match_to_field   VARCHAR(128) NOT NULL,
    version          VARCHAR(64)  NOT NULL,
    active           BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at       TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(),
    CONSTRAINT uk_eda_rule UNIQUE (project_code, rule_key)
);

CREATE TABLE IF NOT EXISTS eda_relation
(
    id             BIGSERIAL PRIMARY KEY,
    project_code   VARCHAR(128) NOT NULL,
    relation_type  VARCHAR(128) NOT NULL,
    from_entity_id BIGINT       NOT NULL,
    to_entity_id   BIGINT       NOT NULL,
    origin         VARCHAR(16)  NOT NULL, -- AUTO / LOCKED
    rule_key       VARCHAR(128) NOT NULL,
    rule_version   VARCHAR(64)  NOT NULL,
    active         BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at     TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(),
    expired_at     TIMESTAMP WITH TIME ZONE,
    CONSTRAINT uk_eda_relation UNIQUE (project_code, relation_type, from_entity_id, to_entity_id)
);
CREATE INDEX IF NOT EXISTS idx_eda_relation_from
    ON eda_relation (project_code, from_entity_id, active);
CREATE INDEX IF NOT EXISTS idx_eda_relation_to
    ON eda_relation (project_code, to_entity_id, active);

CREATE TABLE IF NOT EXISTS eda_relation_decision
(
    id             BIGSERIAL PRIMARY KEY,
    project_code   VARCHAR(128) NOT NULL,
    relation_type  VARCHAR(128) NOT NULL,
    to_entity_id   BIGINT       NOT NULL,
    from_entity_id BIGINT       NOT NULL,
    decision       VARCHAR(16)  NOT NULL, -- LOCK / EXCLUDE
    actor          VARCHAR(128) NOT NULL,
    reason         TEXT,
    active         BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at     TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_eda_decision_to
    ON eda_relation_decision (project_code, to_entity_id, active);


-- ============================================================================
-- Low-code versioned rule definitions (DRAFT -> PUBLISHED -> rollback via new version)
-- ============================================================================

CREATE TABLE IF NOT EXISTS eda_rule_definition
(
    id               BIGSERIAL PRIMARY KEY,
    project_code     VARCHAR(128) NOT NULL,
    kind             VARCHAR(32)  NOT NULL, -- MAPPING / RELATION
    rule_key         VARCHAR(128) NOT NULL, -- req-map / task-map / req-by-task
    version_no       INT          NOT NULL,
    version_label    VARCHAR(32)  NOT NULL, -- v1 / v2 / v3 ...
    status           VARCHAR(16)  NOT NULL, -- DRAFT / PUBLISHED
    active           BOOLEAN      NOT NULL DEFAULT FALSE,
    body_json        TEXT         NOT NULL,
    digest           CHAR(64)     NOT NULL,
    based_on_version VARCHAR(32),
    published_by     VARCHAR(128),
    note             TEXT,
    created_at       TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(),
    published_at     TIMESTAMP WITH TIME ZONE,
    CONSTRAINT uk_eda_rule_def UNIQUE (project_code, kind, rule_key, version_no)
);
CREATE INDEX IF NOT EXISTS idx_eda_rule_def_active
    ON eda_rule_definition (project_code, kind, rule_key, active);
