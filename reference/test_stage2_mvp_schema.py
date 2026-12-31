import pathlib
import sqlite3
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
STAGE1_SQL = (ROOT / "docs/migrations/V2-STAGE1-CONTROL-DRAFT.sql").read_text()
STAGE2_SQL = (ROOT / "docs/migrations/V2-STAGE2-MVP-DRAFT.sql").read_text()


class Stage2MvpSchemaTest(unittest.TestCase):
    def _db(self):
        conn = sqlite3.connect(":memory:")
        conn.execute("PRAGMA foreign_keys=ON")
        conn.executescript(STAGE1_SQL)
        conn.executescript(STAGE2_SQL)
        return conn

    def test_schema_marker(self):
        conn = self._db()
        row = conn.execute("SELECT singleton, version_name FROM eda_mvp_schema_version").fetchone()
        self.assertEqual(row, (1, "v2-stage2-mvp"))

    def test_datasource_and_model_constraints(self):
        conn = self._db()
        with self.assertRaises(sqlite3.IntegrityError):
            conn.execute(
                "INSERT INTO eda_datasource(id, scope_key, kind, title, description, resource_type, config_json, revision, updated_by) "
                "VALUES ('ds1', 'erp', 'INVALID_KIND', 'T', '', 'Rec', '{}', 1, 'admin')"
            )
        conn.execute(
            "INSERT INTO eda_datasource(id, scope_key, kind, title, description, resource_type, config_json, revision, active_revision, registration_version, updated_by) "
            "VALUES ('ds1', 'erp', 'POSTGRES_JDBC', 'ERP', '', 'Rec', '{}', 1, 1, ?, 'admin')",
            ("a" * 64,),
        )
        conn.execute(
            "INSERT INTO eda_data_model(id, title, description, container_key, resource_type, fields_json, revision, active_revision, model_digest, updated_by) "
            "VALUES ('material', 'Mat', '', 'model.material', 'Material', '[]', 1, 1, ?, 'admin')",
            ("b" * 64,),
        )
        conn.execute(
            "INSERT INTO eda_mvp_route_binding(id, datasource_id, scope_key, access_mode, target_id, model_id, source_version, model_digest, mapping_json, mapping_digest, binding_digest, revision, updated_by) "
            "VALUES ('ds1__material', 'ds1', 'erp', 'BATCH', 'material', 'material', ?, ?, '{}', ?, ?, 1, 'admin')",
            ("a" * 64, "b" * 64, "c" * 64, "d" * 64),
        )
        with self.assertRaises(sqlite3.IntegrityError):
            conn.execute(
                "INSERT INTO eda_mvp_route_binding(id, datasource_id, scope_key, access_mode, target_id, model_id, source_version, model_digest, mapping_json, mapping_digest, binding_digest, revision, updated_by) "
                "VALUES ('dup', 'ds1', 'erp', 'BATCH', 'material', 'material', ?, ?, '{}', ?, ?, 1, 'admin')",
                ("a" * 64, "b" * 64, "c" * 64, "d" * 64),
            )

    def test_schedule_interval_and_occurrence_uniqueness(self):
        conn = self._db()
        conn.execute(
            "INSERT INTO eda_pipeline VALUES ('p1', 'mvp-v1', 'ds1', 'erp', 'BATCH', 'material', 1, 1)"
        )
        with self.assertRaises(sqlite3.IntegrityError):
            conn.execute(
                "INSERT INTO eda_pipeline_schedule(pipeline_id, enabled, anchor_epoch, interval_seconds, max_lateness_seconds, service_actor, updated_by) "
                "VALUES ('p1', 1, 1000, 10, 60, 'admin', 'admin')"
            )
        conn.execute(
            "INSERT INTO eda_pipeline_schedule(pipeline_id, enabled, anchor_epoch, interval_seconds, max_lateness_seconds, service_actor, updated_by) "
            "VALUES ('p1', 1, 1000, 60, 60, 'admin', 'admin')"
        )
        conn.execute(
            "INSERT INTO eda_task_occurrence(occurrence_key, pipeline_id, occurrence_epoch, task_version, descriptor_digest, actor, request_id) "
            "VALUES (?, 'p1', 1060, ?, ?, 'admin', 'req-1')",
            ("e" * 64, "f" * 64, "1" * 64),
        )
        with self.assertRaises(sqlite3.IntegrityError):
            conn.execute(
                "INSERT INTO eda_task_occurrence(occurrence_key, pipeline_id, occurrence_epoch, task_version, descriptor_digest, actor, request_id) "
                "VALUES (?, 'p1', 1060, ?, ?, 'admin', 'req-2')",
                ("2" * 64, "f" * 64, "1" * 64),
            )


if __name__ == "__main__":
    unittest.main()
