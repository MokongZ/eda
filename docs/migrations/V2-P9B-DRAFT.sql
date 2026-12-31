-- Opt-in after verified P7-A managed registry migration; stop old binaries and workers.
-- This append-only history supports reference low-code scalar mappings only.
LOCK TABLE eda_v2_managed_route, eda_v2_mapping_registration IN ACCESS EXCLUSIVE MODE;
CREATE TABLE eda_v2_p9b_schema_version (
  singleton SMALLINT PRIMARY KEY CHECK(singleton=1),
  version_name VARCHAR(64) NOT NULL CHECK(version_name='v2-p9b-mapping-reference')
);
CREATE TABLE eda_v2_mapping_definition (
  lane_id CHAR(64) NOT NULL,
  mapping_version CHAR(64) NOT NULL,
  definition_hex TEXT NOT NULL CHECK(octet_length(definition_hex)>0 AND octet_length(definition_hex)<=524288),
  PRIMARY KEY(lane_id,mapping_version),
  FOREIGN KEY(lane_id,mapping_version) REFERENCES eda_v2_mapping_registration(lane_id,mapping_version)
);
INSERT INTO eda_v2_p9b_schema_version VALUES (1,'v2-p9b-mapping-reference');
