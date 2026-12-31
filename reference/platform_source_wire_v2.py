"""Convert controlled CSV / actual read-only SQLite snapshots to Java v2 reference projection frames."""
from __future__ import annotations
from contextlib import contextmanager
import hmac
import http.client
import json
import os
from pathlib import Path
import re
import socket
import struct
import tempfile
import threading
from http.server import BaseHTTPRequestHandler, HTTPServer

from platform_source import (InvalidSource,observation,parse_json,read_csv_export,require,
                             sqlite_document,token_ok,validate_observation)
from platform_wire_target_v2 import frame,hashed,key_identity,resource_key,projection_payload,sha
from verify_wire_goldens import scalar_payload

MAX_PROJECTION=40*1024*1024
MAX_SOURCE=MAX_PROJECTION+16384


def payload_and_key(obs):
    """Exact Java PlatformStoredCodec reference projection, only ordinary inventory fields."""
    obs=validate_observation(obs)
    rows={}
    for item in obs.resources:
        key=resource_key(item["containerKey"],item["resourceType"],item["externalId"])
        payload=scalar_payload({"name":("STRING",item["title"]),"description":("STRING",item["content"]),
            "quantity":("INTEGER",item["attributes"]["quantity"]),"nullable":("NULL",None),"active":("BOOLEAN",True)})
        kid=key_identity(key)
        require(kid not in rows,"source resource duplicate")
        rows[kid]=(key,payload)
        for link in item["relations"]:
            rel=["RELATION",item["containerKey"],item["resourceType"],item["externalId"],link["direction"],link["relationType"],
                 link["targetContainerKey"],link["targetResourceType"],link["targetExternalId"],link["relationId"]]
            rp=scalar_payload({"note":("STRING",link["attributes"]["note"])})
            kid=key_identity(rel)
            require(kid not in rows,"source link duplicate")
            rows[kid]=(rel,rp)
    require(len(rows)<=10000,"source projection key cap")
    wire=bytearray(frame("eda-v2-stored-projection")+struct.pack(">i",len(rows)))
    digest_fields=["eda-platform-projection-state-v2",str(len(rows))]
    payload_bytes=0
    for kid,(key,payload) in sorted(rows.items()):
        pd=projection_payload(payload);payload_bytes+=len(payload)
        require(payload_bytes<=32*1024*1024,"source projection payload cap")
        wire.extend(b"".join(frame(x) for x in key)+struct.pack(">i",len(payload))+payload)
        require(len(wire)<=MAX_PROJECTION,"source projection frame cap")
        digest_fields.extend((kid,pd))
    digest=hashed(*digest_fields)
    wire.extend(frame(digest));require(len(wire)<=MAX_PROJECTION,"source projection frame cap")
    return bytes(wire),digest


def observation_frame(obs,source_id,version,ordinal):
    require(1<=ordinal<=2**63-1,"source ordinal")
    projection,digest=payload_and_key(obs)
    body=b"".join(frame(v) for v in ("eda-reference-source-body-v2",source_id,obs.scope,version))
    body+=struct.pack(">q",ordinal)+frame(obs.revision)+struct.pack(">i",len(projection))+projection+frame(digest)
    raw=frame("eda-reference-source-frame-v2")+struct.pack(">i",len(body))+body+frame(sha(body))
    require(len(raw)<=MAX_SOURCE,"reference source frame cap")
    return raw


def publish_file(root,name,obs,source_id,version,ordinal):
    root=Path(root)
    require(re.fullmatch(r"[A-Za-z0-9_-]{1,80}\.bin",name),"source frame filename")
    final=root/name
    require(not final.exists(),"immutable source frame already exists")
    fd,temp=tempfile.mkstemp(prefix=".source-",dir=root)
    try:
        with os.fdopen(fd,"wb") as out:
            out.write(observation_frame(obs,source_id,version,ordinal));out.flush();os.fsync(out.fileno())
        # Controlled private directory and unique stage file names, no replacement of existing export.
        os.link(temp,final,follow_symlinks=False)
        d=os.open(root,os.O_RDONLY|os.O_DIRECTORY|os.O_NOFOLLOW)
        try:os.fsync(d)
        finally:os.close(d)
    finally:os.unlink(temp)
    return final


@contextmanager
def sqlite_wire_source(db,scope,source_id,version,ordinal,revision,token):
    token_ok(token)
    class Headers:
        def __init__(self,origin,remaining):self.origin=origin;self.remaining=remaining
        def readline(self,size=-1):
            cap=min(size if size>=0 else 4097,4097,self.remaining+1)
            line=self.origin.readline(cap)
            if len(line)>4096 or len(line)>self.remaining:raise http.client.LineTooLong("reference source headers")
            self.remaining-=len(line)
            if line!=b"\r\n" and not re.fullmatch(rb"[!#$%&'*+.^_|~0-9A-Za-z-]+:[ -~]*\r\n",line):
                raise http.client.HTTPException("malformed strict reference source header")
            return line
    class Handler(BaseHTTPRequestHandler):
        def log_message(self,*_):pass
        def setup(self):
            super().setup();self.connection.settimeout(5);sock=self.connection
            def expire():
                try:sock.shutdown(socket.SHUT_RDWR)
                except OSError:pass
            self.timer=threading.Timer(6,expire);self.timer.daemon=True;self.timer.start()
        def finish(self):
            try:super().finish()
            finally:self.timer.cancel()
        def parse_request(self):
            if self.raw_requestline!=b"GET /reference/v2/source HTTP/1.0\r\n":
                self.close_connection=True;return False
            origin=self.rfile;self.rfile=Headers(origin,16384-len(self.raw_requestline))
            try:return super().parse_request()
            finally:self.rfile=origin
        def reply(self,status,raw=b""):
            self.send_response(status);self.send_header("Content-Type","application/octet-stream")
            self.send_header("Content-Length",str(len(raw)));self.end_headers();self.wfile.write(raw)
        def do_GET(self):
            self.close_connection=True
            auth=self.headers.get_all("Authorization") or []
            if len(auth)!=1 or not hmac.compare_digest(auth[0].encode("utf-8"),("Bearer "+token).encode("ascii")):
                self.reply(401);return
            try:
                require(not self.headers.defects and self.headers.get_all("Content-Length")==["0"]
                        and self.headers.get("Transfer-Encoding") is None and self.headers.get("Content-Encoding") is None
                        and self.headers.get("Expect") is None,"invalid reference source HTTP framing")
                require(self.rfile.read(1)==b"","trailing source request body")
                doc=parse_json(sqlite_document(db,scope))
                require(doc["revision"]==revision,"source revision changed")
                obs=observation(scope,revision,"HTTP",doc["items"],doc["links"])
                response=observation_frame(obs,source_id,version,ordinal)
            except (InvalidSource,OSError,KeyError,TypeError,ValueError):self.reply(503);return
            self.reply(200,response)
    server=HTTPServer(("127.0.0.1",0),Handler)
    worker=threading.Thread(target=server.serve_forever,daemon=True);worker.start()
    try:yield server.server_port
    finally:
        server.shutdown();worker.join(7);server.server_close()
