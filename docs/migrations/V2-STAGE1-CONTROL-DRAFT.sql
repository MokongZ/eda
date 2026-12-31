-- Stage 1 product control plane migration for PostgreSQL.
-- Execute in one PostgreSQL transaction. Never apply unreviewed to a production database.
CREATE TABLE eda_control_schema_version (
  singleton SMALLINT PRIMARY KEY CHECK(singleton=1),
  version_name VARCHAR(64) NOT NULL CHECK(version_name='v2-stage1-control-plane')
);
CREATE TABLE eda_pipeline (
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
CREATE TABLE eda_pipeline_revision (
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
CREATE TABLE eda_pipeline_run (
  pipeline_id VARCHAR(36) NOT NULL,
  id VARCHAR(36) NOT NULL,
  revision INTEGER NOT NULL,
  actor VARCHAR(128) NOT NULL,
  native_id VARCHAR(128),
  sequence_no BIGINT,
  created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY(pipeline_id, id),
  FOREIGN KEY(pipeline_id, revision) REFERENCES eda_pipeline_revision(pipeline_id, revision)
);
CREATE INDEX ix_pipeline_route ON eda_pipeline(engine, source_id, scope_key, access_mode, target_id);
CREATE INDEX ix_pipeline_run ON eda_pipeline_run(pipeline_id, created_at DESC);
INSERT INTO eda_control_schema_version VALUES (1, 'v2-stage1-control-plane');
