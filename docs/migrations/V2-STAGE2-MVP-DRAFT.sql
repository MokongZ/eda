-- Stage 2 MVP product data plane & no-code catalog migration for PostgreSQL.
-- Execute in one PostgreSQL transaction after V2-STAGE1-CONTROL-DRAFT.sql.
CREATE TABLE eda_mvp_schema_version (
  singleton SMALLINT PRIMARY KEY CHECK(singleton=1),
  version_name VARCHAR(64) NOT NULL CHECK(version_name='v2-stage2-mvp')
);

CREATE TABLE eda_datasource (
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

CREATE TABLE eda_datasource_revision (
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

CREATE TABLE eda_data_model (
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

CREATE TABLE eda_data_model_revision (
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

CREATE TABLE eda_mvp_route_binding (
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

CREATE TABLE eda_mvp_checkpoint (
  binding_id VARCHAR(128) PRIMARY KEY REFERENCES eda_mvp_route_binding(id),
  last_ordinal BIGINT NOT NULL DEFAULT 0,
  last_sequence BIGINT NOT NULL DEFAULT 0,
  projection_digest CHAR(64),
  projection_hex TEXT,
  last_receipt_id VARCHAR(128),
  captured_at TIMESTAMP WITH TIME ZONE
);

CREATE TABLE eda_mvp_observation_history (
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

CREATE TABLE eda_canonical_record (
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

CREATE INDEX ix_canonical_model_updated ON eda_canonical_record(model_id, updated_at DESC, record_id);
CREATE INDEX ix_canonical_model_record ON eda_canonical_record(model_id, record_id, source_id, scope_key);

CREATE TABLE eda_association_rule (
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

CREATE TABLE eda_association_snapshot (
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

CREATE TABLE eda_association_edge (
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

CREATE INDEX ix_assoc_left ON eda_association_edge(left_model_id, left_source_id, left_scope_key, left_record_id);
CREATE INDEX ix_assoc_right ON eda_association_edge(right_model_id, right_source_id, right_scope_key, right_record_id);

CREATE TABLE eda_pipeline_schedule (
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

CREATE TABLE eda_task_occurrence (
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

INSERT INTO eda_mvp_schema_version VALUES (1, 'v2-stage2-mvp');
