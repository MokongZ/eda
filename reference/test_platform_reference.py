import collections
import copy
import io
import json
import os
import secrets
import tempfile
import unittest
import zipfile
from pathlib import Path

from platform_conformance import changes, compare_changes, stages, safe_root
from platform_source import *


CSV_SCOPE="REF-CSV-0123456789abcdef"
HTTP_SCOPE="REF-HTTP-0123456789abcdef"


class ReferenceSources(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory(prefix="eda-source-test-")
        self.addCleanup(self.tmp.cleanup)
        self.root=Path(self.tmp.name)

    def test_csv_export_and_exact_zip(self):
        rev,items,links=stages()[0]
        directory,written=publish_csv(self.root,CSV_SCOPE,rev,items,links)
        actual=read_csv_export(directory,CSV_SCOPE,rev)
        self.assertEqual(written,actual)
        with zipfile.ZipFile(io.BytesIO(snapshot_zip(actual))) as z:
            self.assertEqual(len(z.namelist()),2)
            meta=parse_json(z.read(z.namelist()[0]))
            self.assertEqual(meta["recordCount"],3)
            self.assertEqual(meta["schemaVersion"],1)
            self.assertEqual(meta["scopeKey"],CSV_SCOPE)
            self.assertEqual(parse_json(z.read(z.namelist()[1])),list(actual.resources))

    def test_csv_manifest_tamper(self):
        rev,items,links=stages()[0]
        directory,_=publish_csv(self.root,CSV_SCOPE,rev,items,links)
        (directory/"items.csv").write_bytes(b"bad")
        with self.assertRaises(InvalidSource):
            read_csv_export(directory,CSV_SCOPE,rev)

    def test_csv_missing_or_extra_file(self):
        rev,items,links=stages()[0]
        directory,_=publish_csv(self.root,CSV_SCOPE,rev,items,links)
        (directory/"extra").touch()
        with self.assertRaises(InvalidSource):
            read_csv_export(directory,CSV_SCOPE,rev)
        (directory/"extra").unlink()
        (directory/"links.csv").unlink()
        with self.assertRaises(InvalidSource):
            read_csv_export(directory,CSV_SCOPE,rev)

    def test_csv_symlink_rejected(self):
        rev,items,links=stages()[0]
        directory,_=publish_csv(self.root,CSV_SCOPE,rev,items,links)
        original=directory/"items.csv"
        backup=self.root/"copied.csv"
        backup.write_bytes(original.read_bytes())
        original.unlink()
        original.symlink_to(backup)
        with self.assertRaises(OSError):
            read_csv_export(directory,CSV_SCOPE,rev)

    def test_csv_scope_and_revision_boundary(self):
        rev,items,links=stages()[0]
        directory,_=publish_csv(self.root,CSV_SCOPE,rev,items,links)
        with self.assertRaises(InvalidSource):
            read_csv_export(directory,CSV_SCOPE,"r99")
        with self.assertRaises(InvalidSource):
            read_csv_export(directory,HTTP_SCOPE,rev)
        with self.assertRaises(InvalidSource):
            publish_csv(self.root,CSV_SCOPE,rev,items,links)

    def test_manifest_count_and_json_duplicate_rejected(self):
        rev,items,links=stages()[0]
        directory,_=publish_csv(self.root,CSV_SCOPE,rev,items,links)
        m=parse_json((directory/"manifest.json").read_bytes())
        m["counts"]["items.csv"]+=1
        (directory/"manifest.json").write_bytes(json_bytes(m))
        with self.assertRaises(InvalidSource):
            read_csv_export(directory,CSV_SCOPE,rev)
        with self.assertRaises(InvalidSource):
            parse_json(b'{"scope":1,"scope":2}')

    def test_records_strict_schema_and_duplicate_or_orphan_links(self):
        rev,items,links=stages()[0]
        for bad_items,bad_links in [
            (items+[items[0]],links),
            (items,links+[links[0]]),
            (items,[{**links[0],"target_sku":"absent"}]),
            ([{**items[0],"quantity":"001"}],[]),
            ([{**items[0],"unexpected":"field"}],[]),
            ([{**items[0],"description":"bad\u0000"}],[]),
        ]:
            with self.subTest(bad_items=bad_items,bad_links=bad_links):
                with self.assertRaises(InvalidSource):
                    observation(CSV_SCOPE,rev,"CSV",bad_items,bad_links)

    def test_explicit_empty_export(self):
        directory,_=publish_csv(self.root,CSV_SCOPE,"empty",[],[])
        obs=read_csv_export(directory,CSV_SCOPE,"empty")
        with zipfile.ZipFile(io.BytesIO(snapshot_zip(obs))) as z:
            self.assertEqual(len(z.namelist()),1)
            self.assertEqual(parse_json(z.read(z.namelist()[0]))["partCount"],0)

    def test_real_sqlite_http_source_with_consistent_revision(self):
        path=self.root/"source.db"
        initialize_sqlite(path)
        token=secrets.token_urlsafe(32)
        with sqlite_http_source(path,HTTP_SCOPE,token) as port:
            for rev,items,links in stages():
                replace_sqlite(path,HTTP_SCOPE,rev,items,links)
                csv=observation(CSV_SCOPE,rev,"CSV",items,links)
                http=read_http_snapshot(port,HTTP_SCOPE,rev,token)
                self.assertEqual(csv.resources,http.resources)
            with self.assertRaises(InvalidSource):
                read_http_snapshot(port,HTTP_SCOPE,"stale",token)
            with self.assertRaises(InvalidSource):
                read_http_snapshot(port,HTTP_SCOPE,"r4",secrets.token_urlsafe(32))
            status,_,_=loopback_request(port,"GET","/reference/v1/snapshot")
            self.assertEqual(status,401)
            status,_,_=loopback_request(port,"GET","/other",token)
            self.assertEqual(status,404)

    def test_sqlite_validation_failure_preserves_existing_state(self):
        path=self.root/"source.db"
        initialize_sqlite(path)
        rev,items,links=stages()[0]
        replace_sqlite(path,HTTP_SCOPE,rev,items,links)
        before=sqlite_document(path,HTTP_SCOPE)
        with self.assertRaises(InvalidSource):
            replace_sqlite(path,HTTP_SCOPE,"r2",items,[{**links[0],"target_sku":"absent"}])
        self.assertEqual(sqlite_document(path,HTTP_SCOPE),before)

    def test_observation_is_immutable_and_forgery_rejected(self):
        rev,items,links=stages()[0]
        obs=observation(CSV_SCOPE,rev,"CSV",items,links)
        copy_rows=obs.resources
        copy_rows[0]["title"]="changed"
        self.assertNotEqual(obs.resources[0]["title"],"changed")
        forged=Observation(CSV_SCOPE,rev,json_bytes(copy_rows))
        # A canonical legitimate new observation can be constructed, but extra fields/invalid shapes cannot.
        copy_rows[0]["extra"]="not allowed"
        with self.assertRaises(InvalidSource):
            snapshot_zip(Observation(CSV_SCOPE,rev,json_bytes(copy_rows)))
        with self.assertRaises(InvalidSource):
            snapshot_zip(Observation(CSV_SCOPE,rev,b" "* (MAX_BYTES+1)))

    def test_sqlite_revision_cannot_be_reused(self):
        path=self.root/"source.db"
        initialize_sqlite(path)
        rev,items,links=stages()[0]
        replace_sqlite(path,HTTP_SCOPE,rev,items,links)
        before=sqlite_document(path,HTTP_SCOPE)
        with self.assertRaises(InvalidSource):
            replace_sqlite(path,HTTP_SCOPE,rev,items,links)
        self.assertEqual(sqlite_document(path,HTTP_SCOPE),before)
        replace_sqlite(path,HTTP_SCOPE,"r2",items,links)
        with self.assertRaises(InvalidSource):
            replace_sqlite(path,HTTP_SCOPE,rev,items,links)

    def test_safe_jdbc_root_rejects_options(self):
        with self.assertRaises(InvalidSource):
            safe_root(self.root/"bad;INIT=anything")
        self.assertEqual(safe_root(self.root),self.root.resolve())

    def test_http_wall_deadline_not_just_inactivity(self):
        import threading,time
        from http.server import HTTPServer,BaseHTTPRequestHandler
        class Slow(BaseHTTPRequestHandler):
            def log_message(self,*_): pass
            def do_GET(self):
                self.send_response(200);self.send_header("Content-Length","20");self.end_headers()
                try:
                    for _ in range(20):
                        self.wfile.write(b"x");self.wfile.flush();time.sleep(.06)
                except OSError:
                    pass
        server=HTTPServer(("127.0.0.1",0),Slow)
        th=threading.Thread(target=server.serve_forever,daemon=True);th.start()
        try:
            start=time.monotonic()
            with self.assertRaises((InvalidSource,OSError)):
                loopback_request(server.server_port,"GET","/slow",timeout=.22)
            self.assertLess(time.monotonic()-start,1.0)
        finally:
            server.shutdown();th.join(3);server.server_close()

    def test_real_diff_oracle_full_changes_relation_only_noop(self):
        before=()
        expected_counts=[{"CREATE":6},{"CREATE":2,"UPDATE":2,"DELETE":3},{"UPDATE":1},{}]
        for (rev,items,links),counts in zip(stages(),expected_counts):
            obs=observation(CSV_SCOPE,rev,"CSV",items,links)
            events=changes(before,obs.resources)
            self.assertEqual(dict(collections.Counter(e["changeType"] for e in events)),counts)
            self.assertEqual(len({(e["subjectType"],e["externalId"],e.get("relationId")) for e in events}),len(events))
            if rev=="r3":
                self.assertEqual(events[0]["subjectType"],"RELATION")
                self.assertNotEqual(events[0]["beforeHash"],events[0]["afterHash"])
            compare_changes(events,events)
            if events:
                altered=copy.deepcopy(events)
                altered[0]["afterHash"]="0"*64
                with self.assertRaises(InvalidSource):
                    compare_changes(altered,events)
            before=obs.resources


if __name__=="__main__":
    unittest.main(verbosity=2)
