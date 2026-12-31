"""SQLite structural sanity only; cannot validate PostgreSQL clocks/locks/transactions."""
import sqlite3
import unittest
from test_p7_registry_schema import script

class MappingSchemaTest(unittest.TestCase):
    def setUp(self):
        self.db=sqlite3.connect(":memory:");self.addCleanup(self.db.close)
        self.db.create_function("octet_length",1,lambda x:len(x.encode("utf-8")))
        self.db.execute("PRAGMA foreign_keys=ON")
        for path in ("V2-P1-DRAFT.sql","V2-P6-DRAFT.sql","V2-P7A-DRAFT.sql","V2-P9B-DRAFT.sql"):
            self.db.executescript(script(path))
        self.l="a"*64;self.m="b"*64
        self.db.execute("INSERT INTO eda_v2_source_identity VALUES('s','BATCH')")
        self.db.execute("INSERT INTO eda_v2_target_identity VALUES('t','physical','partition')")
        self.db.execute("INSERT INTO eda_v2_route VALUES(?,?,?,?)",(self.l,"s","scope","t"))
        self.db.execute("INSERT INTO eda_v2_mapping_registration VALUES(?,?,?)",(self.l,self.m,self.m))
    def test_history_fk_limit_uniqueness(self):
        sql="INSERT INTO eda_v2_mapping_definition VALUES(?,?,?)"
        with self.assertRaises(sqlite3.IntegrityError):self.db.execute(sql,(self.l,"c"*64,"00"))
        with self.assertRaises(sqlite3.IntegrityError):self.db.execute(sql,(self.l,self.m,""))
        with self.assertRaises(sqlite3.IntegrityError):self.db.execute(sql,(self.l,self.m,"f"*524289))
        self.db.execute(sql,(self.l,self.m,"00"))
        with self.assertRaises(sqlite3.IntegrityError):self.db.execute(sql,(self.l,self.m,"11"))
        self.assertEqual(self.db.execute("SELECT definition_hex FROM eda_v2_mapping_definition").fetchone()[0],"00")
    def test_marker(self):
        self.assertEqual(self.db.execute("SELECT version_name FROM eda_v2_p9b_schema_version").fetchone()[0],"v2-p9b-mapping-reference")
