"""Structural SQLite check only; not actual PostgreSQL SQL/dialect/transaction validation."""
import sqlite3
import unittest
from pathlib import Path

D=Path(__file__).resolve().parent.parent/"docs"/"migrations"
S="a"*64;T="b"*64;M="c"*64;L="d"*64;P="e"*64;K="f"*64;R="1"*64

def p6_sqlite():
    # PostgreSQL ACCESS EXCLUSIVE lock excluded solely for structural SQLite check.
    return "\n".join(line for line in (D/"V2-P6-DRAFT.sql").read_text().splitlines()
                      if not line.startswith("LOCK TABLE "))

class RequestSchemaTest(unittest.TestCase):
    def setUp(self):
        self.db=sqlite3.connect(":memory:")
        self.addCleanup(self.db.close)
        self.db.execute("PRAGMA foreign_keys=ON")
        self.db.executescript((D/"V2-P1-DRAFT.sql").read_text())
        self.db.executescript(p6_sqlite())
        self.db.execute("INSERT INTO eda_v2_source_identity VALUES ('s','BATCH')")
        self.db.execute("INSERT INTO eda_v2_target_identity VALUES ('t','physical','partition')")
        self.db.execute("INSERT INTO eda_v2_route VALUES (?,?,?,?)",(L,"s","scope","t"))
        self.db.execute("INSERT INTO eda_v2_mapping_registration VALUES (?,?,?)",(L,M,M))
    def reserve(self,key=K,run="run1",principal="operator",seq=1,state="RESERVED",frozen=None):
        self.db.execute("INSERT INTO eda_v2_request VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                        (L,principal,key,run,seq,S,T,M,P,state,frozen))
    def test_live_slot_and_cancel_tombstone(self):
        self.reserve()
        with self.assertRaises(sqlite3.IntegrityError):self.reserve(R,"run2")
        self.db.execute("UPDATE eda_v2_request SET state='CANCELLED' WHERE service_run_id='run1'")
        self.reserve(R,"run2")
        with self.assertRaises(sqlite3.IntegrityError):self.reserve(K,"run3",seq=2)
        self.assertEqual(self.db.execute("SELECT state FROM eda_v2_request ORDER BY service_run_id").fetchall(),
                         [("CANCELLED",),("RESERVED",)])
    def test_frozen_requires_exact_plan(self):
        self.reserve()
        with self.assertRaises(sqlite3.IntegrityError):
            self.db.execute("UPDATE eda_v2_request SET state='FROZEN',frozen_sequence=1")
        with self.assertRaises(sqlite3.IntegrityError):
            self.db.execute("UPDATE eda_v2_request SET state='FROZEN'")
    def test_other_actor_same_key_may_reserve_different_sequence(self):
        self.reserve()
        self.reserve(K,"run2","operator-2",seq=2)
        self.assertEqual(self.db.execute("SELECT COUNT(*) FROM eda_v2_request").fetchone()[0],2)
    def test_marker_refuses_orphan_plan(self):
        # Recreate empty marker only to simulate the preflight with existing pending plan.
        db=self.db
        db.execute("INSERT INTO eda_v2_source_registration VALUES (?,?,?,?,?)",("s",S,S,"producer",S))
        db.execute("INSERT INTO eda_v2_target_registration VALUES (?,?,?,?,?)",("t",T,T,"v2","ref"))
        db.execute("INSERT INTO eda_v2_projection VALUES (?,?,?,?,?)",(L,P,0,0,"00"))
        db.execute("""INSERT INTO eda_v2_plan(lane_id,candidate_sequence,service_run_id,initiating_principal,
          source_id,target_id,source_registration_version,target_registration_version,mapping_version,source_ordinal,
          source_revision,source_digest,prior_successful_sequence,next_projection_digest,batch_id,plan_digest,
          manifest_digest,manifest_wire_hex,batch_count,current_epoch,state,prior_checkpoint_digest)
          VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
          (L,1,"unlinked","operator","s","t",S,T,M,1,"r",S,0,P,"b",T,M,"00",0,0,"FROZEN",K))
        db.execute("DELETE FROM eda_v2_p6_schema_version")
        preflight=p6_sqlite().split("INSERT INTO eda_v2_p6_schema_version")[-1]
        with self.assertRaises(sqlite3.IntegrityError):
            db.execute("INSERT INTO eda_v2_p6_schema_version"+preflight)
    def test_schema_marker(self):
        self.assertEqual(self.db.execute("SELECT version_name FROM eda_v2_p6_schema_version WHERE singleton=1").fetchone()[0],
                         "v2-p6-request-reference")
