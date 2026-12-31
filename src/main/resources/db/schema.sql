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


-- Isolated receiver protocol ledger for offline contract fixtures; never use as production SDK.
CREATE TABLE IF NOT EXISTS fixture_receiver_lane (
    lane_id VARCHAR(128) PRIMARY KEY,
    consumed_sequence BIGINT NOT NULL DEFAULT 0,
    baseline_sequence BIGINT NOT NULL DEFAULT 0,
    pending_sequence BIGINT,
    pending_batch VARCHAR(128),
    accepted_epoch BIGINT NOT NULL DEFAULT 0,
    manifest_digest CHAR(64),
    expected_batches INTEGER,
    CHECK (consumed_sequence >= baseline_sequence),
    CHECK ((pending_sequence IS NULL AND pending_batch IS NULL AND manifest_digest IS NULL AND expected_batches IS NULL)
        OR (pending_sequence = consumed_sequence + 1 AND pending_batch IS NOT NULL
            AND manifest_digest IS NOT NULL AND expected_batches >= 0))
);
CREATE TABLE IF NOT EXISTS fixture_receiver_batch (
    lane_id VARCHAR(128) NOT NULL REFERENCES fixture_receiver_lane(lane_id),
    delivery_sequence BIGINT NOT NULL,
    ordinal INTEGER NOT NULL CHECK (ordinal >= 0),
    digest CHAR(64) NOT NULL,
    PRIMARY KEY (lane_id,delivery_sequence,ordinal)
);
CREATE TABLE IF NOT EXISTS fixture_receiver_event (
    lane_id VARCHAR(128) NOT NULL REFERENCES fixture_receiver_lane(lane_id),
    delivery_sequence BIGINT NOT NULL,
    event_id CHAR(64) NOT NULL,
    payload_digest CHAR(64) NOT NULL,
    ordinal INTEGER NOT NULL CHECK (ordinal >= 0),
    PRIMARY KEY (lane_id,delivery_sequence,event_id)
);
CREATE TABLE IF NOT EXISTS fixture_receiver_terminal (
    lane_id VARCHAR(128) NOT NULL REFERENCES fixture_receiver_lane(lane_id),
    delivery_sequence BIGINT NOT NULL,
    batch_id VARCHAR(128) NOT NULL,
    kind VARCHAR(16) NOT NULL CHECK (kind IN ('FINISHED','ABORTED')),
    digest CHAR(64) NOT NULL,
    receipt_id VARCHAR(128) NOT NULL UNIQUE,
    PRIMARY KEY(lane_id,delivery_sequence)
);


-- EDA-side lane state. Delivery sequence consumed by FINISHED or ABORTED, baseline only FINISHED.
CREATE TABLE IF NOT EXISTS eda_lane_state (
    lane_id CHAR(64) PRIMARY KEY,
    source_id VARCHAR(128) NOT NULL,
    scope_key VARCHAR(256) NOT NULL,
    target_id VARCHAR(128) NOT NULL,
    active_generation BIGINT NOT NULL CHECK (active_generation > 0),
    last_consumed_sequence BIGINT NOT NULL DEFAULT 0,
    last_baseline_sequence BIGINT NOT NULL DEFAULT 0,
    pending_run_id BIGINT,
    pending_sequence BIGINT,
    pending_batch_id VARCHAR(128),
    epoch BIGINT NOT NULL DEFAULT 0,
    plan_digest CHAR(64),
    manifest_digest CHAR(64),
    expected_batches INTEGER,
    snapshot_id VARCHAR(128),
    previous_snapshot_id VARCHAR(128),
    owner_token VARCHAR(128),
    lease_until TIMESTAMP WITH TIME ZONE,
    UNIQUE(source_id,scope_key,target_id),
    CHECK(last_consumed_sequence >= last_baseline_sequence),
    CHECK((pending_run_id IS NULL AND pending_sequence IS NULL AND pending_batch_id IS NULL AND plan_digest IS NULL)
       OR (pending_run_id IS NOT NULL AND pending_sequence = last_consumed_sequence + 1
           AND pending_batch_id IS NOT NULL AND plan_digest IS NOT NULL)),
    CHECK((owner_token IS NULL AND lease_until IS NULL) OR (owner_token IS NOT NULL AND lease_until IS NOT NULL)),
    CHECK((manifest_digest IS NULL AND expected_batches IS NULL AND snapshot_id IS NULL)
       OR (manifest_digest IS NOT NULL AND expected_batches >= 0 AND snapshot_id IS NOT NULL))
);
CREATE TABLE IF NOT EXISTS eda_delivery_terminal (
    lane_id CHAR(64) NOT NULL REFERENCES eda_lane_state(lane_id),
    delivery_sequence BIGINT NOT NULL,
    run_id BIGINT NOT NULL,
    batch_id VARCHAR(128) NOT NULL,
    kind VARCHAR(16) NOT NULL CHECK(kind IN ('FINISHED','ABORTED')),
    digest CHAR(64) NOT NULL,
    receipt_id VARCHAR(128) NOT NULL,
    PRIMARY KEY(lane_id,delivery_sequence),
    UNIQUE(run_id),
    UNIQUE(receipt_id)
);


-- Frozen expected ordinal digests must be verified BEFORE an effect is applied.
CREATE TABLE IF NOT EXISTS fixture_receiver_expected (
    lane_id VARCHAR(128) NOT NULL REFERENCES fixture_receiver_lane(lane_id),
    delivery_sequence BIGINT NOT NULL,
    ordinal INTEGER NOT NULL CHECK (ordinal >= 0),
    digest CHAR(64) NOT NULL,
    PRIMARY KEY (lane_id,delivery_sequence,ordinal)
);


-- Durable plan for the offline fixture pipeline (stable request UUID, exact upload reference).
CREATE TABLE IF NOT EXISTS eda_fixture_plan (
    run_id BIGINT PRIMARY KEY REFERENCES extraction_run(id),
    request_id VARCHAR(128) NOT NULL UNIQUE,
    request_json TEXT NOT NULL,
    plan_digest CHAR(64) NOT NULL
);


-- A service run remains bound to exactly one lane across all attempts and terminal receipts.
CREATE TABLE IF NOT EXISTS eda_lane_run_binding (
    run_id BIGINT PRIMARY KEY,
    lane_id CHAR(64) NOT NULL REFERENCES eda_lane_state(lane_id)
);


-- Compatibility migration for independent resource/relationship change subjects.
ALTER TABLE external_change ADD COLUMN IF NOT EXISTS target_container_key VARCHAR(512);
ALTER TABLE external_change ADD COLUMN IF NOT EXISTS relation_direction VARCHAR(32);
ALTER TABLE external_change ADD COLUMN IF NOT EXISTS relation_id VARCHAR(255);
ALTER TABLE external_change ADD COLUMN IF NOT EXISTS target_version VARCHAR(128);
ALTER TABLE external_change ADD COLUMN IF NOT EXISTS target_visibility VARCHAR(16);


-- Durable acceptance FIFO; legacy fixture plans without these fields require migration/reacceptance.
ALTER TABLE eda_lane_state ADD COLUMN IF NOT EXISTS last_accepted_order BIGINT NOT NULL DEFAULT 0;
ALTER TABLE eda_fixture_plan ADD COLUMN IF NOT EXISTS lane_id CHAR(64);
ALTER TABLE eda_fixture_plan ADD COLUMN IF NOT EXISTS accepted_order BIGINT;
CREATE UNIQUE INDEX IF NOT EXISTS uk_fixture_plan_lane_order ON eda_fixture_plan(lane_id,accepted_order);


-- Phase ordering for independently staged change subjects, with exclusive keyset pagination.
ALTER TABLE external_change ADD COLUMN IF NOT EXISTS delivery_phase INTEGER;
UPDATE external_change SET delivery_phase=CASE WHEN subject_type='RESOURCE' AND change_type='DELETE' THEN 3
    WHEN subject_type='RESOURCE' THEN 0 WHEN change_type='DELETE' THEN 1 ELSE 2 END WHERE delivery_phase IS NULL;
ALTER TABLE external_change ALTER COLUMN delivery_phase SET NOT NULL;
CREATE INDEX IF NOT EXISTS idx_external_change_phase ON external_change(run_id,delivery_phase,id);


-- Scoped client idempotency key is not the service's globally generated request UUID.
CREATE TABLE IF NOT EXISTS eda_request_idempotency (
    principal_id VARCHAR(128) NOT NULL,
    operation VARCHAR(64) NOT NULL,
    lane_id CHAR(64) NOT NULL REFERENCES eda_lane_state(lane_id),
    client_key_digest CHAR(64) NOT NULL,
    request_digest CHAR(64) NOT NULL,
    service_request_id VARCHAR(128) NOT NULL UNIQUE REFERENCES eda_fixture_plan(request_id),
    run_id BIGINT NOT NULL UNIQUE REFERENCES extraction_run(id),
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(),
    PRIMARY KEY(principal_id,operation,lane_id,client_key_digest)
);


-- Target attribution for legacy reads: NULL is intentionally denied, not assigned to fixture.
ALTER TABLE eda_fixture_plan ADD COLUMN IF NOT EXISTS bundle_ref VARCHAR(128);
ALTER TABLE acquisition_request ADD COLUMN IF NOT EXISTS delivery_target_id VARCHAR(128);
CREATE INDEX IF NOT EXISTS idx_fixture_plan_bundle ON eda_fixture_plan(bundle_ref);

-- Product control plane. Runtime payloads and checkpoints remain owned by the engines.
CREATE TABLE IF NOT EXISTS eda_pipeline (
    id VARCHAR(36) PRIMARY KEY,
    engine VARCHAR(40) NOT NULL,
    source_id VARCHAR(128) NOT NULL,
    scope_key VARCHAR(256) NOT NULL,
    access_mode VARCHAR(16) NOT NULL,
    target_id VARCHAR(128) NOT NULL,
    revision INTEGER NOT NULL CHECK (revision > 0),
    active_revision INTEGER,
    CHECK (active_revision IS NULL OR active_revision BETWEEN 1 AND revision)
);
CREATE TABLE IF NOT EXISTS eda_pipeline_revision (
    pipeline_id VARCHAR(36) NOT NULL REFERENCES eda_pipeline(id),
    revision INTEGER NOT NULL,
    title VARCHAR(120) NOT NULL,
    description VARCHAR(1000) NOT NULL,
    binding_version VARCHAR(64) NOT NULL,
    action VARCHAR(16) NOT NULL CHECK (action IN ('DRAFT','PUBLISHED','DISABLED')),
    actor VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY(pipeline_id, revision)
);
CREATE TABLE IF NOT EXISTS eda_pipeline_run (
    pipeline_id VARCHAR(36) NOT NULL,
    id VARCHAR(36) NOT NULL,
    revision INTEGER NOT NULL,
    actor VARCHAR(128) NOT NULL,
    native_id VARCHAR(128),
    sequence_no BIGINT,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY(pipeline_id, id),
    FOREIGN KEY(pipeline_id,revision) REFERENCES eda_pipeline_revision(pipeline_id,revision)
);
CREATE INDEX IF NOT EXISTS ix_pipeline_route ON eda_pipeline(engine,source_id,scope_key,access_mode,target_id);
CREATE INDEX IF NOT EXISTS ix_pipeline_run ON eda_pipeline_run(pipeline_id,created_at);

-- Stage 2 MVP product data plane & no-code catalog.
CREATE TABLE IF NOT EXISTS eda_datasource (
    id VARCHAR(128) PRIMARY KEY,
    scope_key VARCHAR(256) NOT NULL,
    kind VARCHAR(32) NOT NULL CHECK (kind IN ('POSTGRES_JDBC','REST_JSON')),
    title VARCHAR(120) NOT NULL,
    description VARCHAR(1000) NOT NULL,
    resource_type VARCHAR(128) NOT NULL,
    config_json TEXT NOT NULL,
    revision INTEGER NOT NULL CHECK (revision > 0),
    active_revision INTEGER,
    registration_version CHAR(64),
    updated_by VARCHAR(128) NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK (active_revision IS NULL OR active_revision BETWEEN 1 AND revision)
);
CREATE TABLE IF NOT EXISTS eda_datasource_revision (
    datasource_id VARCHAR(128) NOT NULL REFERENCES eda_datasource(id),
    revision INTEGER NOT NULL,
    scope_key VARCHAR(256) NOT NULL,
    kind VARCHAR(32) NOT NULL CHECK (kind IN ('POSTGRES_JDBC','REST_JSON')),
    title VARCHAR(120) NOT NULL,
    description VARCHAR(1000) NOT NULL,
    resource_type VARCHAR(128) NOT NULL,
    config_json TEXT NOT NULL,
    config_digest CHAR(64) NOT NULL,
    action VARCHAR(16) NOT NULL CHECK (action IN ('DRAFT','PUBLISHED','DISABLED')),
    actor VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (datasource_id, revision)
);
CREATE TABLE IF NOT EXISTS eda_data_model (
    id VARCHAR(128) PRIMARY KEY,
    title VARCHAR(120) NOT NULL,
    description VARCHAR(1000) NOT NULL,
    container_key VARCHAR(256) NOT NULL,
    resource_type VARCHAR(128) NOT NULL,
    fields_json TEXT NOT NULL,
    revision INTEGER NOT NULL CHECK (revision > 0),
    active_revision INTEGER,
    model_digest CHAR(64),
    updated_by VARCHAR(128) NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK (active_revision IS NULL OR active_revision BETWEEN 1 AND revision)
);
CREATE TABLE IF NOT EXISTS eda_data_model_revision (
    model_id VARCHAR(128) NOT NULL REFERENCES eda_data_model(id),
    revision INTEGER NOT NULL,
    title VARCHAR(120) NOT NULL,
    description VARCHAR(1000) NOT NULL,
    container_key VARCHAR(256) NOT NULL,
    resource_type VARCHAR(128) NOT NULL,
    fields_json TEXT NOT NULL,
    model_digest CHAR(64) NOT NULL,
    action VARCHAR(16) NOT NULL CHECK (action IN ('DRAFT','PUBLISHED','DISABLED')),
    actor VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (model_id, revision)
);
CREATE TABLE IF NOT EXISTS eda_mvp_route_binding (
    id VARCHAR(128) PRIMARY KEY,
    datasource_id VARCHAR(128) NOT NULL REFERENCES eda_datasource(id),
    scope_key VARCHAR(256) NOT NULL,
    access_mode VARCHAR(16) NOT NULL,
    target_id VARCHAR(128) NOT NULL,
    model_id VARCHAR(128) NOT NULL REFERENCES eda_data_model(id),
    source_version CHAR(64) NOT NULL,
    model_digest CHAR(64) NOT NULL,
    mapping_json TEXT NOT NULL,
    mapping_digest CHAR(64) NOT NULL,
    binding_digest CHAR(64) NOT NULL,
    revision INTEGER NOT NULL CHECK (revision > 0),
    updated_by VARCHAR(128) NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (datasource_id, scope_key, target_id)
);
CREATE TABLE IF NOT EXISTS eda_mvp_checkpoint (
    binding_id VARCHAR(128) PRIMARY KEY REFERENCES eda_mvp_route_binding(id),
    last_ordinal BIGINT NOT NULL DEFAULT 0,
    last_sequence BIGINT NOT NULL DEFAULT 0,
    projection_digest CHAR(64),
    projection_hex TEXT,
    last_receipt_id VARCHAR(128),
    captured_at TIMESTAMP WITH TIME ZONE
);
CREATE TABLE IF NOT EXISTS eda_mvp_observation_history (
    run_id VARCHAR(64) PRIMARY KEY,
    binding_id VARCHAR(128) NOT NULL REFERENCES eda_mvp_route_binding(id),
    idempotency_key VARCHAR(128) NOT NULL,
    actor VARCHAR(128) NOT NULL,
    sequence_no BIGINT NOT NULL,
    source_version CHAR(64) NOT NULL,
    source_ordinal BIGINT NOT NULL,
    source_revision VARCHAR(96) NOT NULL,
    source_digest CHAR(64) NOT NULL,
    coverage_digest CHAR(64) NOT NULL,
    mapping_digest CHAR(64) NOT NULL,
    target_digest CHAR(64) NOT NULL,
    upserted_count INTEGER NOT NULL,
    deleted_count INTEGER NOT NULL,
    state VARCHAR(32) NOT NULL,
    receipt_id VARCHAR(128) NOT NULL,
    captured_at TIMESTAMP WITH TIME ZONE NOT NULL,
    UNIQUE (binding_id, idempotency_key),
    UNIQUE (binding_id, sequence_no)
);
CREATE TABLE IF NOT EXISTS eda_canonical_record (
    model_id VARCHAR(128) NOT NULL REFERENCES eda_data_model(id),
    source_id VARCHAR(128) NOT NULL,
    scope_key VARCHAR(256) NOT NULL,
    container_key VARCHAR(256) NOT NULL,
    resource_type VARCHAR(128) NOT NULL,
    record_id VARCHAR(256) NOT NULL,
    fields_json TEXT NOT NULL,
    payload_hex TEXT NOT NULL,
    source_version CHAR(64) NOT NULL,
    mapping_digest CHAR(64) NOT NULL,
    sequence_no BIGINT NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    PRIMARY KEY (model_id, source_id, scope_key, record_id)
);
CREATE INDEX IF NOT EXISTS ix_canonical_model_updated ON eda_canonical_record(model_id, updated_at, record_id);
CREATE INDEX IF NOT EXISTS ix_canonical_model_record ON eda_canonical_record(model_id, record_id, source_id, scope_key);
CREATE TABLE IF NOT EXISTS eda_association_rule (
    id VARCHAR(128) PRIMARY KEY,
    title VARCHAR(120) NOT NULL,
    description VARCHAR(1000) NOT NULL,
    left_binding_id VARCHAR(128) NOT NULL REFERENCES eda_mvp_route_binding(id),
    right_binding_id VARCHAR(128) NOT NULL REFERENCES eda_mvp_route_binding(id),
    cardinality VARCHAR(32) NOT NULL CHECK (cardinality IN ('ONE_TO_ONE','ONE_TO_MANY','MANY_TO_ONE')),
    missing_policy VARCHAR(32) NOT NULL CHECK (missing_policy IN ('QUARANTINE','ALLOW_UNMATCHED')),
    unmatched_policy VARCHAR(32) NOT NULL CHECK (unmatched_policy IN ('QUARANTINE','ALLOW_UNMATCHED')),
    field_pairs_json TEXT NOT NULL,
    rule_version CHAR(64) NOT NULL,
    revision INTEGER NOT NULL CHECK (revision > 0),
    active BOOLEAN NOT NULL DEFAULT TRUE,
    updated_by VARCHAR(128) NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE TABLE IF NOT EXISTS eda_association_snapshot (
    rule_id VARCHAR(128) PRIMARY KEY REFERENCES eda_association_rule(id),
    rule_version CHAR(64) NOT NULL,
    vector_digest CHAR(64) NOT NULL,
    left_sequence BIGINT NOT NULL,
    right_sequence BIGINT NOT NULL,
    left_digest CHAR(64) NOT NULL,
    right_digest CHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    reason VARCHAR(64),
    matched_count INTEGER NOT NULL,
    unmatched_left INTEGER NOT NULL,
    unmatched_right INTEGER NOT NULL,
    evaluated_at TIMESTAMP WITH TIME ZONE NOT NULL
);
CREATE TABLE IF NOT EXISTS eda_association_edge (
    rule_id VARCHAR(128) NOT NULL REFERENCES eda_association_rule(id),
    edge_id CHAR(64) NOT NULL,
    rule_version CHAR(64) NOT NULL,
    left_model_id VARCHAR(128) NOT NULL,
    left_source_id VARCHAR(128) NOT NULL,
    left_scope_key VARCHAR(256) NOT NULL,
    left_record_id VARCHAR(256) NOT NULL,
    right_model_id VARCHAR(128) NOT NULL,
    right_source_id VARCHAR(128) NOT NULL,
    right_scope_key VARCHAR(256) NOT NULL,
    right_record_id VARCHAR(256) NOT NULL,
    evaluated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    PRIMARY KEY (rule_id, edge_id)
);
CREATE INDEX IF NOT EXISTS ix_assoc_left ON eda_association_edge(left_model_id, left_source_id, left_scope_key, left_record_id);
CREATE INDEX IF NOT EXISTS ix_assoc_right ON eda_association_edge(right_model_id, right_source_id, right_scope_key, right_record_id);
CREATE TABLE IF NOT EXISTS eda_pipeline_schedule (
    pipeline_id VARCHAR(36) PRIMARY KEY REFERENCES eda_pipeline(id),
    enabled BOOLEAN NOT NULL,
    anchor_epoch BIGINT NOT NULL,
    interval_seconds BIGINT NOT NULL CHECK (interval_seconds >= 60),
    max_lateness_seconds BIGINT NOT NULL CHECK (max_lateness_seconds > 0),
    service_actor VARCHAR(128) NOT NULL,
    last_occurrence_epoch BIGINT,
    last_run_id VARCHAR(36),
    last_status VARCHAR(32),
    updated_by VARCHAR(128) NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE TABLE IF NOT EXISTS eda_task_occurrence (
    occurrence_key CHAR(64) PRIMARY KEY,
    pipeline_id VARCHAR(36) NOT NULL REFERENCES eda_pipeline(id),
    occurrence_epoch BIGINT NOT NULL,
    task_version CHAR(64) NOT NULL,
    descriptor_digest CHAR(64) NOT NULL,
    actor VARCHAR(128) NOT NULL,
    request_id VARCHAR(36) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (pipeline_id, occurrence_epoch)
);
