import copy
import secrets
import sqlite3
import tempfile
import unittest
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

from platform_conformance import stages, event_handoff, changes
from platform_source import observation
from platform_receiver import *
from platform_source import loopback_request, parse_json, json_bytes, digest, InvalidSource

LANE="inventory-reference"


class ReceiverConformance(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory(prefix="eda-rx-test-")
        self.addCleanup(self.tmp.cleanup)
        self.path=Path(self.tmp.name)/"receiver.sqlite"
        self.rx=Receiver(self.path,LANE,create=True)

    def plan(self,before,after,sequence,epoch=None,batch_size=2):
        batch=f"batch-{sequence}"
        events=event_diff(before,after,LANE,sequence,batch)
        parts=batches(events,batch_size)
        return claim_for(LANE,sequence,batch,epoch or sequence,parts),parts

    def accept(self,client,c,parts):
        confirmation=client.claim(c)
        self.assertEqual(confirmation["manifestDigest"],digest(json_bytes(c["manifest"])))
        for p in parts:
            expect={"ordinal":p["ordinal"],"digest":digest(json_bytes(p))}
            self.assertEqual(client.apply(c,p),expect)
            self.assertEqual(client.apply(c,p),expect) # exact retry is stable
        return client.finish(c)

    def assert_business(self,items,links):
        visible=self.rx.inspect()
        self.assertEqual(visible["items"],sorted(items,key=lambda r:r["sku"]))
        self.assertEqual(visible["links"],sorted(links,key=lambda r:r["link_id"]))

    def test_full_incremental_relation_only_noop_direct_and_http(self):
        token=secrets.token_urlsafe(32)
        before={}
        with http_receiver(self.rx,token) as port:
            remote=HttpReceiverClient(port,token)
            for i,(revision,items,links) in enumerate(stages(),1):
                after=observations(items,links)
                c,parts=self.plan(before,after,i)
                client=self.rx if i%2 else remote
                receipt=self.accept(client,c,parts)
                self.assertEqual(receipt["kind"],"FINISHED")
                self.assertEqual(receipt["baseline"],i)
                # Opposite transport and fresh process-style instance see same immutable receipt.
                self.assertEqual(remote.terminal(c),receipt)
                self.assertEqual(Receiver(self.path,LANE).terminal(c),receipt)
                self.assertEqual(client.finish(c),receipt)
                self.assertEqual(self.rx.inspect()["consumed"],i)
                self.assert_business(items,links)
                before=after

    def test_staged_effect_not_visible_until_finish_and_restart(self):
        rev,items,links=stages()[0];c,parts=self.plan({},observations(items,links),1)
        self.rx.claim(c)
        for p in parts:self.rx.apply(c,p)
        self.assert_business([],[])
        reopened=Receiver(self.path,LANE)
        self.assertEqual(reopened.inspect()["baseline"],0)
        self.assertEqual(reopened.apply(c,parts[0])["ordinal"],0)
        result=reopened.finish(c)
        self.assertEqual(result,self.rx.terminal(c))
        self.assert_business(items,links)

    def test_stale_fence_and_concurrent_claim(self):
        rev,items,links=stages()[0];c,parts=self.plan({},observations(items,links),1)
        self.rx.claim(c)
        revised={**c,"epoch":2}
        self.rx.apply(c,parts[0])
        with ThreadPoolExecutor(max_workers=3) as executor:
            future=executor.submit(Receiver(self.path,LANE).claim,revised)
            self.assertEqual(future.result()["epoch"],2)
            failures=[executor.submit(self.rx.apply,c,parts[0]),executor.submit(self.rx.finish,c),executor.submit(self.rx.abort,c)]
            for f in failures:
                with self.assertRaises(InvalidSource): f.result()
        self.rx.claim(revised)
        for p in parts:self.rx.apply(revised,p)
        receipt=self.rx.finish(revised)
        self.assertEqual(receipt["epoch"],2)
        self.assertEqual(self.rx.terminal(c),receipt) # exact identity observed, not a stale write
        with self.assertRaises(InvalidSource):self.rx.finish(c)

    def test_abort_consumes_sequence_but_not_baseline(self):
        rev,items,links=stages()[0];c,parts=self.plan({},observations(items,links),1)
        self.rx.claim(c);self.rx.apply(c,parts[0])
        abort=self.rx.abort(c)
        self.assertEqual(abort["kind"],"ABORTED")
        self.assertEqual(abort["baseline"],0)
        self.assertEqual(self.rx.inspect()["consumed"],1)
        self.assert_business([],[])
        self.assertEqual(self.rx.abort(c),abort)
        with self.assertRaises(InvalidSource): self.rx.finish(c)
        c2,p2=self.plan({},observations(items,links),2,epoch=2)
        self.accept(self.rx,c2,p2)
        self.assert_business(items,links)
        self.assertEqual(self.rx.terminal(c),abort)

    def test_incomplete_manifest_and_out_of_order_rejected(self):
        rev,items,links=stages()[0];c,parts=self.plan({},observations(items,links),1)
        self.rx.claim(c)
        with self.assertRaises(InvalidSource): self.rx.apply(c,parts[1])
        self.rx.apply(c,parts[0])
        with self.assertRaises(InvalidSource): self.rx.finish(c)
        self.assertIsNone(self.rx.terminal(c))
        self.assert_business([],[])

    def test_payload_tamper_detected_even_with_new_manifest(self):
        rev,items,links=stages()[0];c,parts=self.plan({},observations(items,links),1)
        altered=copy.deepcopy(parts[0])
        altered["events"][0]["value"]["quantity"]="999"
        c["manifest"][0]=digest(json_bytes(altered))
        self.rx.claim(c)
        with self.assertRaises(InvalidSource):self.rx.apply(c,altered)
        self.assert_business([],[])

    def test_finish_failure_rolls_back_partially_applied_business_updates(self):
        # Second event references an old hash that does not exist. First create must roll back.
        rev,items,links=stages()[0]
        c,parts=self.plan({},observations(items,[]),1,batch_size=100)
        first,second=parts[0]["events"][:2]
        second["operation"]="UPDATE"
        second["before"]="3"*64
        body={k:v for k,v in second.items() if k!="eventId"}
        second["eventId"]=event_id(LANE,1,"batch-1",body)
        c["manifest"][0]=digest(json_bytes(parts[0]))
        self.rx.claim(c);self.rx.apply(c,parts[0])
        with self.assertRaises(InvalidSource):self.rx.finish(c)
        self.assert_business([],[])
        self.assertIsNone(self.rx.terminal(c))
        self.assertEqual(self.rx.abort(c)["kind"],"ABORTED")

    def test_foreign_key_failure_is_atomic(self):
        _,items,links=stages()[0]
        c,parts=self.plan({},observations(items[:1],[links[0]]),1)
        self.rx.claim(c)
        for p in parts:self.rx.apply(c,p)
        with self.assertRaises((InvalidSource,sqlite3.IntegrityError)):
            self.rx.finish(c)
        self.assert_business([],[])
        self.assertIsNone(self.rx.terminal(c))

    def test_conflicting_duplicate_logical_key_across_batches_rejected(self):
        _,items,_=stages()[0]
        c,parts=self.plan({},observations(items[:1],[]),1)
        duplicate=copy.deepcopy(parts[0]);duplicate["ordinal"]=1
        c["manifest"].append(digest(json_bytes(duplicate)))
        self.rx.claim(c);self.rx.apply(c,parts[0])
        with self.assertRaises(InvalidSource):self.rx.apply(c,duplicate)

    def test_exact_terminal_identity_and_global_epoch(self):
        c,p=self.plan({}, {},1,epoch=7)
        self.accept(self.rx,c,p) # empty manifest accepted
        with self.assertRaises(InvalidSource):self.rx.terminal({**c,"batchId":"wrong"})
        with self.assertRaises(InvalidSource):self.rx.claim({**c,"sequence":2,"batchId":"batch-2"})
        c2,p2=self.plan({}, {},2,epoch=8)
        self.rx.claim(c2)
        self.assertEqual(self.rx.terminal(c)["kind"],"FINISHED")
        with self.assertRaises(InvalidSource):Receiver(self.path,"wrong-lane")

    def test_defensive_request_freeze_at_transaction_boundary(self):
        from contextlib import contextmanager
        _,items,_=stages()[0]
        c,parts=self.plan({},observations(items[:1],[]),1)
        orig_tx=self.rx.tx
        caller=copy.deepcopy(c)
        @contextmanager
        def mutation():
            caller["epoch"]=99
            with orig_tx() as db: yield db
        self.rx.tx=mutation
        try: self.assertEqual(self.rx.claim(caller)["epoch"],1)
        finally: self.rx.tx=orig_tx
        caller=copy.deepcopy(parts[0])
        @contextmanager
        def mutation2():
            caller["events"][0]["value"]["name"]="mutated"
            with orig_tx() as db: yield db
        self.rx.tx=mutation2
        try: self.rx.apply(c,caller)
        finally: self.rx.tx=orig_tx
        self.rx.finish(c)
        self.assert_business(items[:1],[])

    def test_live_and_terminal_caps_fail_closed(self):
        from unittest.mock import patch
        _,items,_=stages()[0]
        c,parts=self.plan({},observations(items,[]),1)
        self.rx.claim(c)
        for b in parts:self.rx.apply(c,b)
        with patch("platform_receiver.MAX_LIVE_ITEMS",1):
            with self.assertRaises(InvalidSource):self.rx.finish(c)
        self.assert_business([],[])
        self.rx.abort(c)
        c2,_=self.plan({}, {},2)
        with patch("platform_receiver.MAX_SEQUENCES",1):
            with self.assertRaises(InvalidSource):self.rx.claim(c2)
        self.assertEqual(self.rx.terminal(c)["kind"],"ABORTED")

    def test_invalid_http_ack_fails_closed(self):
        import threading
        from http.server import HTTPServer,BaseHTTPRequestHandler
        class BadReceipt(BaseHTTPRequestHandler):
            def log_message(self,*_):pass
            def do_POST(self):
                self.rfile.read(int(self.headers["Content-Length"]))
                body=json_bytes({"result":{"manifestDigest":"0"*64,"epoch":1}})
                self.send_response(200);self.send_header("Content-Type","application/json")
                self.send_header("Content-Length",str(len(body)));self.end_headers();self.wfile.write(body)
        server=HTTPServer(("127.0.0.1",0),BadReceipt)
        worker=threading.Thread(target=server.serve_forever,daemon=True);worker.start()
        try:
            c,_=self.plan({}, {},1)
            client=HttpReceiverClient(server.server_port,secrets.token_urlsafe(32))
            with self.assertRaises(InvalidSource):client.claim(c)
        finally:
            server.shutdown();worker.join(3);server.server_close()

    def test_drift_detected_even_if_cached_hash_matches(self):
        _,items,_=stages()[0]
        before=observations(items[:1],[])
        c,parts=self.plan({},before,1);self.accept(self.rx,c,parts)
        with sqlite3.connect(self.path) as db:
            db.execute("UPDATE item SET payload='{}' WHERE sku='A'")
        after=observations([{**items[0],"quantity":"11"}],[])
        c2,p2=self.plan(before,after,2)
        self.rx.claim(c2);self.rx.apply(c2,p2[0])
        with self.assertRaises(InvalidSource):self.rx.finish(c2)
        self.assertEqual(self.rx.inspect()["baseline"],1)

    def test_post_success_consumer_mapping_unit(self):
        scope="REF-CSV-0123456789abcdef"
        before=()
        for sequence,(revision,items,links) in enumerate(stages(),1):
            after=observation(scope,revision,"CSV",items,links).resources
            expected=changes(before,after)
            # Unit oracle only; actual Java ChangeResp input requires real EDA application.
            receipt=event_handoff(expected,before,after,self.rx,self.rx,sequence,sequence)
            self.assertEqual(len(receipt),64)
            self.assert_business(items,links)
            before=after

    def test_http_auth_and_unknown_response_reconciliation(self):
        _,items,links=stages()[0];c,parts=self.plan({},observations(items,links),1)
        token=secrets.token_urlsafe(32)
        with http_receiver(self.rx,token) as port:
            client=HttpReceiverClient(port,token)
            malformed,_,_=loopback_request(port,"POST","/reference/v1/terminal",body=b"{}",headers={"Authorization":"Bearer é","Content-Type":"application/json"})
            self.assertEqual(malformed,401)
            wrong=HttpReceiverClient(port,secrets.token_urlsafe(32))
            with self.assertRaises(InvalidSource):wrong.claim(c)
            self.assertEqual(self.rx.inspect()["consumed"],0)
            client.claim(c)
            for p in parts:client.apply(c,p)
            # Intentionally discard finish reply at application boundary.
            client.finish(c)
            prior=client.terminal(c)
            self.assertEqual(prior,client.finish(c))
            self.assertEqual(prior["baseline"],1)
            self.assert_business(items,links)

if __name__=="__main__":unittest.main(verbosity=2)
