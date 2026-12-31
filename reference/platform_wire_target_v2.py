"""Independent local SQLite receiver for the Java PlatformWireV2 reference transport.

Ordinary synthetic business projections only; bound to one exact configured route.
Actual data and terminal receipt commit atomically. Not a production service,
second database engine, Spring EDA integration, or migration implementation.
"""
from __future__ import annotations

import collections
import hashlib
import hmac
import http.client
import os
import re
import socket
import sqlite3
import struct
import threading
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

from platform_source import InvalidSource, json_bytes, parse_json, require, token_ok

MAX_BODY=1536*1024
MAX_PAYLOAD=256*1024
MAX_BATCH_PAYLOAD=1024*1024
MAX_TOTAL_PAYLOAD=8*1024*1024
MAX_STAGED_BYTES=16*1024*1024
MAX_EVENTS=2000
MAX_BATCH_EVENTS=100
MAX_BATCHES=64
MAX_LIVE_KEYS=10000
MAX_LIVE_PAYLOAD=32*1024*1024
MAX_SEQUENCES=1000
REQUEST="eda-platform-ref-request-v2"
RESPONSE="eda-platform-ref-response-v2"
DIGEST=re.compile(r"[a-f0-9]{64}\Z")


def sha(value):return hashlib.sha256(value).hexdigest()


def frame(value):
    if value is None:return struct.pack(">i",-1)
    b=value.encode("utf-8","strict")
    return struct.pack(">i",len(b))+b


def hashed(*parts):return sha(b"".join(frame(v) for v in parts))


def checked_digest(s,nullable=False):
    require(nullable and s is None or isinstance(s,str) and DIGEST.fullmatch(s),"invalid wire digest")
    return s


def identity(value,limit):
    def control(c):return ord(c)<=0x1f or 0x7f<=ord(c)<=0x9f
    def edge(c):
        n=ord(c);return n in (0x20,0xa0,0x1680,0x2028,0x2029,0x202f,0x205f,0x3000) or 0x2000<=n<=0x200a
    require(isinstance(value,str) and value and len(value.encode("utf-8","strict"))<=limit and
            not any(control(c) for c in value) and not edge(value[0]) and not edge(value[-1]),"invalid wire identity")
    return value


class Reader:
    def __init__(self,raw):
        require(type(raw) is bytes and len(raw)<=MAX_BODY,"encoded frame cap")
        self.raw=raw;self.pos=0
    def integer(self):
        require(self.pos+4<=len(self.raw),"truncated frame length")
        n=struct.unpack_from(">i",self.raw,self.pos)[0];self.pos+=4;return n
    def data(self,nullable=False,limit=MAX_BODY):
        n=self.integer()
        if n==-1 and nullable:return None
        require(n>=0 and n<=limit and self.pos+n<=len(self.raw),"invalid frame length")
        val=self.raw[self.pos:self.pos+n];self.pos+=n;return val
    def text(self,nullable=False,limit=MAX_PAYLOAD):
        raw=self.data(nullable,limit)
        if raw is None:return None
        try:return raw.decode("utf-8","strict")
        except UnicodeError as e:raise InvalidSource("invalid frame UTF-8") from e
    def number(self,limit=2**63-1):
        s=self.text(limit=19)
        require(re.fullmatch(r"0|[1-9][0-9]{0,18}",s),"invalid frame number")
        n=int(s);require(n<=limit,"frame number cap");return n
    def end(self):require(self.pos==len(self.raw),"trailing frame bytes")


def projection_payload(raw):
    require(type(raw) is bytes and len(raw)<=MAX_PAYLOAD,"projection payload cap")
    reader=Reader(raw)
    require(reader.text()=="eda-platform-projection-scalar-v2","unknown scalar projection")
    count=reader.integer();require(0<=count<=256,"projection field count")
    prior=None
    normalized=bytearray(frame("eda-platform-projection-scalar-v2")+struct.pack(">i",count))
    for _ in range(count):
        key=identity(reader.text(limit=128),128);key_raw=key.encode()
        require(prior is None or prior<key_raw,"noncanonical projection keys")
        prior=key_raw;kind=reader.text(limit=16);value=reader.text(True)
        if kind=="NULL":require(value is None,"invalid NULL")
        elif kind=="BOOLEAN":require(value in ("true","false"),"invalid boolean")
        elif kind=="STRING":require(value is not None,"missing string")
        elif kind in ("INTEGER","DECIMAL"):
            grammar=r"-?(0|[1-9][0-9]*)" if kind=="INTEGER" else r"-?(0|[1-9][0-9]*)(\.[0-9]*[1-9])?"
            require(value is not None and len(value)<=10003 and re.fullmatch(grammar,value)
                    and value!="-0" and sum("0"<=x<="9" for x in value)<=10000,"noncanonical or oversized number")
        else:raise InvalidSource("unnegotiated scalar")
        normalized.extend(frame(key)+frame(kind)+frame(value))
    reader.end()
    require(bytes(normalized)==raw,"noncanonical payload bytes")
    return sha(raw)


def key_identity(key):
    require(type(key) is list and len(key)==10,"invalid typed key")
    kind,container,typ,rid,direction,relation_type,target_container,target_type,target_id,relation_id=key
    require(kind in ("RESOURCE","RELATION"),"invalid key subject")
    identity(container,256);identity(typ,128);identity(rid,256)
    if kind=="RESOURCE":require(all(x is None for x in key[4:]),"resource has relation fields")
    else:
        require(direction in ("IN","OUT"),"invalid relation direction")
        identity(relation_type,128);identity(target_container,256);identity(target_type,128);identity(target_id,256);identity(relation_id,256)
    return hashed("eda-platform-business-key-v2",*key)


def resource_key(container,typ,rid):
    return ["RESOURCE",container,typ,rid,None,None,None,None,None,None]


def decode_claim(r,route):
    fields=[r.text(limit=n) for n in (128,512,16,128,128,128,128,128,128,128,64)]
    for value,limit in zip(fields,(128,512,16,128,128,128,128,128,128,128,64)):identity(value,limit)
    source,scope,mode,target,physical,partition,source_version,target_version,mapping,revision,snapshot=fields
    checked_digest(snapshot)
    require([source,scope,mode,target,physical,partition]==route and mode in ("API","BATCH","DROP","CUSTOM"),"unconfigured physical route")
    prior_success=r.number(MAX_SEQUENCES)
    prior_projection=checked_digest(r.text(True,limit=64),True)
    next_projection=checked_digest(r.text(limit=64))
    require((prior_success==0)==(prior_projection is None),"prior projection/sequence mismatch")
    sequence=r.number(MAX_SEQUENCES);batch_id=identity(r.text(limit=128),128)
    epoch=r.number();count=r.number(MAX_BATCHES)
    require(sequence>0 and prior_success<sequence and epoch>0,"sequence/epoch mismatch")
    ordered=[checked_digest(r.text(limit=64)) for _ in range(count)]
    lane,plan,manifest=[checked_digest(r.text(limit=64)) for _ in range(3)]
    require(lane==hashed("eda-platform-lane-v2",*route),"lane digest mismatch")
    require(plan==hashed("eda-platform-plan-v2",lane,source_version,target_version,mapping,revision,snapshot,str(prior_success),prior_projection,next_projection),"plan digest mismatch")
    require(manifest==hashed("eda-platform-manifest-v2",plan,str(sequence),batch_id,str(count),*ordered),"manifest digest mismatch")
    if count==0:
        expected=prior_projection if prior_success else hashed("eda-platform-projection-state-v2","0")
        require(next_projection==expected,"empty manifest projection mismatch")
    return dict(lane=lane,plan=plan,manifest=manifest,sequence=sequence,batch_id=batch_id,epoch=epoch,
                prior_success=prior_success,prior_projection=prior_projection,next_projection=next_projection,ordered=ordered,
                route=route,source_version=source_version,target_version=target_version,mapping=mapping,revision=revision,snapshot=snapshot)


def phase(e):
    if e["key"][0]=="RESOURCE":return 3 if e["op"]=="DELETE" else 0
    return 1 if e["op"]=="DELETE" else 2


def decode_batch(r,c):
    ordinal=r.number(MAX_BATCHES)
    count=r.number(MAX_BATCH_EVENTS)
    require(ordinal<len(c["ordered"]) and count>0,"batch ordinal/event cap")
    events=[];used=0
    for _ in range(count):
        key=[r.text(i>=4,limit=256) for i in range(10)]
        kid=key_identity(key)
        op=r.text(limit=6);before=checked_digest(r.text(True,limit=64),True);payload=r.data(True,MAX_PAYLOAD)
        require(op in ("CREATE","UPDATE","DELETE"),"invalid operation")
        after=projection_payload(payload) if payload is not None else None
        require((op=="CREATE" and before is None and after is not None) or
                (op=="UPDATE" and before is not None and after is not None and before!=after) or
                (op=="DELETE" and before is not None and after is None),"invalid event payload combination")
        if payload is not None: used+=len(payload)
        require(used<=MAX_BATCH_PAYLOAD,"batch payload cap")
        eid=checked_digest(r.text(limit=64));ed=checked_digest(r.text(limit=64))
        require(eid==hashed("eda-platform-event-id-v2",c["plan"],str(c["sequence"]),c["batch_id"],kid,op,before,after)
                and ed==hashed("eda-platform-event-v2",eid,kid,op,before,after),"event identity/digest mismatch")
        events.append(dict(key=key,kid=kid,op=op,before=before,after=after,payload=payload,eid=eid,digest=ed))
    bd=checked_digest(r.text(limit=64))
    require(bd==c["ordered"][ordinal] and bd==hashed("eda-platform-batch-v2",str(ordinal),str(count),*(e["digest"] for e in events)),
            "batch digest mismatch")
    require([phase(e) for e in events]==sorted(phase(e) for e in events) and len({e["kid"] for e in events})==len(events),
            "event identity/phase conflict")
    return ordinal,events,bd,used


def immutable_claim(c):
    return json_bytes({k:v for k,v in c.items() if k!="epoch"}).decode("utf-8")


SCHEMA="""
CREATE TABLE state(lane TEXT PRIMARY KEY,consumed INTEGER NOT NULL,successful INTEGER NOT NULL,projection TEXT,
 epoch INTEGER NOT NULL,pending TEXT);
CREATE TABLE terminal(sequence INTEGER PRIMARY KEY,immutable_claim TEXT NOT NULL,receipt TEXT NOT NULL);
CREATE TABLE staged(ordinal INTEGER PRIMARY KEY,body BLOB NOT NULL,digest TEXT NOT NULL,event_count INTEGER NOT NULL,payload_bytes INTEGER NOT NULL,
 phase_end INTEGER NOT NULL);
CREATE TABLE staged_key(logical_key_digest TEXT PRIMARY KEY,event_id TEXT UNIQUE NOT NULL);
CREATE TABLE resource(kid TEXT PRIMARY KEY,key_wire TEXT NOT NULL,payload BLOB NOT NULL,payload_digest TEXT NOT NULL);
CREATE TABLE relation(kid TEXT PRIMARY KEY,key_wire TEXT NOT NULL,payload BLOB NOT NULL,payload_digest TEXT NOT NULL,
 owner_kid TEXT NOT NULL REFERENCES resource(kid) DEFERRABLE INITIALLY DEFERRED,
 target_kid TEXT NOT NULL REFERENCES resource(kid) DEFERRABLE INITIALLY DEFERRED,
 link_id TEXT UNIQUE NOT NULL);
"""


class WireTarget:
    def __init__(self,path,route,create=False):
        require(type(route) is list and len(route)==6,"invalid target route")
        self.route=tuple(route)
        self.lane=hashed("eda-platform-lane-v2",*route)
        candidate=Path(path);require(not candidate.is_symlink(),"target DB symlink refused")
        self.path=candidate.resolve()
        if create:
            try:
                fd=os.open(self.path,os.O_CREAT|os.O_EXCL|os.O_WRONLY|os.O_NOFOLLOW,0o600);os.close(fd)
            except FileExistsError as exc:raise InvalidSource("target already exists") from exc
            with self.tx() as db:
                for statement in SCHEMA.split(";"):
                    if statement.strip():db.execute(statement)
                db.execute("INSERT INTO state VALUES (?,0,0,NULL,0,NULL)",(self.lane,))
        with self.tx() as db:self.state(db)

    @contextmanager
    def tx(self):
        db=sqlite3.connect(self.path.as_uri()+"?mode=rw",uri=True,timeout=3,isolation_level=None)
        db.row_factory=sqlite3.Row
        try:
            db.execute("PRAGMA foreign_keys=ON");db.execute("PRAGMA busy_timeout=3000")
            db.execute("BEGIN IMMEDIATE");yield db;db.commit()
        except BaseException:
            db.rollback();raise
        finally:db.close()

    def state(self,db):
        rows=db.execute("SELECT * FROM state LIMIT 2").fetchall()
        require(len(rows)==1 and rows[0]["lane"]==self.lane,"target lane mismatch")
        return rows[0]

    def actual_projection(self,db,include_rows=False):
        entries={};size=0
        for table,kind in (("resource","RESOURCE"),("relation","RELATION")):
            for row in db.execute(f"SELECT * FROM {table} ORDER BY kid LIMIT ?",(MAX_LIVE_KEYS+1,)):
                require(len(entries)<MAX_LIVE_KEYS and row["kid"] not in entries,"live key cap or duplicate")
                key=parse_json(row["key_wire"].encode())
                require(key[0]==kind and key_identity(key)==row["kid"] and json_bytes(key).decode()==row["key_wire"],"target key drift")
                require(projection_payload(row["payload"])==row["payload_digest"],"target payload drift")
                size+=len(row["payload"]);require(size<=MAX_LIVE_PAYLOAD,"live payload cap")
                if kind=="RELATION":
                    require(row["owner_kid"]==key_identity(resource_key(*key[1:4])) and
                            row["target_kid"]==key_identity(resource_key(*key[6:9])) and row["link_id"]==key[9],"target relation identity drift")
                entries[row["kid"]]=(row["payload_digest"],key)
        for _,key in entries.values():
            if key[0]=="RELATION":
                require(key_identity(resource_key(*key[1:4])) in entries and key_identity(resource_key(*key[6:9])) in entries,"dangling relation")
        require(db.execute("PRAGMA foreign_key_check").fetchone() is None,"foreign key violation")
        fields=["eda-platform-projection-state-v2",str(len(entries))]
        for kid,(pd,_) in sorted(entries.items()):fields.extend((kid,pd))
        result=hashed(*fields)
        return (result,{k:v[0] for k,v in entries.items()}) if include_rows else result

    def baseline(self,db,c,s):
        require(s["successful"]==c["prior_success"] and s["projection"]==c["prior_projection"],"prior target baseline mismatch")
        expected=c["prior_projection"] if c["prior_success"] else hashed("eda-platform-projection-state-v2","0")
        require(self.actual_projection(db)==expected,"actual business projection differs from committed baseline")

    def terminal_row(self,db,c):
        row=db.execute("SELECT * FROM terminal WHERE sequence=?",(c["sequence"],)).fetchone()
        if row:
            require(row["immutable_claim"]==immutable_claim(c),"terminal claim identity mismatch")
        return row

    def active(self,db,c):
        s=self.state(db)
        require(s["pending"]==immutable_claim(c) and s["epoch"]==c["epoch"] and s["consumed"]+1==c["sequence"],"inactive or stale receiver claim")
        return s

    def claim(self,c):
        with self.tx() as db:
            s=self.state(db)
            require(self.terminal_row(db,c) is None and c["sequence"]==s["consumed"]+1,"terminal exists or sequence not next")
            self.baseline(db,c,s)
            if s["pending"] is None:require(c["epoch"]>s["epoch"],"stale lane epoch")
            else:require(s["pending"]==immutable_claim(c) and c["epoch"]>=s["epoch"],"pending plan/fence mismatch")
            db.execute("UPDATE state SET pending=?,epoch=? WHERE lane=?",(immutable_claim(c),c["epoch"],self.lane))
            return ("CLAIM",c["manifest"],str(c["epoch"]))

    def apply(self,c,raw):
        r=Reader(raw);ordinal,events,bd,used=decode_batch(r,c);r.end()
        with self.tx() as db:
            self.active(db,c)
            prior=db.execute("SELECT body,digest FROM staged WHERE ordinal=?",(ordinal,)).fetchone()
            if prior:
                require(prior["body"]==raw and prior["digest"]==bd,"conflicting batch receipt")
                return ("BATCH",str(ordinal),bd)
            count,total,payload,encoded=db.execute("SELECT COUNT(*),COALESCE(SUM(event_count),0),COALESCE(SUM(payload_bytes),0),COALESCE(SUM(length(body)),0) FROM staged").fetchone()
            require(count==ordinal and total+len(events)<=MAX_EVENTS and payload+used<=MAX_TOTAL_PAYLOAD and encoded+len(raw)<=MAX_STAGED_BYTES,"staging cap or gap")
            if ordinal:
                prior_phase=db.execute("SELECT phase_end FROM staged WHERE ordinal=?",(ordinal-1,)).fetchone()
                require(prior_phase is not None and prior_phase[0]<=phase(events[0]),"phase regression")
            try:db.executemany("INSERT INTO staged_key VALUES (?,?)",[(e["kid"],e["eid"]) for e in events])
            except sqlite3.IntegrityError as exc:raise InvalidSource("duplicate staged key/event") from exc
            db.execute("INSERT INTO staged VALUES (?,?,?,?,?,?)",(ordinal,raw,bd,len(events),used,phase(events[-1])))
            return ("BATCH",str(ordinal),bd)

    def effect(self,db,e):
        key=e["key"];item=key[0]=="RESOURCE";table="resource" if item else "relation"
        row=db.execute(f"SELECT * FROM {table} WHERE kid=?",(e["kid"],)).fetchone()
        if row:
            require(row["key_wire"]==json_bytes(key).decode() and row["payload_digest"]==projection_payload(row["payload"]),"business key/payload drift")
        require((row["payload_digest"] if row else None)==e["before"],"business prior payload mismatch")
        if e["op"]=="DELETE":
            require(row is not None,"cannot delete absent key")
            db.execute(f"DELETE FROM {table} WHERE kid=?",(e["kid"],));return
        if row:
            require(e["op"]=="UPDATE","CREATE existing")
            db.execute(f"UPDATE {table} SET payload=?,payload_digest=? WHERE kid=?",(e["payload"],e["after"],e["kid"]))
        else:
            require(e["op"]=="CREATE","UPDATE absent")
            common=(e["kid"],json_bytes(key).decode(),e["payload"],e["after"])
            if item:db.execute("INSERT INTO resource VALUES (?,?,?,?)",common)
            else:db.execute("INSERT INTO relation VALUES (?,?,?,?,?,?,?)",common+(key_identity(resource_key(*key[1:4])),key_identity(resource_key(*key[6:9])),key[9]))

    def finalize(self,c,kind):
        with self.tx() as db:
            s=self.state(db);prior=self.terminal_row(db,c)
            if prior:
                receipt=parse_json(prior["receipt"].encode())
                require(receipt[6]==kind and receipt[4]==str(c["epoch"]),"terminal kind or epoch conflict")
                return tuple(receipt)
            self.active(db,c)
            self.baseline(db,c,s)
            if kind=="FINISHED":
                seen_keys=set();seen_events=set();last_phase=-1;count=0;used=0;encoded=0;ordinal=0
                for row in db.execute("SELECT * FROM staged ORDER BY ordinal LIMIT ?",(MAX_BATCHES+1,)):
                    encoded+=len(row["body"]);require(encoded<=MAX_STAGED_BYTES,"staged encoded byte cap")
                    reader=Reader(row["body"])
                    o,events,bd,used_batch=decode_batch(reader,c);reader.end()
                    require(o==ordinal==row["ordinal"] and bd==row["digest"] and len(events)==row["event_count"]
                            and used_batch==row["payload_bytes"],"staged batch drift")
                    ordinal+=1;count+=len(events);used+=used_batch
                    require(count<=MAX_EVENTS and used<=MAX_TOTAL_PAYLOAD,"staged aggregate cap")
                    for e in events:
                        require(e["kid"] not in seen_keys and e["eid"] not in seen_events and phase(e)>=last_phase,
                                "global staged key or phase drift")
                        seen_keys.add(e["kid"]);seen_events.add(e["eid"]);last_phase=phase(e)
                        self.effect(db,e)
                    require(last_phase==row["phase_end"],"staged phase metadata drift")
                require(ordinal==len(c["ordered"]),"missing staged manifest")
                require(self.actual_projection(db)==c["next_projection"],"frozen next target projection mismatch")
            success=c["sequence"] if kind=="FINISHED" else s["successful"]
            projection=c["next_projection"] if kind=="FINISHED" else s["projection"]
            evidence=(c["lane"],c["plan"],str(c["sequence"]),c["batch_id"],str(c["epoch"]),c["manifest"],kind,str(success),projection)
            receipt=evidence+(hashed("eda-platform-terminal-v2",*evidence),)
            db.execute("INSERT INTO terminal VALUES (?,?,?)",(c["sequence"],immutable_claim(c),json_bytes(receipt).decode()))
            db.execute("UPDATE state SET consumed=?,successful=?,projection=?,pending=NULL WHERE lane=?",(c["sequence"],success,projection,self.lane))
            db.execute("DELETE FROM staged");db.execute("DELETE FROM staged_key")
            return receipt

    def terminal(self,c):
        with self.tx() as db:
            self.state(db);row=self.terminal_row(db,c)
            return None if row is None else tuple(parse_json(row["receipt"].encode()))

    def execute_frame(self,operation,raw):
        r=Reader(raw)
        require(r.text()==REQUEST and r.text()==operation,"operation/frame mismatch")
        c=decode_claim(r,list(self.route))
        if operation=="apply":
            batch=r.raw[r.pos:]
            # Decode full batch before state mutation; trailing bytes rejected inside apply.
            reply=self.apply(c,batch)
        else:
            r.end()
            if operation=="claim":reply=self.claim(c)
            elif operation=="terminal":
                receipt=self.terminal(c);reply=("ABSENT",) if receipt is None else ("TERMINAL",*receipt)
            elif operation in ("finish","abort"):
                receipt=self.finalize(c,"FINISHED" if operation=="finish" else "ABORTED");reply=("TERMINAL",*receipt)
            else:raise InvalidSource("unsupported operation")
        return b"".join(frame(v) for v in (RESPONSE,operation,*reply))

    def inspect(self):
        with self.tx() as db:
            s=self.state(db);projection,rows=self.actual_projection(db,True)
            return dict(consumed=s["consumed"],successful=s["successful"],epoch=s["epoch"],committed=s["projection"],
                        projection=projection,rows=rows,terminal_count=db.execute("SELECT COUNT(*) FROM terminal").fetchone()[0])


@contextmanager
def wire_http(target,token,drop_first_finish=False):
    token_ok(token)
    drop=[drop_first_finish]
    class BoundedHeaders:
        def __init__(self,origin,remaining):self.origin=origin;self.remaining=remaining
        def readline(self,size=-1):
            cap=min(size if size>=0 else 4097,4097,self.remaining+1)
            line=self.origin.readline(cap)
            if len(line)>4096 or len(line)>self.remaining:raise http.client.LineTooLong("reference HTTP headers")
            self.remaining-=len(line)
            # Reject tolerant email-parser behaviors before parse_headers sees raw lines.
            if line!=b"\r\n" and not re.fullmatch(rb"[!#$%&'*+.^_`|~0-9A-Za-z-]+:[ -~]*\r\n",line):
                raise http.client.HTTPException("malformed strict reference header")
            return line
    class Handler(BaseHTTPRequestHandler):
        def log_message(self,*_):pass
        def parse_request(self):
            if not re.fullmatch(rb"POST /reference/v2/(claim|apply|finish|abort|terminal) HTTP/1\.0\r\n",self.raw_requestline):
                self.close_connection=True
                return False
            original=self.rfile
            self.rfile=BoundedHeaders(original,16384-len(self.raw_requestline))
            try:return super().parse_request()
            finally:self.rfile=original
        def setup(self):
            super().setup();self.connection.settimeout(5)
            sock=self.connection
            def expire():
                try:sock.shutdown(socket.SHUT_RDWR)
                except OSError:pass
            self.deadline=threading.Timer(6,expire);self.deadline.daemon=True;self.deadline.start()
        def finish(self):
            try:super().finish()
            finally:self.deadline.cancel()
        def reply(self,status,raw=b""):
            self.send_response(status);self.send_header("Content-Type","application/octet-stream")
            self.send_header("Content-Length",str(len(raw)));self.end_headers();self.wfile.write(raw)
        def do_POST(self):
            self.close_connection=True
            auth=self.headers.get_all("Authorization") or []
            if len(auth)!=1 or not hmac.compare_digest(auth[0].encode("utf-8"),("Bearer "+token).encode()):
                self.reply(401);return
            operation=self.path.rsplit("/",1)[-1]
            if operation not in ("claim","apply","finish","abort","terminal") or self.path!="/reference/v2/"+operation:
                self.reply(404);return
            try:
                lengths=self.headers.get_all("Content-Length") or []
                types=self.headers.get_all("Content-Type") or []
                require(self.request_version=="HTTP/1.0" and self.headers.get("Expect") is None and not self.headers.defects and
                        all("\r" not in value and "\n" not in value for _,value in self.headers.items()),"unsupported HTTP framing")
                require(len(lengths)==1 and re.fullmatch(r"[1-9][0-9]{0,6}",lengths[0]) and int(lengths[0])<=MAX_BODY and
                        types==["application/octet-stream"] and self.headers.get("Transfer-Encoding") is None and
                        self.headers.get("Content-Encoding") is None,"invalid request framing")
                raw=self.rfile.read(int(lengths[0]));require(len(raw)==int(lengths[0]),"truncated request")
                require(self.rfile.read(1)==b"","trailing HTTP request bytes")
                reply=target.execute_frame(operation,raw)
            except (InvalidSource,sqlite3.IntegrityError):self.reply(409);return
            except (OSError,sqlite3.Error,TypeError,KeyError,ValueError):self.reply(503);return
            if operation=="finish" and drop[0]:
                drop[0]=False
                # Controlled test fault after SQLite commit: no response is sent.
                try:self.connection.shutdown(socket.SHUT_RDWR)
                except OSError:pass
                return
            self.reply(200,reply)
    server=HTTPServer(("127.0.0.1",0),Handler)
    worker=threading.Thread(target=server.serve_forever,daemon=True);worker.start()
    try:yield server.server_port
    finally:
        server.shutdown();worker.join(7);server.server_close()
