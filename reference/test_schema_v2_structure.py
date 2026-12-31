"""SQLite structural sanity of PostgreSQL DDL draft only; not dialect or JDBC validation."""
import sqlite3
import unittest
from pathlib import Path

DDL=Path(__file__).resolve().parent.parent/"docs"/"migrations"/"V2-P1-DRAFT.sql"
S="a"*64;T="b"*64;M="c"*64;LANE="d"*64;P="e"*64;PD="f"*64;MD="1"*64

class SchemaStructuralTests(unittest.TestCase):
    def setUp(self):
        self.db=sqlite3.connect(":memory:");self.addCleanup(self.db.close)
        self.db.execute("PRAGMA foreign_keys=ON")
        self.db.executescript(DDL.read_text())
        db=self.db
        db.execute("INSERT INTO eda_v2_schema_version VALUES (1,'v2-p4-reference',CURRENT_TIMESTAMP)")
        for name in ("source","source-other"):
            db.execute("INSERT INTO eda_v2_source_identity VALUES (?,'BATCH')",(name,))
            db.execute("INSERT INTO eda_v2_source_registration VALUES (?,?,?,?,?)",(name,S,S,"producer","2"*64))
        db.execute("INSERT INTO eda_v2_target_identity VALUES ('target','physical','partition')")
        db.execute("INSERT INTO eda_v2_target_registration VALUES (?,?,?,?,?)",("target",T,T,"v2","synthetic-ref"))
        db.execute("INSERT INTO eda_v2_route VALUES (?,?,?,?)",(LANE,"source","scope","target"))
        db.execute("INSERT INTO eda_v2_mapping_registration VALUES (?,?,?)",(LANE,M,M))
        db.execute("INSERT INTO eda_v2_projection VALUES (?,?,?,?,?)",(LANE,P,0,0,"00"))
        db.execute("INSERT INTO eda_v2_checkpoint VALUES (?,?,0,0,NULL,NULL,NULL,NULL,NULL,NULL,0,0)",(LANE,"source"))
        db.commit()
    def plan(self,source="source"):
        self.db.execute("""INSERT INTO eda_v2_plan(lane_id,candidate_sequence,service_run_id,initiating_principal,source_id,target_id,
            source_registration_version,target_registration_version,mapping_version,source_ordinal,source_revision,source_digest,
            prior_successful_sequence,prior_projection_digest,prior_source_ordinal,prior_source_revision,prior_source_registration_version,
            prior_source_digest,prior_mapping_version,prior_checkpoint_digest,next_projection_digest,batch_id,plan_digest,manifest_digest,
            manifest_wire_hex,batch_count,current_epoch,owner_id,lease_until,state)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
          (LANE,1,"run1","owner",source,"target",S,T,M,1,"r1","2"*64,0,None,None,None,None,None,None,"6"*64,P,"batch1",PD,MD,"00",1,0,None,None,"FROZEN"))
    def test_physical_partition_alias_and_route_uniqueness(self):
        with self.assertRaises(sqlite3.IntegrityError):self.db.execute("INSERT INTO eda_v2_target_identity VALUES ('alias','physical','partition')")
        with self.assertRaises(sqlite3.IntegrityError):self.db.execute("INSERT INTO eda_v2_route VALUES (?,?,?,?)",("9"*64,"source-other","scope2","target"))
    def test_prior_checkpoint_not_fake_success(self):
        with self.assertRaises(sqlite3.IntegrityError):
            self.db.execute("UPDATE eda_v2_checkpoint SET consumed_sequence=1,successful_sequence=1")
        with self.assertRaises(sqlite3.IntegrityError):
            self.db.execute("UPDATE eda_v2_checkpoint SET source_id='source-other'")
    def test_plan_fk_exact_route(self):
        with self.assertRaises(sqlite3.IntegrityError):self.plan(source="source-other")
        self.plan()
    def test_terminal_exact_manifest_and_sequence(self):
        self.plan()
        with self.assertRaises(sqlite3.IntegrityError):
            self.db.execute("INSERT INTO eda_v2_terminal_receipt VALUES (?,?,?,?,?,?,?,?,?,?)",
                           (LANE,1,"batch1",PD,"3"*64,1,"FINISHED",1,P,"4"*64))
        with self.assertRaises(sqlite3.IntegrityError):
            self.db.execute("INSERT INTO eda_v2_terminal_receipt VALUES (?,?,?,?,?,?,?,?,?,?)",
                           (LANE,1,"batch1",PD,MD,1,"ABORTED",1,P,"4"*64))
        self.db.execute("INSERT INTO eda_v2_terminal_receipt VALUES (?,?,?,?,?,?,?,?,?,?)",
                        (LANE,1,"batch1",PD,MD,1,"FINISHED",1,P,"4"*64))
    def test_event_immutability_and_payload_shape(self):
        self.plan()
        self.db.execute("INSERT INTO eda_v2_batch VALUES (?,?,?,?,?,?)",(LANE,1,0,"5"*64,"00",2))
        with self.assertRaises(sqlite3.IntegrityError):
            self.db.execute("INSERT INTO eda_v2_event VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                (LANE,1,0,0,"6"*64,"7"*64,"8"*64,"CREATE",None,"5"*64,None))
        self.db.execute("INSERT INTO eda_v2_event VALUES (?,?,?,?,?,?,?,?,?,?,?)",
            (LANE,1,0,0,"6"*64,"7"*64,"8"*64,"CREATE",None,"5"*64,"00"))
        with self.assertRaises(sqlite3.IntegrityError):
            self.db.execute("INSERT INTO eda_v2_event VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                (LANE,1,0,1,"9"*64,"7"*64,"8"*64,"DELETE","5"*64,None,None))
    def test_source_head_mode_matches_registry(self):
        with self.assertRaises(sqlite3.IntegrityError):
            self.db.execute("INSERT INTO eda_v2_source_head VALUES (?,?,?,?,?,?,?,?,?)",
                ("source","scope","API",S,1,"r1","2"*64,"3"*64,None))
    def test_transaction_rollback_structural_only(self):
        self.db.execute("BEGIN")
        self.plan()
        self.db.rollback()
        self.assertEqual(self.db.execute("SELECT COUNT(*) FROM eda_v2_plan").fetchone()[0],0)

if __name__=="__main__":unittest.main(verbosity=2)
