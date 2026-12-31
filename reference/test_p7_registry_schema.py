"""Structure only: SQLite test excludes PostgreSQL lock; actual JDBC test separate."""
import sqlite3
import unittest
from pathlib import Path

D=Path(__file__).resolve().parent.parent/"docs"/"migrations"
def script(name):
    return "\n".join(x for x in (D/name).read_text().splitlines() if not x.startswith("LOCK TABLE "))

class RegistrySchemaTest(unittest.TestCase):
    def setUp(self):
        self.db=sqlite3.connect(":memory:");self.addCleanup(self.db.close)
        self.db.execute("PRAGMA foreign_keys=ON")
        self.db.executescript(script("V2-P1-DRAFT.sql"));self.db.executescript(script("V2-P6-DRAFT.sql"))
    def provision(self):
        db=self.db;S="a"*64;T="b"*64;M="c"*64;L="d"*64
        db.execute("INSERT INTO eda_v2_source_identity VALUES('s','BATCH')")
        db.execute("INSERT INTO eda_v2_target_identity VALUES('t','physical','partition')")
        db.execute("INSERT INTO eda_v2_source_registration VALUES(?,?,?,?,?)",("s",S,S,"producer",S))
        db.execute("INSERT INTO eda_v2_target_registration VALUES(?,?,?,?,?)",("t",T,T,"v2","ref"))
        db.execute("INSERT INTO eda_v2_route VALUES(?,?,?,?)",(L,"s","scope","t"))
        db.execute("INSERT INTO eda_v2_mapping_registration VALUES(?,?,?)",(L,M,M))
        return S,T,M,L
    def test_empty_managed_registry(self):
        self.db.executescript(script("V2-P7A-DRAFT.sql"))
        self.assertEqual(self.db.execute("SELECT version_name FROM eda_v2_p7a_schema_version").fetchone()[0],"v2-p7a-registry-reference")
    def test_unmanaged_preflight_rejects(self):
        self.provision()
        with self.assertRaises(sqlite3.IntegrityError):self.db.executescript(script("V2-P7A-DRAFT.sql"))
    def test_registry_rows_bind_exact_version(self):
        self.db.executescript(script("V2-P7A-DRAFT.sql"))
        S,T,M,L=self.provision()
        sql="INSERT INTO eda_v2_managed_route VALUES(?,?,?,?,?,?,?,?,?,?)"
        with self.assertRaises(sqlite3.IntegrityError):
            self.db.execute(sql,(L,"s","t","src","dst",S,T,"f"*64,T,M))
        self.db.execute(sql,(L,"s","t","src","dst",S,T,S,T,M))
        with self.assertRaises(sqlite3.IntegrityError):self.db.execute(sql,(L,"s","t","src2","dst2",S,T,S,T,M))
