"""Standalone transactional reference receiver for ordinary inventory events.

NOT wired to the EDA executable. Direct local and authenticated loopback HTTP use
the same SQLite business schema/protocol. Never use this small bounded example
as a production receiver or claim it proves the Java platform checkpoint.
"""
from __future__ import annotations

import hashlib
import hmac
import os
import socket
import re
import sqlite3
import threading
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

from platform_source import (InvalidSource, digest, field, identifier, json_bytes,
                             loopback_request, parse_json, require, token_ok)

MAX_BATCHES=64
MAX_BATCH_EVENTS=100
MAX_TOTAL_EVENTS=2000
MAX_TOTAL_BYTES=2*1024*1024
MAX_BATCH_BYTES=256*1024
MAX_BODY=MAX_BATCH_BYTES+16384
MAX_SEQUENCES=1000
MAX_LIVE_ITEMS=10000
MAX_LIVE_LINKS=20000
DIGEST=re.compile(r"[a-f0-9]{64}\Z")
ITEM_KEYS={"sku","name","description","quantity"}
LINK_KEYS={"link_id","owner_sku","target_sku","kind","note"}


def frozen(value,limit=MAX_BODY):
    raw=json_bytes(value)
    require(len(raw)<=limit,"reference request byte cap")
    return parse_json(raw)


def hash_ok(value):
    require(type(value) is str and DIGEST.fullmatch(value),"invalid digest")
    return value


def integer(value,limit=2**63-1):
    require(type(value) is int and 1<=value<=limit,"invalid positive integer")
    return value


def make_key(kind,value):
    require(type(value) is dict,"invalid business payload")
    if kind=="RESOURCE":
        require(set(value)==ITEM_KEYS,"invalid item payload")
        sku=identifier(value["sku"])
        field(value["name"]); field(value["description"])
        require(type(value["quantity"]) is str and re.fullmatch(r"0|[1-9][0-9]{0,8}",value["quantity"]),"invalid quantity")
        return ["catalog","InventoryItem",sku]
    require(kind=="RELATION" and set(value)==LINK_KEYS,"invalid relation payload")
    owner=identifier(value["owner_sku"]);target=identifier(value["target_sku"]);kind_id=identifier(value["kind"])
    lid=identifier(value["link_id"]);field(value["note"])
    return ["catalog","InventoryItem",owner,"OUT",kind_id,"catalog","InventoryItem",target,lid]


def key_ok(kind,key):
    require(type(key) is list,"invalid typed key")
    if kind=="RESOURCE":
        require(len(key)==3 and key[:2]==["catalog","InventoryItem"],"invalid resource key")
        identifier(key[2])
    else:
        require(kind=="RELATION" and len(key)==9 and key[:2]==["catalog","InventoryItem"] and
                key[3]=="OUT" and key[5:7]==["catalog","InventoryItem"],"invalid relation key")
        for n in (2,4,7,8): identifier(key[n])


def phase(event):
    if event["kind"]=="RESOURCE": return 3 if event["operation"]=="DELETE" else 0
    return 1 if event["operation"]=="DELETE" else 2


def event_id(lane,sequence,batch,body):
    return digest(json_bytes({"domain":"eda-reference-event-v1","lane":lane,"sequence":sequence,"batchId":batch,"event":body}))


def validate_event(event,lane,sequence,batch):
    require(type(event) is dict and set(event)=={"kind","operation","key","before","after","value","eventId"},"invalid event schema")
    kind,op,key=event["kind"],event["operation"],event["key"]
    key_ok(kind,key)
    require(op in {"CREATE","UPDATE","DELETE"},"invalid operation")
    before,after,val=event["before"],event["after"],event["value"]
    if op=="CREATE": require(before is None,"CREATE must have no previous hash")
    else: hash_ok(before)
    if op=="DELETE": require(after is None and val is None,"DELETE must have no new payload")
    else:
        hash_ok(after)
        require(make_key(kind,val)==key and digest(json_bytes(val))==after,"business payload/hash/key mismatch")
        if op=="UPDATE": require(before!=after,"UPDATE must change value")
    body={k:v for k,v in event.items() if k!="eventId"}
    require(hash_ok(event["eventId"])==event_id(lane,sequence,batch,body),"event identity mismatch")
    return phase(event)


def observations(items,links):
    """Map ordinary CSV/HTTP item and link records to business receiver key/value pairs."""
    out={}
    for kind,rows in (("RESOURCE",items),("RELATION",links)):
        for val in rows:
            key=make_key(kind,val); k=(kind,tuple(key))
            require(k not in out,"duplicate business key")
            out[k]=frozen(val,16384)
    return out


def event_diff(before,after,lane,sequence,batch):
    identifier(lane);identifier(batch);integer(sequence)
    result=[]
    for k in sorted(set(before)|set(after)):
        old,new=before.get(k),after.get(k)
        if old==new: continue
        body={"kind":k[0],"key":list(k[1]),"operation":"CREATE" if old is None else "DELETE" if new is None else "UPDATE",
              "before":digest(json_bytes(old)) if old else None,"after":digest(json_bytes(new)) if new else None,"value":new}
        result.append({**body,"eventId":event_id(lane,sequence,batch,body)})
    return sorted(result,key=phase)


def batches(events,size=50):
    require(type(size) is int and 1<=size<=MAX_BATCH_EVENTS and len(events)<=MAX_TOTAL_EVENTS,"batch size")
    result=[{"ordinal":i//size,"events":events[i:i+size]} for i in range(0,len(events),size)]
    require(len(result)<=MAX_BATCHES and sum(len(json_bytes(b)) for b in result)<=MAX_TOTAL_BYTES and
            all(len(json_bytes(b))<=MAX_BATCH_BYTES for b in result),"batch budget")
    return result


def claim_for(lane,sequence,batch,epoch,parts):
    return {"lane":lane,"sequence":sequence,"batchId":batch,"epoch":epoch,"manifest":[digest(json_bytes(p)) for p in parts]}


def validate_claim(claim,lane):
    require(type(claim) is dict and set(claim)=={"lane","sequence","batchId","epoch","manifest"} and claim["lane"]==lane,"lane or claim schema")
    integer(claim["sequence"],MAX_SEQUENCES);integer(claim["epoch"]);identifier(claim["batchId"])
    m=claim["manifest"]
    require(type(m) is list and len(m)<=MAX_BATCHES,"manifest cap")
    for h in m: hash_ok(h)
    return digest(json_bytes(m))


SCHEMA="""
CREATE TABLE state(lane TEXT PRIMARY KEY,consumed INTEGER NOT NULL,baseline INTEGER NOT NULL,epoch INTEGER NOT NULL,
 pending_sequence INTEGER,pending_batch TEXT,pending_manifest TEXT);
CREATE TABLE terminal(sequence INTEGER PRIMARY KEY,batch_id TEXT NOT NULL,manifest_digest TEXT NOT NULL,
 epoch INTEGER NOT NULL,kind TEXT NOT NULL CHECK(kind IN ('FINISHED','ABORTED')),receipt TEXT NOT NULL);
CREATE TABLE staged(ordinal INTEGER PRIMARY KEY,payload TEXT NOT NULL,digest TEXT NOT NULL,
 event_count INTEGER NOT NULL,nbytes INTEGER NOT NULL);
CREATE TABLE staged_key(event_id TEXT PRIMARY KEY,logical_key TEXT NOT NULL UNIQUE);
CREATE TABLE item(sku TEXT PRIMARY KEY,payload TEXT NOT NULL,hash TEXT NOT NULL);
CREATE TABLE relation(link_id TEXT PRIMARY KEY,owner TEXT NOT NULL REFERENCES item(sku) DEFERRABLE INITIALLY DEFERRED,
 target TEXT NOT NULL REFERENCES item(sku) DEFERRABLE INITIALLY DEFERRED,
 logical_key TEXT UNIQUE NOT NULL,payload TEXT NOT NULL,hash TEXT NOT NULL);
"""


class Receiver:
    def __init__(self,path,lane,create=False):
        candidate=Path(path)
        require(not candidate.is_symlink(),"receiver database symlink refused")
        self.path=candidate.resolve()
        self.lane=identifier(lane)
        if create:
            try:
                fd=os.open(self.path,os.O_CREAT|os.O_EXCL|os.O_WRONLY|os.O_NOFOLLOW,0o600)
                os.close(fd)
            except FileExistsError as exc: raise InvalidSource("receiver database already exists") from exc
            with self.tx() as db:
                # executescript has implicit commit; explicit schema statements preserve transaction.
                for statement in SCHEMA.split(";"):
                    if statement.strip(): db.execute(statement)
                db.execute("INSERT INTO state VALUES (?,0,0,0,NULL,NULL,NULL)",(self.lane,))
        require(self.path.is_file(),"receiver database missing")
        with self.tx() as db: self.state(db)

    @contextmanager
    def tx(self):
        db=sqlite3.connect(self.path.as_uri()+"?mode=rw",uri=True,timeout=5,isolation_level=None)
        db.row_factory=sqlite3.Row
        try:
            db.execute("PRAGMA foreign_keys=ON")
            db.execute("PRAGMA busy_timeout=5000")
            db.execute("BEGIN IMMEDIATE")
            yield db
            db.commit()
        except BaseException:
            db.rollback()
            raise
        finally: db.close()

    def state(self,db):
        row=db.execute("SELECT * FROM state").fetchall()
        require(len(row)==1 and row[0]["lane"]==self.lane,"receiver lane mismatch")
        return row[0]

    def terminal_match(self,db,c,manifest):
        row=db.execute("SELECT * FROM terminal WHERE sequence=?",(c["sequence"],)).fetchone()
        if row is None: return None
        require(row["batch_id"]==c["batchId"] and row["manifest_digest"]==manifest,"terminal identity mismatch")
        return row

    def terminal(self,c):
        c=frozen(c)
        manifest=validate_claim(c,self.lane)
        with self.tx() as db:
            self.state(db)
            row=self.terminal_match(db,c,manifest)
            return None if row is None else parse_json(row["receipt"].encode())

    def claim(self,c):
        c=frozen(c)
        manifest=validate_claim(c,self.lane)
        seq,epoch,batch=c["sequence"],c["epoch"],c["batchId"]
        with self.tx() as db:
            s=self.state(db)
            require(self.terminal_match(db,c,manifest) is None,"terminal exists: query exact receipt")
            require(seq==s["consumed"]+1,"sequence not next")
            if s["pending_sequence"] is None:
                require(epoch>s["epoch"],"stale lane epoch")
                db.execute("UPDATE state SET pending_sequence=?,pending_batch=?,pending_manifest=?,epoch=? WHERE lane=?",
                           (seq,batch,manifest,epoch,self.lane))
            else:
                require(s["pending_sequence"]==seq and s["pending_batch"]==batch and s["pending_manifest"]==manifest and
                        epoch>=s["epoch"],"pending plan or fence conflict")
                if epoch>s["epoch"]:
                    db.execute("UPDATE state SET epoch=? WHERE lane=?",(epoch,self.lane))
            return {"manifestDigest":manifest,"epoch":epoch}

    def active(self,db,c,manifest):
        s=self.state(db)
        require(s["pending_sequence"]==c["sequence"]==s["consumed"]+1 and s["pending_batch"]==c["batchId"]
                and s["pending_manifest"]==manifest and s["epoch"]==c["epoch"],"inactive or stale claim")
        return s

    def apply(self,c,b):
        # Freeze independently from caller-owned structures before validating or using them.
        envelope=frozen({"claim":c,"batch":b})
        c,b=envelope["claim"],envelope["batch"]
        manifest=validate_claim(c,self.lane)
        require(type(b) is dict and set(b)=={"ordinal","events"} and type(b["ordinal"]) is int and
                0<=b["ordinal"]<len(c["manifest"]) and type(b["events"]) is list and
                1<=len(b["events"])<=MAX_BATCH_EVENTS,"invalid batch")
        raw=json_bytes(b)
        bd=digest(raw)
        require(len(raw)<=MAX_BATCH_BYTES and bd==c["manifest"][b["ordinal"]],"batch digest or byte cap")
        phases=[validate_event(e,self.lane,c["sequence"],c["batchId"]) for e in b["events"]]
        require(phases==sorted(phases),"invalid batch order")
        ordinal=b["ordinal"]
        with self.tx() as db:
            self.active(db,c,manifest)
            existing=db.execute("SELECT digest,payload FROM staged WHERE ordinal=?",(ordinal,)).fetchone()
            if existing:
                require(existing["digest"]==bd and existing["payload"]==raw.decode(),"batch retry differs")
                return {"ordinal":ordinal,"digest":bd}
            count,events,bytes_=db.execute("SELECT COUNT(*),COALESCE(SUM(event_count),0),COALESCE(SUM(nbytes),0) FROM staged").fetchone()
            require(ordinal==count and events+len(phases)<=MAX_TOTAL_EVENTS and bytes_+len(raw)<=MAX_TOTAL_BYTES,"batch order or aggregate cap")
            if ordinal:
                previous=db.execute("SELECT payload FROM staged WHERE ordinal=?",(ordinal-1,)).fetchone()
                require(previous is not None and phase(parse_json(previous[0].encode())["events"][-1])<=phases[0],"phase order across batches")
            try:
                db.executemany("INSERT INTO staged_key VALUES (?,?)",[(e["eventId"],json_bytes([e["kind"],e["key"]]).decode()) for e in b["events"]])
            except sqlite3.IntegrityError as exc: raise InvalidSource("duplicate event or logical key") from exc
            db.execute("INSERT INTO staged VALUES (?,?,?,?,?)",(ordinal,raw.decode(),bd,len(phases),len(raw)))
            return {"ordinal":ordinal,"digest":bd}

    def business_effect(self,db,e):
        key,kind=e["key"],e["kind"]
        is_item=kind=="RESOURCE"
        pk=key[2] if is_item else key[8]
        logical=json_bytes(key).decode()
        table,idfield=("item","sku") if is_item else ("relation","link_id")
        # table/field chosen from constants; values always parameterized.
        old=db.execute(f"SELECT * FROM {table} WHERE {idfield}=?",(pk,)).fetchone()
        if old is not None:
            stored=old["payload"].encode()
            payload=parse_json(stored)
            require(json_bytes(payload)==stored and digest(stored)==old["hash"] and make_key(kind,payload)==key,
                    "stored business value/hash/key drift")
            if not is_item: require(old["logical_key"]==logical,"relationship identity differs")
        require((None if old is None else old["hash"])==e["before"],"business previous version mismatch")
        if e["operation"]=="DELETE":
            require(old is not None,"DELETE missing row")
            db.execute(f"DELETE FROM {table} WHERE {idfield}=?",(pk,))
            return
        val=e["value"];payload=json_bytes(val).decode();hash_=e["after"]
        if old is None:
            require(e["operation"]=="CREATE","UPDATE missing row")
            if is_item: db.execute("INSERT INTO item VALUES (?,?,?)",(pk,payload,hash_))
            else: db.execute("INSERT INTO relation VALUES (?,?,?,?,?,?)",(pk,key[2],key[7],logical,payload,hash_))
        else:
            require(e["operation"]=="UPDATE","CREATE existing row")
            if is_item: db.execute("UPDATE item SET payload=?,hash=? WHERE sku=?",(payload,hash_,pk))
            else: db.execute("UPDATE relation SET payload=?,hash=? WHERE link_id=?",(payload,hash_,pk))

    def finalize(self,c,kind):
        c=frozen(c)
        require(kind in ("FINISHED","ABORTED"),"invalid terminal")
        manifest=validate_claim(c,self.lane)
        with self.tx() as db:
            s=self.state(db)
            prior=self.terminal_match(db,c,manifest)
            if prior is not None:
                require(prior["kind"]==kind and prior["epoch"]==c["epoch"],"terminal/fence conflict")
                return parse_json(prior["receipt"].encode())
            self.active(db,c,manifest)
            if kind=="FINISHED":
                staged=db.execute("SELECT * FROM staged ORDER BY ordinal").fetchall()
                require([row["digest"] for row in staged]==c["manifest"],"incomplete manifest")
                for row in staged:
                    raw=row["payload"].encode()
                    require(digest(raw)==row["digest"],"stored batch mismatch")
                    b=parse_json(raw)
                    require(b["ordinal"]==row["ordinal"],"stored ordinal mismatch")
                    for e in b["events"]:
                        validate_event(e,self.lane,c["sequence"],c["batchId"])
                        self.business_effect(db,e)
                require(db.execute("SELECT COUNT(*) FROM item").fetchone()[0]<=MAX_LIVE_ITEMS and
                        db.execute("SELECT COUNT(*) FROM relation").fetchone()[0]<=MAX_LIVE_LINKS,"live data cap")
                require(db.execute("PRAGMA foreign_key_check").fetchone() is None,"dangling relation")
            baseline=c["sequence"] if kind=="FINISHED" else s["baseline"]
            body={"lane":self.lane,"sequence":c["sequence"],"batchId":c["batchId"],"manifestDigest":manifest,
                  "epoch":c["epoch"],"kind":kind,"baseline":baseline}
            receipt={**body,"receiptId":digest(json_bytes(body))}
            db.execute("INSERT INTO terminal VALUES (?,?,?,?,?,?)",(c["sequence"],c["batchId"],manifest,c["epoch"],kind,json_bytes(receipt).decode()))
            db.execute("UPDATE state SET consumed=?,baseline=?,pending_sequence=NULL,pending_batch=NULL,pending_manifest=NULL WHERE lane=?",
                       (c["sequence"],baseline,self.lane))
            db.execute("DELETE FROM staged")
            db.execute("DELETE FROM staged_key")
            return receipt

    def finish(self,c): return self.finalize(c,"FINISHED")
    def abort(self,c): return self.finalize(c,"ABORTED")

    def inspect(self):
        """Local test observer only (not exposed over HTTP)."""
        with self.tx() as db:
            s=self.state(db)
            return {"consumed":s["consumed"],"baseline":s["baseline"],"epoch":s["epoch"],
                    "items":[parse_json(r[0].encode()) for r in db.execute("SELECT payload FROM item ORDER BY sku")],
                    "links":[parse_json(r[0].encode()) for r in db.execute("SELECT payload FROM relation ORDER BY link_id")]}


@contextmanager
def http_receiver(receiver,token):
    token_ok(token)
    class Handler(BaseHTTPRequestHandler):
        def log_message(self,*_): pass
        def setup(self):
            super().setup()
            self.connection.settimeout(5)
            sock=self.connection
            def expire():
                try: sock.shutdown(socket.SHUT_RDWR)
                except OSError: pass
            self._deadline=threading.Timer(5,expire)
            self._deadline.daemon=True
            self._deadline.start()
        def finish(self):
            try: super().finish()
            finally: self._deadline.cancel()
        def reply(self,status,body):
            raw=json_bytes(body)
            self.send_response(status)
            self.send_header("Content-Type","application/json")
            self.send_header("Content-Length",str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)
        def do_POST(self):
            self.close_connection=True
            auth=self.headers.get_all("Authorization") or []
            if len(auth)!=1 or not hmac.compare_digest(auth[0].encode("utf-8"),("Bearer "+token).encode("ascii")):
                self.reply(401,{"error":"authentication required"});return
            valid={"/reference/v1/claim","/reference/v1/apply","/reference/v1/finish","/reference/v1/abort","/reference/v1/terminal"}
            if self.path not in valid:
                self.reply(404,{"error":"unknown operation"});return
            try:
                lengths=self.headers.get_all("Content-Length") or []
                require(len(lengths)==1 and re.fullmatch(r"[0-9]+",lengths[0]) and 0<int(lengths[0])<=MAX_BODY
                        and self.headers.get("Transfer-Encoding") is None and self.headers.get_content_type()=="application/json","invalid body")
                raw=self.rfile.read(int(lengths[0]))
                require(len(raw)==int(lengths[0]),"short body")
                body=parse_json(raw)
                opname=self.path.rsplit("/",1)[-1]
                if opname=="apply":
                    require(type(body) is dict and set(body)=={"claim","batch"},"invalid apply envelope")
                    result=receiver.apply(body["claim"],body["batch"])
                else:
                    require(type(body) is dict and set(body)=={"claim"},"invalid claim envelope")
                    result={"claim":receiver.claim,"finish":receiver.finish,"abort":receiver.abort,"terminal":receiver.terminal}[opname](body["claim"])
            except (InvalidSource,sqlite3.IntegrityError):
                self.reply(409,{"error":"invalid or conflicting operation"});return
            except (OSError,sqlite3.Error,TypeError,KeyError):
                self.reply(503,{"error":"receiver unavailable: reconcile exact claim"});return
            self.reply(200,{"result":result})
    server=HTTPServer(("127.0.0.1",0),Handler)
    worker=threading.Thread(target=server.serve_forever,daemon=True)
    worker.start()
    try: yield server.server_port
    finally:
        server.shutdown();worker.join(6);server.server_close()


class HttpReceiverClient:
    def __init__(self,port,token):
        self.port=port;self.token=token_ok(token)
    def call(self,op,c,b=None):
        envelope={"claim":c}
        if b is not None: envelope["batch"]=b
        envelope=frozen(envelope)
        c=envelope["claim"]
        b=envelope.get("batch")
        require(type(c) is dict and type(c.get("lane")) is str,"invalid claim")
        manifest=validate_claim(c,c["lane"])
        raw=json_bytes(envelope)
        status,headers,reply=loopback_request(self.port,"POST","/reference/v1/"+op,self.token,raw,
                                              {"Content-Type":"application/json"},max_bytes=16384)
        require(status==200 and headers.get_content_type()=="application/json",
                "receiver request failed; reconcile exact claim")
        value=parse_json(reply)
        require(type(value) is dict and set(value)=={"result"},"invalid receiver response; reconcile exact claim")
        result=value["result"]
        if op=="claim":
            require(type(result) is dict and type(result.get("epoch")) is int and result=={"manifestDigest":manifest,"epoch":c["epoch"]},"invalid claim receipt; reconcile exact claim")
        elif op=="apply":
            require(type(b) is dict and type(result) is dict and type(result.get("ordinal")) is int and result=={"ordinal":b["ordinal"],"digest":digest(json_bytes(b))},
                    "invalid apply receipt; reconcile exact claim")
        elif result is None:
            require(op=="terminal","missing terminal receipt; reconcile exact claim")
        else:
            require(type(result) is dict and set(result)=={"lane","sequence","batchId","manifestDigest","epoch","kind","baseline","receiptId"},
                    "invalid terminal receipt shape; reconcile exact claim")
            require(result["lane"]==c["lane"] and type(result["sequence"]) is int and result["sequence"]==c["sequence"] and
                    result["batchId"]==c["batchId"] and result["manifestDigest"]==manifest and
                    type(result["epoch"]) is int and result["epoch"]>0 and
                    type(result["baseline"]) is int and 0<=result["baseline"]<=c["sequence"] and
                    result["kind"] in ("FINISHED","ABORTED"),"invalid terminal receipt identity; reconcile exact claim")
            require(result["baseline"]==c["sequence"] if result["kind"]=="FINISHED" else result["baseline"]<c["sequence"],
                    "invalid receipt baseline; reconcile exact claim")
            if op in ("finish","abort"):
                require(result["epoch"]==c["epoch"] and result["kind"]==("FINISHED" if op=="finish" else "ABORTED"),
                        "terminal epoch or kind conflict; reconcile exact claim")
            require(result["receiptId"]==digest(json_bytes({k:v for k,v in result.items() if k!="receiptId"})),
                    "invalid terminal receipt hash; reconcile exact claim")
        return result
    def claim(self,c):return self.call("claim",c)
    def apply(self,c,b):return self.call("apply",c,b)
    def terminal(self,c):return self.call("terminal",c)
    def finish(self,c):return self.call("finish",c)
    def abort(self,c):return self.call("abort",c)
