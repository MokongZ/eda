"""Executable examples for the proposed contract, independent of production Java."""
import io
import json
import socket
import unittest
from types import SimpleNamespace
from unittest.mock import patch
from sim import CASES, EVENTS, Handler, quality_rows, request, sources


from reference import (EventLog, Lease, Links, Receiver, ReviewRequired, Source, Versions, reclaimable,
                       Window, candidates, deletions)

TASK = Source("A", "tasks", "main", "Task")
REQ = Source("A", "req", "main", "Requirement")


class Contract(unittest.TestCase):
    def test_deletion_boundaries(self):
        for mode in ("DELTA", "EVENT"):
            self.assertFalse(deletions("ab", "a", mode, True, True))
            self.assertEqual(deletions("ab", "a", mode, valid=True, explicit=["b"]), {"b"})
        for complete, valid in ((False, True), (True, False), (False, False)):
            self.assertFalse(deletions("ab", "a", "FULL", complete, valid))
        self.assertEqual(deletions("ab", "a", "FULL", True, True), {"b"})
        with self.assertRaises(ValueError):
            deletions("ab", "a", "EVENT", explicit=["a"])

        with self.assertRaises(ValueError):
            deletions("ab", "a", "FULL", True, True, ["b"])

    def test_empty_and_threshold(self):
        for after in ("", "a"):
            with self.assertRaises(ReviewRequired):
                deletions("abc", after, "FULL", True, True)
        self.assertEqual(deletions("abc", "a", "FULL", True, True, max_ratio=.8), {"b", "c"})
        self.assertEqual(deletions("a", "", "FULL", True, True, confirmed=True), {"a"})
        self.assertFalse(deletions("a", "", "FULL", False, True, confirmed=True))

    def test_project_and_source_isolation(self):
        a, b = CASES["requirements"][:2]
        self.assertNotEqual(REQ.key(a), Source("B", "req", "main", "Requirement").key(b))
        with self.assertRaises(ValueError):
            REQ.key(dict(a, id=""))
        log = EventLog()
        e = EVENTS["e1"]
        for src in [TASK, Source("B", "tasks", "main", "Task"), Source("A", "other", "main", "Task"),
                    Source("A", "tasks", "other", "Task"), Source("A", "tasks", "main", "Other")]:
            item = dict(e, task=dict(e["task"], project=src.project))
            self.assertEqual(log.accept(src, item), "apply")
            self.assertEqual(log.accept(src, item), "duplicate")
        self.assertEqual(log.accept(TASK, dict(e, eventId="e9"), "other"), "apply")
        self.assertEqual(len(log.latest), 6)
        with self.assertRaises(ValueError):
            log.accept(TASK, dict(e, task=dict(e["task"], project="B")))

    def test_receipt_order(self):
        log = EventLog()
        e = EVENTS["e1"]
        for item, result in [(e, "apply"), (e, "duplicate"), (dict(e, revision=2), "conflict"),
                             (EVENTS["e2"], "apply"), (EVENTS["e3"], "stale"),
                             (dict(e, eventId="e4", revision=2), "conflict"),
                             (dict(e, eventId="e5", revision=None), "review")]:
            self.assertEqual(log.accept(TASK, item), result)
        for invalid in (True, False, 1.0, "1", 0, -1):
            self.assertEqual(log.accept(TASK, dict(e, revision=invalid)), "review")
        self.assertEqual(log.latest[TASK.key(e["task"])][0], 2)

    def test_immutable_version_references(self):
        versions = Versions()
        body = {"exclude": []}
        versions.publish("v1", body)
        first = versions.start()
        body["exclude"].append("R2")
        versions.publish("v2", body)
        second = versions.start()
        with self.assertRaises(ValueError):
            versions.publish("v1", body)
        self.assertEqual(versions.resolve(first), {"exclude": []})
        self.assertEqual(versions.resolve(second), body)
        replay = versions.start("v1")
        self.assertEqual(versions.resolve(first), versions.resolve(replay))
        self.assertEqual([v for v, _ in versions.runs], CASES["scenarios"]["5"]["expect"]["history"])

    def test_quality(self):
        rows = quality_rows()
        valid = {REQ.key(r) for r in rows if isinstance(r["title"], str)}
        before = {REQ.key(r) for r in quality_rows(False)}
        self.assertEqual((len(before), len(valid), len(before-valid)), (100, 98, 2))
        self.assertFalse(deletions(before, valid, "FULL", True, False))

    def test_matching(self):
        rows = CASES["requirements"]
        for event, expected in [("e1", ["A/1"]), ("e2", ["A/2", "A/3"])]:
            self.assertEqual(candidates(rows, EVENTS[event]["task"]), expected)
        self.assertEqual(candidates(rows, dict(EVENTS["e1"]["task"], reqRef=None)), [])

    def test_evidence_and_lock(self):
        links = Links()
        live = {"A/2", "A/3"}
        links.replace("r1", {"A/2"}, 0)
        links.replace("r2", {"A/2"}, 1)
        links.replace("r1", set(), 2)
        self.assertEqual(links.effective(live), {"A/2"})
        links.replace("r2", live, 3)
        self.assertFalse(links.effective(live))
        links.decide("A/2", True)
        with self.assertRaises(ValueError):
            links.replace("r2", {"A/3"}, 4)
        links.replace("r2", {"A/3"}, 5)
        self.assertEqual(links.effective(live), {"A/2"})
        self.assertFalse(links.effective({"A/3"}))
        with self.assertRaises(ValueError):
            links.decide("A/2", False)

    def test_channel_order(self):
        case = CASES["scenarios"]["M"]
        log = EventLog()
        # A normalized event from either channel shares the source revision domain.
        channels = dict(zip(case["channels"], case["events"]))
        self.assertEqual([log.accept(TASK, EVENTS[e]) for e in channels.values()], case["expect"])
        self.assertEqual(log.accept(TASK, dict(EVENTS["e1"], revision=None)), "review")

    def test_lease(self):
        case = CASES["scenarios"]["Q"]
        work = Lease()
        old = work.claim(case["start"], case["ttl"])
        with self.assertRaises(ValueError):
            work.commit(old, case["retry"])
        new = work.claim(case["retry"], case["ttl"])
        with self.assertRaises(ValueError):
            work.commit(old, case["retry"])
        work.commit(new, case["retry"])
        self.assertTrue(work.done)

    def test_lost_ack(self):
        case = CASES["scenarios"]["R"]
        receiver = Receiver()
        args = (case["subscriber"], case["change"], {"id": 1})
        with self.assertRaises(TimeoutError):
            receiver.deliver(*args, lose_ack=case["loseAck"])
        receiver.deliver(*args)
        self.assertEqual(len(receiver.applied), case["expect"])
        receiver.deliver("Y", args[1], args[2])
        self.assertEqual(len(receiver.applied), 2)

    def test_retention(self):
        case = CASES["scenarios"]["S"]
        self.assertEqual(reclaimable(case["expired"], case["baselines"]), set(case["expect"]))

    def test_in_memory_http(self):
        req = SimpleNamespace(role="req", inbox=[])
        task = SimpleNamespace(role="task", target=req)

        def call(server, path, method="GET", payload=None):
            data = json.dumps(payload).encode() if payload is not None else b""
            head = f"{method} {path} HTTP/1.0\r\nContent-Length: {len(data)}\r\n\r\n"
            output = io.BytesIO()
            stream = SimpleNamespace(makefile=lambda *args: io.BytesIO(head.encode()+data),
                                     sendall=output.write)
            Handler(stream, ("127.0.0.1", 0), server)
            headers, raw = output.getvalue().split(b"\r\n\r\n", 1)
            return int(headers.split()[1]), json.loads(raw)

        with patch("sim.request", call):
            self.check_routes(call, req, task)

    def check_routes(self, call, req, task):
        win = Window()
        for case in ("2", "4"):
            spec = CASES["scenarios"][case]
            win.begin(spec["window"], len(spec["pages"]))
            for i in spec["pages"]:
                status, page = call(req, f"/{spec['window']}?page={i}")
                self.assertEqual(status, 200)
                win.add(i, page)
                if case == "4" and i < 4:
                    self.assertEqual(candidates(win.visible, EVENTS["e2"]["task"]), [])
            if case == "2":
                self.assertEqual(candidates(win.visible, EVENTS["e1"]["task"]), spec["expect"]["links"])
                win.begin("v2", 4)
                win.add(1, call(req, "/interrupted?page=1")[1])
                self.assertEqual(call(req, "/interrupted?page=2")[0], 503)
                self.assertEqual(len(win.visible), 2)
                with self.assertRaises(ValueError):
                    win.add(2, call(req, "/v1?page=2")[1])
            else:
                self.assertEqual(candidates(win.visible, EVENTS["e2"]["task"]), spec["expect"]["candidates"])
        self.assertEqual(call(req, "/limited")[0], 429)
        self.assertEqual(call(req, "/schema")[1], {"title": "summary"})
        rows = []
        for i in range(1, 5):
            status, page = call(req, f"/requirements?page={i}")
            self.assertEqual((status, page["next"]), (200, i+1 if i < 4 else None))
            rows.extend(page["items"])
        self.assertEqual(rows, CASES["requirements"])
        self.assertEqual(call(req, "/failure")[0], 503)
        self.assertEqual(call(req, "/requirements?page=0")[0], 400)
        for eid in ["e1", "e1", "e2", "e3"]:
            self.assertEqual(call(task, "/send/"+eid, "POST")[0], 202)
        self.assertEqual(call(req, "/inbox")[1], [EVENTS[i] for i in ("e1","e1","e2","e3")])
        with patch("sim.INBOX_LIMIT", 4):
            self.assertEqual(call(task, "/send/e1", "POST")[0], 429)
        self.assertEqual(call(req, "/inbox", "POST", dict(EVENTS["e1"], revision=True))[0], 400)
        self.assertEqual(call(req, "/reset", "POST"), (200, []))
        self.assertEqual(call(req, "/inbox"), (200, []))


class LiveHTTP(unittest.TestCase):
    def test_http(self):
        with sources() as (req, task):
            Contract.check_routes(self, request, req, task)
            with self.assertRaises(socket.timeout):
                request(req, "/slow", timeout=0.03)
