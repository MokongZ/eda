import pathlib
import sqlite3
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
SQL = (ROOT / "docs/migrations/V2-STAGE1-CONTROL-DRAFT.sql").read_text()


class Stage1ControlSchemaTest(unittest.TestCase):
    def _db(self):
        conn = sqlite3.connect(":memory:")
        conn.execute("PRAGMA foreign_keys=ON")
        conn.executescript(SQL)
        return conn

    def test_schema_marker_and_singleton(self):
        conn = self._db()
        row = conn.execute("SELECT singleton, version_name FROM eda_control_schema_version").fetchone()
        self.assertEqual(row, (1, "v2-stage1-control-plane"))
        with self.assertRaises(sqlite3.IntegrityError):
            conn.execute("INSERT INTO eda_control_schema_version VALUES (2, 'v2-stage1-control-plane')")

    def test_composite_run_pk_isolates_request_ids_across_pipelines(self):
        conn = self._db()
        for pid in ("p-1", "p-2"):
            conn.execute(
                "INSERT INTO eda_pipeline VALUES (?, 'drop', 'local-drop', ?, 'DROP', 'offline-fixture-v1', 2, 2)",
                (pid, f"scope-{pid}"),
            )
            conn.execute(
                "INSERT INTO eda_pipeline_revision(pipeline_id, revision, title, description, binding_version, action, actor) "
                "VALUES (?, 2, 'T', 'D', 'drop-full-v1', 'PUBLISHED', 'alice')",
                (pid,),
            )
        shared_req = "11111111-1111-4111-8111-111111111111"
        conn.execute("INSERT INTO eda_pipeline_run(pipeline_id, id, revision, actor) VALUES ('p-1', ?, 2, 'alice')", (shared_req,))
        conn.execute("INSERT INTO eda_pipeline_run(pipeline_id, id, revision, actor) VALUES ('p-2', ?, 2, 'bob')", (shared_req,))
        with self.assertRaises(sqlite3.IntegrityError):
            conn.execute("INSERT INTO eda_pipeline_run(pipeline_id, id, revision, actor) VALUES ('p-1', ?, 2, 'alice')", (shared_req,))

    def test_revision_and_action_constraints(self):
        conn = self._db()
        with self.assertRaises(sqlite3.IntegrityError):
            conn.execute("INSERT INTO eda_pipeline VALUES ('p-bad', 'drop', 's', 'k', 'DROP', 't', 1, 2)")
        conn.execute("INSERT INTO eda_pipeline VALUES ('p-ok', 'drop', 's', 'k', 'DROP', 't', 1, NULL)")
        with self.assertRaises(sqlite3.IntegrityError):
            conn.execute(
                "INSERT INTO eda_pipeline_revision(pipeline_id, revision, title, description, binding_version, action, actor) "
                "VALUES ('p-ok', 1, 'T', 'D', 'b', 'UNKNOWN', 'alice')"
            )


if __name__ == "__main__":
    unittest.main()
