import secrets
import socket
import sqlite3
import struct
import tempfile
import unittest
from pathlib import Path

from platform_wire_target_v2 import *
from verify_wire_goldens import scalar_payload

ROUTE=["ref-source","inventory","BATCH","target-A","wire-db","partition-a"]
EMPTY=hashed("eda-platform-projection-state-v2","0")


def claim_parts(route,sequence,epoch,prior,prior_projection,next_projection,batch_id,ordered):
    lane=hashed("eda-platform-lane-v2",*route)
    fields=[*route,"source-v1","target-v1","map-v1","r"+str(sequence),"a"*64,str(prior),prior_projection,next_projection,str(sequence),batch_id,
            str(epoch),str(len(ordered)),*ordered]
    plan=hashed("eda-platform-plan-v2",lane,"source-v1","target-v1","map-v1","r"+str(sequence),"a"*64,str(prior),prior_projection,next_projection)
    manifest=hashed("eda-platform-manifest-v2",plan,str(sequence),batch_id,str(len(ordered)),*ordered)
    return fields+[lane,plan,manifest],plan


def body(op,fields,tail=b""):
    return b"".join(frame(x) for x in (REQUEST,op,*fields))+tail


def entry_sample(route,sequence=1,batch_id="batch-1"):
    key=resource_key("catalog","InventoryItem","A")
    payload=scalar_payload({"name":("STRING","Pen")})
    kid=key_identity(key);pd=projection_payload(payload)
    next_projection=hashed("eda-platform-projection-state-v2","1",kid,pd)
    fields,plan=claim_parts(route,sequence,1,0,None,next_projection,batch_id,["0"*64])
    eid=hashed("eda-platform-event-id-v2",plan,str(sequence),batch_id,kid,"CREATE",None,pd)
    ed=hashed("eda-platform-event-v2",eid,kid,"CREATE",None,pd)
    bd=hashed("eda-platform-batch-v2","0","1",ed)
    fields,_=claim_parts(route,sequence,1,0,None,next_projection,batch_id,[bd])
    batch=b"".join(frame(x) for x in ("0","1",*key,"CREATE",None))+struct.pack(">i",len(payload))+payload+b"".join(frame(x) for x in (eid,ed,bd))
    return fields,batch,payload,next_projection


class RealWireTargetNegativeTests(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory(prefix="eda-wire-negative-");self.addCleanup(self.tmp.cleanup)
        self.path=Path(self.tmp.name)/"data.sqlite";self.rx=WireTarget(self.path,ROUTE,create=True)
    def empty(self,seq=1,epoch=1,prior=0,prior_projection=None):
        return claim_parts(ROUTE,seq,epoch,prior,prior_projection,prior_projection or EMPTY,"batch-"+str(seq),[])[0]
    def test_truncated_trailing_numeric_cross_lane_frames(self):
        fields=self.empty()
        raw=body("claim",fields)
        for malformed in (raw[:-1],raw+b"x",struct.pack(">i",0x7fffffff)+raw,body("claim",fields,frame("trailing"))):
            with self.assertRaises(InvalidSource):self.rx.execute_frame("claim",malformed)
        bad=list(fields);bad[14]="01"
        with self.assertRaises(InvalidSource):self.rx.execute_frame("claim",body("claim",bad))
        other=list(ROUTE);other[5]="partition-b"
        cross=claim_parts(other,1,1,0,None,EMPTY,"batch-1",[])[0]
        with self.assertRaises(InvalidSource):self.rx.execute_frame("claim",body("claim",cross))
        self.assertEqual(self.rx.inspect()["consumed"],0)
    def test_payload_tamper_and_valid_finish(self):
        fields,batch,payload,next_projection=entry_sample(ROUTE)
        self.rx.execute_frame("claim",body("claim",fields))
        tampered=batch.replace(payload,payload.replace(b"Pen",b"Bad"),1)
        with self.assertRaises(InvalidSource):self.rx.execute_frame("apply",body("apply",fields,tampered))
        self.assertEqual(self.rx.inspect()["rows"],{})
        self.rx.execute_frame("apply",body("apply",fields,batch))
        self.rx.execute_frame("finish",body("finish",fields))
        self.assertEqual(self.rx.inspect()["projection"],next_projection)
        self.assertEqual(WireTarget(self.path,ROUTE).inspect()["consumed"],1)
    def test_abort_gap_and_empty_noop_exact_terminal(self):
        fields=self.empty()
        self.rx.execute_frame("claim",body("claim",fields))
        aborted=self.rx.execute_frame("abort",body("abort",fields))
        self.assertEqual(self.rx.execute_frame("abort",body("abort",fields)),aborted)
        with self.assertRaises(InvalidSource):self.rx.execute_frame("finish",body("finish",fields))
        self.assertEqual(self.rx.inspect()["successful"],0)
        # sequence advances but success baseline stays zero until FINISHED
        f2=self.empty(2,2,0,None)
        self.rx.execute_frame("claim",body("claim",f2))
        finished=self.rx.execute_frame("finish",body("finish",f2))
        self.assertEqual(self.rx.inspect()["consumed"],2)
        self.assertEqual(self.rx.inspect()["successful"],2)
        self.assertEqual(self.rx.execute_frame("terminal",body("terminal",f2)).split(frame("TERMINAL"))[-1],
                         finished.split(frame("TERMINAL"))[-1])
        self.assertEqual(self.rx.inspect()["projection"],EMPTY)
    def test_drifted_target_rejects_next_claim(self):
        fields,batch,_,pd=entry_sample(ROUTE)
        self.rx.execute_frame("claim",body("claim",fields));self.rx.execute_frame("apply",body("apply",fields,batch))
        self.rx.execute_frame("finish",body("finish",fields))
        with sqlite3.connect(self.path) as db:db.execute("UPDATE resource SET payload=x'00000000'")
        f2=self.empty(2,2,1,pd)
        with self.assertRaises(InvalidSource):self.rx.execute_frame("claim",body("claim",f2))
    def test_duplicate_and_malformed_http_headers_rejected(self):
        token=secrets.token_urlsafe(32)
        payload=body("claim",self.empty())
        with wire_http(self.rx,token) as port:
            def status(headers):
                with socket.create_connection(("127.0.0.1",port),timeout=3) as s:
                    raw=("POST /reference/v2/claim HTTP/1.0\r\n"+headers+"\r\n").encode("ascii")+payload
                    s.sendall(raw);s.shutdown(socket.SHUT_WR)
                    return s.makefile("rb").readline()
            base=f"Authorization: Bearer {token}\r\nContent-Type: application/octet-stream\r\nContent-Length: {len(payload)}\r\n"
            self.assertIn(b"401",status(base+f"Authorization: Bearer {token}\r\n"))
            self.assertIn(b"409",status(base+f"Content-Length: {len(payload)}\r\n"))
            self.assertIn(b"409",status(base+"Transfer-Encoding: chunked\r\n"))
            self.assertIn(b"409",status(base+"Content-Type: application/octet-stream\r\n"))
            self.assertNotIn(b"200",status(base+"Malformed\r\nTransfer-Encoding: chunked\r\n"))
            self.assertNotIn(b"200",status(base+"X-Test: bare-LF\n"))
        self.assertEqual(self.rx.inspect()["consumed"],0)

if __name__=="__main__":unittest.main(verbosity=2)
