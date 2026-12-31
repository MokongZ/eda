-- Explicit fresh managed P7-A registry migration after validated P5/P6 DDL.
-- Stop all workers; P7-A does not guess/import programmatic P6 routes.
-- Execute in one PostgreSQL transaction. Never use a production database.
LOCK TABLE eda_v2_route, eda_v2_checkpoint, eda_v2_plan IN ACCESS EXCLUSIVE MODE;
CREATE TABLE eda_v2_p7a_schema_version (
  singleton SMALLINT PRIMARY KEY CHECK(singleton=1),
  version_name VARCHAR(64) NOT NULL CHECK(version_name='v2-p7a-registry-reference')
);
CREATE TABLE eda_v2_managed_route (
  lane_id CHAR(64) PRIMARY KEY REFERENCES eda_v2_route(lane_id),
  source_id VARCHAR(128) NOT NULL UNIQUE,
  target_id VARCHAR(128) NOT NULL UNIQUE,
  source_profile VARCHAR(128) NOT NULL,
  target_profile VARCHAR(128) NOT NULL,
  source_profile_digest CHAR(64) NOT NULL,
  target_profile_digest CHAR(64) NOT NULL,
  source_version CHAR(64) NOT NULL,
  target_version CHAR(64) NOT NULL,
  mapping_version CHAR(64) NOT NULL,
  FOREIGN KEY(lane_id,source_id,target_id) REFERENCES eda_v2_route(lane_id,source_id,target_id),
  FOREIGN KEY(source_id,source_version) REFERENCES eda_v2_source_registration(source_id,registration_version),
  FOREIGN KEY(target_id,target_version) REFERENCES eda_v2_target_registration(target_id,registration_version),
  FOREIGN KEY(lane_id,mapping_version) REFERENCES eda_v2_mapping_registration(lane_id,mapping_version)
);
-- Existing unmanaged routes make the marker CHECK fail and abort the transaction.
INSERT INTO eda_v2_p7a_schema_version
SELECT 1, CASE WHEN EXISTS(SELECT 1 FROM eda_v2_route)
       THEN 'existing-unmanaged-routes' ELSE 'v2-p7a-registry-reference' END;
