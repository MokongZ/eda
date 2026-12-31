-- P6 opt-in request reservation. Apply after independently validated V2-P1/P4 DDL,
-- in one transaction on a disposable/local PostgreSQL installation only.
-- Stop all P5/P6 workers before applying. Complete or abort every pending P5 v2
-- plan through original coordinator first; never fabricate a reservation.
-- Do not install automatically, do not migrate legacy fixture rows.
LOCK TABLE eda_v2_checkpoint, eda_v2_plan IN ACCESS EXCLUSIVE MODE;
CREATE TABLE eda_v2_p6_schema_version (
  singleton SMALLINT PRIMARY KEY CHECK(singleton=1),
  version_name VARCHAR(64) NOT NULL CHECK(version_name='v2-p6-request-reference')
);
CREATE TABLE eda_v2_request (
  lane_id CHAR(64) NOT NULL REFERENCES eda_v2_route(lane_id),
  initiating_principal VARCHAR(128) NOT NULL,
  key_digest CHAR(64) NOT NULL,
  service_run_id VARCHAR(128) NOT NULL UNIQUE,
  candidate_sequence BIGINT NOT NULL CHECK(candidate_sequence>0),
  source_version CHAR(64) NOT NULL,
  target_version CHAR(64) NOT NULL,
  mapping_version CHAR(64) NOT NULL,
  checkpoint_digest CHAR(64) NOT NULL,
  state VARCHAR(16) NOT NULL CHECK(state IN ('RESERVED','FROZEN','CANCELLED')),
  frozen_sequence BIGINT,
  PRIMARY KEY(lane_id,initiating_principal,key_digest),
  FOREIGN KEY(lane_id,mapping_version) REFERENCES eda_v2_mapping_registration(lane_id,mapping_version),
  FOREIGN KEY(lane_id,frozen_sequence) REFERENCES eda_v2_plan(lane_id,candidate_sequence),
  CHECK((state='FROZEN' AND frozen_sequence=candidate_sequence AND frozen_sequence IS NOT NULL)
        OR (state IN ('RESERVED','CANCELLED') AND frozen_sequence IS NULL))
);
CREATE UNIQUE INDEX eda_v2_request_live_slot ON eda_v2_request(lane_id,candidate_sequence)
 WHERE state<>'CANCELLED';
-- Any nonterminal P5 plan blocks migration atomically via marker CHECK.
INSERT INTO eda_v2_p6_schema_version
SELECT 1, CASE WHEN EXISTS(SELECT 1 FROM eda_v2_plan
       WHERE state NOT IN ('CONFIRMED','ABORT_CONFIRMED'))
       THEN 'unresolved-p5-plan' ELSE 'v2-p6-request-reference' END;
