-- DESIGN / IMPLEMENTATION DRAFT ONLY. NOT installed by Spring schema.sql.
-- Requires actual H2 and PostgreSQL migration/transaction validation and explicit
-- preflight, stop old workers, rollback/recovery plan. Keep R3 fixture tables intact.
-- Identifiers and canonical hex payload bytes are bounded/validated by server code;
-- no credentials or user-supplied raw endpoint/SQL belong in these tables.
-- Intended for one new v2 namespace; do not apply repeatedly or to production.

CREATE TABLE eda_v2_schema_version (
  singleton SMALLINT PRIMARY KEY CHECK (singleton=1),
  version_name VARCHAR(64) NOT NULL,
  installed_at TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE TABLE eda_v2_source_identity (
  source_id VARCHAR(128) PRIMARY KEY,
  access_mode VARCHAR(16) NOT NULL,
  UNIQUE(source_id,access_mode)
);
CREATE TABLE eda_v2_source_registration (
  source_id VARCHAR(128) NOT NULL REFERENCES eda_v2_source_identity(source_id),
  registration_version VARCHAR(128) NOT NULL,
  config_digest CHAR(64) NOT NULL,
  producer_subject VARCHAR(128) NOT NULL,
  capabilities_digest CHAR(64) NOT NULL,
  PRIMARY KEY(source_id,registration_version)
);

CREATE TABLE eda_v2_target_identity (
  target_id VARCHAR(128) PRIMARY KEY,
  physical_identity VARCHAR(128) NOT NULL,
  partition_id VARCHAR(128) NOT NULL,
  UNIQUE(physical_identity,partition_id)
);
CREATE TABLE eda_v2_target_registration (
  target_id VARCHAR(128) NOT NULL REFERENCES eda_v2_target_identity(target_id),
  registration_version VARCHAR(128) NOT NULL,
  config_digest CHAR(64) NOT NULL,
  protocol_version VARCHAR(32) NOT NULL,
  credential_ref VARCHAR(256) NOT NULL,
  PRIMARY KEY(target_id,registration_version)
);

CREATE TABLE eda_v2_route (
  lane_id CHAR(64) PRIMARY KEY,
  source_id VARCHAR(128) NOT NULL REFERENCES eda_v2_source_identity(source_id),
  scope_key VARCHAR(512) NOT NULL,
  target_id VARCHAR(128) NOT NULL UNIQUE REFERENCES eda_v2_target_identity(target_id),
  UNIQUE(source_id,scope_key,target_id),
  UNIQUE(lane_id,source_id),
  UNIQUE(lane_id,source_id,target_id)
);
CREATE TABLE eda_v2_mapping_registration (
  lane_id CHAR(64) NOT NULL REFERENCES eda_v2_route(lane_id),
  mapping_version VARCHAR(128) NOT NULL,
  mapping_digest CHAR(64) NOT NULL,
  PRIMARY KEY(lane_id,mapping_version)
);

CREATE TABLE eda_v2_projection (
  lane_id CHAR(64) NOT NULL REFERENCES eda_v2_route(lane_id),
  projection_digest CHAR(64) NOT NULL,
  entry_count BIGINT NOT NULL CHECK(entry_count>=0),
  payload_bytes BIGINT NOT NULL CHECK(payload_bytes>=0),
  projection_wire_hex TEXT NOT NULL,
  PRIMARY KEY(lane_id,projection_digest)
);
CREATE TABLE eda_v2_projection_entry (
  lane_id CHAR(64) NOT NULL,
  projection_digest CHAR(64) NOT NULL,
  logical_key_digest CHAR(64) NOT NULL,
  -- Entire versioned typed key and canonical mapped scalar payload; digest
  -- recomputation and endpoint consistency checked before publishing projection.
  key_wire_hex TEXT NOT NULL,
  payload_wire_hex TEXT NOT NULL,
  payload_digest CHAR(64) NOT NULL,
  PRIMARY KEY(lane_id,projection_digest,logical_key_digest),
  FOREIGN KEY(lane_id,projection_digest) REFERENCES eda_v2_projection(lane_id,projection_digest)
);

CREATE TABLE eda_v2_checkpoint (
  lane_id CHAR(64) PRIMARY KEY REFERENCES eda_v2_route(lane_id),
  source_id VARCHAR(128) NOT NULL,
  consumed_sequence BIGINT NOT NULL CHECK(consumed_sequence>=0),
  successful_sequence BIGINT NOT NULL CHECK(successful_sequence>=0 AND successful_sequence<=consumed_sequence),
  successful_source_ordinal BIGINT,
  successful_source_revision VARCHAR(96),
  successful_source_registration_version VARCHAR(128),
  successful_source_digest CHAR(64),
  successful_mapping_version VARCHAR(128),
  successful_projection_digest CHAR(64),
  last_epoch BIGINT NOT NULL CHECK(last_epoch>=0),
  cas_version BIGINT NOT NULL CHECK(cas_version>=0),
  FOREIGN KEY(lane_id,source_id) REFERENCES eda_v2_route(lane_id,source_id),
  FOREIGN KEY(source_id,successful_source_registration_version) REFERENCES eda_v2_source_registration(source_id,registration_version),
  FOREIGN KEY(lane_id,successful_projection_digest) REFERENCES eda_v2_projection(lane_id,projection_digest),
  FOREIGN KEY(lane_id,successful_mapping_version) REFERENCES eda_v2_mapping_registration(lane_id,mapping_version),
  CHECK ((successful_sequence=0 AND successful_source_ordinal IS NULL AND successful_source_revision IS NULL
          AND successful_source_registration_version IS NULL AND successful_source_digest IS NULL
          AND successful_mapping_version IS NULL AND successful_projection_digest IS NULL)
      OR (successful_sequence>0 AND successful_source_ordinal IS NOT NULL AND successful_source_ordinal>0
          AND successful_source_revision IS NOT NULL AND successful_source_registration_version IS NOT NULL
          AND successful_source_digest IS NOT NULL AND successful_mapping_version IS NOT NULL
          AND successful_projection_digest IS NOT NULL))
);

CREATE TABLE eda_v2_plan (
  lane_id CHAR(64) NOT NULL REFERENCES eda_v2_route(lane_id),
  candidate_sequence BIGINT NOT NULL CHECK(candidate_sequence>0),
  service_run_id VARCHAR(128) NOT NULL UNIQUE,
  initiating_principal VARCHAR(128) NOT NULL,
  source_id VARCHAR(128) NOT NULL,
  target_id VARCHAR(128) NOT NULL,
  source_registration_version VARCHAR(128) NOT NULL,
  target_registration_version VARCHAR(128) NOT NULL,
  mapping_version VARCHAR(128) NOT NULL,
  source_ordinal BIGINT NOT NULL CHECK(source_ordinal>0),
  source_revision VARCHAR(96) NOT NULL,
  source_digest CHAR(64) NOT NULL,
  prior_successful_sequence BIGINT NOT NULL CHECK(prior_successful_sequence>=0 AND prior_successful_sequence<candidate_sequence),
  prior_projection_digest CHAR(64),
  prior_source_ordinal BIGINT,
  prior_source_revision VARCHAR(96),
  prior_source_registration_version VARCHAR(128),
  prior_source_digest CHAR(64),
  prior_mapping_version VARCHAR(128),
  prior_checkpoint_digest CHAR(64) NOT NULL,
  next_projection_digest CHAR(64) NOT NULL,
  batch_id VARCHAR(128) NOT NULL,
  plan_digest CHAR(64) NOT NULL,
  manifest_digest CHAR(64) NOT NULL,
  manifest_wire_hex TEXT NOT NULL,
  batch_count INTEGER NOT NULL CHECK(batch_count>=0),
  current_epoch BIGINT NOT NULL CHECK(current_epoch>=0),
  owner_id VARCHAR(128),
  lease_until TIMESTAMP WITH TIME ZONE,
  state VARCHAR(24) NOT NULL CHECK(state IN ('FROZEN','DELIVERING','RETRY_REQUIRED','CONFIRMED','ABORT_CONFIRMED')),
  PRIMARY KEY(lane_id,candidate_sequence),
  UNIQUE(lane_id,batch_id),
  UNIQUE(lane_id,candidate_sequence,batch_id,plan_digest,manifest_digest),
  FOREIGN KEY(lane_id,source_id,target_id) REFERENCES eda_v2_route(lane_id,source_id,target_id),
  FOREIGN KEY(source_id,source_registration_version) REFERENCES eda_v2_source_registration(source_id,registration_version),
  FOREIGN KEY(target_id,target_registration_version) REFERENCES eda_v2_target_registration(target_id,registration_version),
  FOREIGN KEY(lane_id,mapping_version) REFERENCES eda_v2_mapping_registration(lane_id,mapping_version),
  FOREIGN KEY(source_id,prior_source_registration_version) REFERENCES eda_v2_source_registration(source_id,registration_version),
  FOREIGN KEY(lane_id,prior_mapping_version) REFERENCES eda_v2_mapping_registration(lane_id,mapping_version),
  FOREIGN KEY(lane_id,prior_projection_digest) REFERENCES eda_v2_projection(lane_id,projection_digest),
  FOREIGN KEY(lane_id,next_projection_digest) REFERENCES eda_v2_projection(lane_id,projection_digest),
  CHECK ((prior_successful_sequence=0 AND prior_projection_digest IS NULL AND prior_source_ordinal IS NULL
          AND prior_source_revision IS NULL AND prior_source_registration_version IS NULL AND prior_source_digest IS NULL AND prior_mapping_version IS NULL) OR
        (prior_successful_sequence>0 AND prior_projection_digest IS NOT NULL AND prior_source_ordinal IS NOT NULL AND prior_source_ordinal>0
          AND prior_source_revision IS NOT NULL AND prior_source_registration_version IS NOT NULL AND prior_source_digest IS NOT NULL AND prior_mapping_version IS NOT NULL)),
  CHECK ((owner_id IS NULL AND lease_until IS NULL) OR (owner_id IS NOT NULL AND lease_until IS NOT NULL))
);
CREATE TABLE eda_v2_batch (
  lane_id CHAR(64) NOT NULL,
  candidate_sequence BIGINT NOT NULL,
  batch_ordinal INTEGER NOT NULL CHECK(batch_ordinal>=0),
  batch_digest CHAR(64) NOT NULL,
  batch_wire_hex TEXT NOT NULL,
  payload_bytes BIGINT NOT NULL CHECK(payload_bytes>=0),
  PRIMARY KEY(lane_id,candidate_sequence,batch_ordinal),
  FOREIGN KEY(lane_id,candidate_sequence) REFERENCES eda_v2_plan(lane_id,candidate_sequence)
);
CREATE TABLE eda_v2_event (
  lane_id CHAR(64) NOT NULL,
  candidate_sequence BIGINT NOT NULL,
  batch_ordinal INTEGER NOT NULL,
  event_ordinal INTEGER NOT NULL CHECK(event_ordinal>=0),
  event_id CHAR(64) NOT NULL,
  logical_key_digest CHAR(64) NOT NULL,
  event_digest CHAR(64) NOT NULL,
  operation VARCHAR(8) NOT NULL CHECK(operation IN ('CREATE','UPDATE','DELETE')),
  before_digest CHAR(64),
  after_digest CHAR(64),
  payload_wire_hex TEXT,
  PRIMARY KEY(lane_id,candidate_sequence,batch_ordinal,event_ordinal),
  UNIQUE(lane_id,candidate_sequence,logical_key_digest),
  UNIQUE(lane_id,candidate_sequence,event_id),
  FOREIGN KEY(lane_id,candidate_sequence,batch_ordinal) REFERENCES eda_v2_batch(lane_id,candidate_sequence,batch_ordinal),
  CHECK ((operation='CREATE' AND before_digest IS NULL AND after_digest IS NOT NULL AND payload_wire_hex IS NOT NULL) OR
         (operation='UPDATE' AND before_digest IS NOT NULL AND after_digest IS NOT NULL AND before_digest<>after_digest AND payload_wire_hex IS NOT NULL) OR
         (operation='DELETE' AND before_digest IS NOT NULL AND after_digest IS NULL AND payload_wire_hex IS NULL))
);
CREATE TABLE eda_v2_terminal_receipt (
  lane_id CHAR(64) NOT NULL,
  candidate_sequence BIGINT NOT NULL,
  batch_id VARCHAR(128) NOT NULL,
  plan_digest CHAR(64) NOT NULL,
  manifest_digest CHAR(64) NOT NULL,
  receiver_epoch BIGINT NOT NULL CHECK(receiver_epoch>0),
  terminal_kind VARCHAR(16) NOT NULL CHECK(terminal_kind IN ('FINISHED','ABORTED')),
  committed_successful_sequence BIGINT NOT NULL CHECK(committed_successful_sequence>=0 AND committed_successful_sequence<=candidate_sequence),
  committed_projection_digest CHAR(64),
  receipt_id CHAR(64) NOT NULL UNIQUE,
  PRIMARY KEY(lane_id,candidate_sequence),
  FOREIGN KEY(lane_id,candidate_sequence,batch_id,plan_digest,manifest_digest)
     REFERENCES eda_v2_plan(lane_id,candidate_sequence,batch_id,plan_digest,manifest_digest),
  FOREIGN KEY(lane_id,committed_projection_digest) REFERENCES eda_v2_projection(lane_id,projection_digest),
  CHECK ((committed_successful_sequence=0 AND committed_projection_digest IS NULL) OR
         (committed_successful_sequence>0 AND committed_projection_digest IS NOT NULL)),
  CHECK ((terminal_kind='FINISHED' AND committed_successful_sequence=candidate_sequence) OR
         (terminal_kind='ABORTED' AND committed_successful_sequence<candidate_sequence))
);

-- Source-native DELTA remains optional; source head has a separate acquisition
-- version/cursor and materialized source snapshot digest, not a delivery checkpoint.
CREATE TABLE eda_v2_source_head (
  source_id VARCHAR(128) NOT NULL REFERENCES eda_v2_source_identity(source_id),
  scope_key VARCHAR(512) NOT NULL,
  access_mode VARCHAR(16) NOT NULL,
  source_registration_version VARCHAR(128) NOT NULL,
  source_ordinal BIGINT NOT NULL CHECK(source_ordinal>0),
  source_revision VARCHAR(128) NOT NULL,
  source_materialized_snapshot_digest CHAR(64) NOT NULL,
  source_coverage_proof_digest CHAR(64) NOT NULL,
  source_cursor_ref VARCHAR(256),
  PRIMARY KEY(source_id,scope_key,access_mode),
  FOREIGN KEY(source_id,access_mode) REFERENCES eda_v2_source_identity(source_id,access_mode),
  FOREIGN KEY(source_id,source_registration_version) REFERENCES eda_v2_source_registration(source_id,registration_version)
);

-- Before a future migration sets the version marker, check FK consistency,
-- lane physical identity uniqueness, source mode/binding, provenance, and rollback.
-- Do NOT backfill unknown legacy rows by guessing a target. Keep/quarantine R3.
-- A future transactional adapter must atomically commit exact authenticated
-- terminal receipt + mapped projection pointer + checkpoint CAS + plan state.

-- The SQL can bind the receipt to exact persisted plan identity; actual immutable
-- prior/next projection and committed success sequence are checked in one CAS
-- confirmation transaction, not implied by a foreign key alone. Native DELTA
-- source_head is a reserved future contract; no FK to materialized source bytes
-- exists yet and this table is not proof of atomic materialization.
