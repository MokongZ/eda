"""Bounded, vendor-free reference sources for an isolated EDA V5 fixture exercise.

This module NEVER claims production source authority or source-native increments.
CSV manifests are controlled exports. HTTP uses an isolated SQLite database and
one consistent read transaction. Both produce EDA legacy v1 full observations.
"""
from __future__ import annotations

import csv
import hashlib
import hmac
import http.client
import io
import json
import os
import re
import secrets
import sqlite3
import socket
import time
import stat
import tempfile
import threading
import zipfile
from contextlib import contextmanager
from dataclasses import dataclass
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

MAX_BYTES = 4 * 1024 * 1024
MAX_ROWS = 10000
MAX_LINKS = 20000
MAX_LINKS_PER_ITEM = 200
MAX_TEXT = 2048
ID = re.compile(r"[A-Za-z0-9][A-Za-z0-9_-]{0,63}\Z")
SCOPE = re.compile(r"REF-(CSV|HTTP)-[a-f0-9]{16}\Z")
ITEM_FIELDS = ("sku", "name", "description", "quantity")
LINK_FIELDS = ("link_id", "owner_sku", "target_sku", "kind", "note")
CSV_FILES = ("items.csv", "links.csv")


class InvalidSource(ValueError):
    pass


def require(ok, message):
    if not ok:
        raise InvalidSource(message)


def digest(raw: bytes) -> str:
    return hashlib.sha256(raw).hexdigest()


def json_bytes(value):
    try:
        return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"), allow_nan=False).encode("utf-8")
    except (UnicodeError, ValueError, TypeError) as exc:
        raise InvalidSource("invalid JSON value") from exc


def parse_json(raw):
    require(isinstance(raw, bytes) and len(raw) <= MAX_BYTES, "JSON size limit")
    def unique(pairs):
        result = {}
        for key, val in pairs:
            require(key not in result, "duplicate JSON key")
            result[key] = val
        return result
    try:
        return json.loads(raw.decode("utf-8", errors="strict"), object_pairs_hook=unique,
                          parse_constant=lambda _: (_ for _ in ()).throw(InvalidSource("invalid JSON constant")))
    except (UnicodeError, ValueError, RecursionError) as exc:
        raise InvalidSource("malformed JSON") from exc


def identifier(value):
    require(isinstance(value, str) and ID.fullmatch(value), "invalid identifier")
    return value


def checked_scope(scope, kind):
    require(isinstance(scope, str) and SCOPE.fullmatch(scope) and scope.startswith(f"REF-{kind}-"), "unexpected reference scope")
    return scope


def field(value):
    require(isinstance(value, str) and len(value) <= MAX_TEXT and all(not (ord(c) < 32 or 0xD800 <= ord(c) <= 0xDFFF) for c in value), "invalid text")
    return value


def token_ok(token):
    require(isinstance(token,str) and re.fullmatch(r"[A-Za-z0-9_-]{16,512}",token), "invalid reference bearer token")
    return token


@dataclass(frozen=True)
class Observation:
    scope: str
    revision: str
    _raw: bytes

    @property
    def resources(self):
        # New objects every read; no mutable reference retained by the observation.
        return tuple(parse_json(self._raw))


def observation(scope, revision, kind, items, links):
    checked_scope(scope, kind)
    identifier(revision)
    require(type(items) is list and len(items) <= MAX_ROWS, "item limit")
    require(type(links) is list and len(links) <= MAX_LINKS, "link limit")
    resources = {}
    for row in items:
        require(type(row) is dict and set(row) == set(ITEM_FIELDS), "invalid item schema")
        sku = identifier(row["sku"])
        require(sku not in resources, "duplicate SKU")
        quantity = row["quantity"]
        require(type(quantity) is str and re.fullmatch(r"0|[1-9][0-9]{0,8}", quantity), "quantity is not a canonical integer")
        resources[sku] = {"containerKey":"catalog", "externalId":sku, "resourceType":"InventoryItem",
                          "title":field(row["name"]), "content":field(row["description"]),
                          "parentExternalId":None, "deleted":False, "createdAt":None, "lastModifiedAt":None,
                          "attributes":{"quantity":quantity}, "relations":[]}
    identities = set()
    for row in links:
        require(type(row) is dict and set(row) == set(LINK_FIELDS), "invalid link schema")
        lid, owner, target = map(identifier,(row["link_id"],row["owner_sku"],row["target_sku"]))
        require(lid not in identities and owner in resources and target in resources, "duplicate link or absent endpoint")
        identities.add(lid)
        kind_id = identifier(row["kind"])
        outgoing = resources[owner]["relations"]
        require(len(outgoing)<MAX_LINKS_PER_ITEM,"too many outgoing links")
        outgoing.append({"direction":"OUT","relationType":kind_id,"targetContainerKey":"catalog",
                         "targetExternalId":target,"targetVersion":None,"targetResourceType":"InventoryItem",
                         "relationId":lid,"targetVisibility":"VISIBLE","attributes":{"note":field(row["note"])}})
    for rec in resources.values():
        rec["relations"].sort(key=lambda x:x["relationId"])
    result = tuple(resources[k] for k in sorted(resources))
    require(len(json_bytes(result)) <= MAX_BYTES,"observation exceeds byte limit")
    return Observation(scope,revision,json_bytes(result))


def make_csv(rows, columns):
    out=io.StringIO(newline="")
    writer=csv.DictWriter(out,fieldnames=columns,lineterminator="\n")
    writer.writeheader()
    writer.writerows(rows)
    return out.getvalue().encode("utf-8")


def parse_csv(raw, fields, row_cap):
    try:
        reader=csv.reader(io.StringIO(raw.decode("utf-8", errors="strict"),newline=""), strict=True)
        require(next(reader,None)==list(fields),"unexpected CSV headers")
        rows=[]
        for row in reader:
            require(len(row)==len(fields) and len(rows)<row_cap,"invalid CSV width or row limit")
            rows.append(dict(zip(fields,row)))
        return rows
    except (UnicodeError,csv.Error) as exc:
        raise InvalidSource("malformed CSV") from exc


def bounded_file(directory_fd, name):
    fd=os.open(name,os.O_RDONLY|os.O_NOFOLLOW|os.O_NONBLOCK,dir_fd=directory_fd)
    with os.fdopen(fd,"rb") as f:
        before=os.fstat(f.fileno())
        require(stat.S_ISREG(before.st_mode) and before.st_size<=MAX_BYTES,"unsafe export file")
        raw=f.read(MAX_BYTES+1)
        after=os.fstat(f.fileno())
        require(len(raw)<=MAX_BYTES and len(raw)==before.st_size and
                (before.st_size,before.st_mtime_ns)==(after.st_size,after.st_mtime_ns),"unstable export file")
        return raw


def publish_csv(parent:Path,scope,revision,items,links):
    """Generate one controlled, atomic export; never overwrite an existing revision."""
    obs=observation(scope,revision,"CSV",items,links)
    raw={"items.csv":make_csv(items,ITEM_FIELDS),"links.csv":make_csv(links,LINK_FIELDS)}
    require(sum(map(len,raw.values()))<=MAX_BYTES,"CSV export byte limit")
    manifest={"format":"eda-reference-csv-v1","scope":scope,"revision":revision,
              "counts":{"items.csv":len(items),"links.csv":len(links)},
              "sha256":{k:digest(v) for k,v in raw.items()}}
    parent=Path(parent)
    target=parent/(scope+"-"+revision)
    require(not target.exists(),"export already exists")
    stage=Path(tempfile.mkdtemp(prefix=".export-",dir=parent))
    try:
        for name,value in {**raw,"manifest.json":json_bytes(manifest)}.items():
            with open(stage/name,"xb") as f:
                f.write(value)
                f.flush()
                os.fsync(f.fileno())
        # A unique nonempty destination cannot be replaced by this rename; controlled parent only.
        os.rename(stage,target)
    except BaseException:
        import shutil
        shutil.rmtree(stage,ignore_errors=True)
        raise
    return target,obs


def read_csv_export(path,expected_scope,expected_revision):
    checked_scope(expected_scope,"CSV")
    identifier(expected_revision)
    fd=os.open(path,os.O_RDONLY|os.O_DIRECTORY|os.O_NOFOLLOW)
    try:
        require(set(os.listdir(fd))=={"manifest.json",*CSV_FILES},"unexpected export file set")
        manifest_raw=bounded_file(fd,"manifest.json")
        m=parse_json(manifest_raw)
        require(type(m) is dict and set(m)=={"format","scope","revision","counts","sha256"} and
                m["format"]=="eda-reference-csv-v1" and m["scope"]==expected_scope and m["revision"]==expected_revision,
                "manifest identity mismatch")
        require(type(m["counts"]) is dict and type(m["sha256"]) is dict and
                set(m["counts"])==set(m["sha256"])==set(CSV_FILES),"invalid manifest file keys")
        data={name:bounded_file(fd,name) for name in CSV_FILES}
        require(sum(map(len,data.values()))<=MAX_BYTES,"aggregate CSV limit")
        require(manifest_raw==bounded_file(fd,"manifest.json") and
                set(os.listdir(fd))=={"manifest.json",*CSV_FILES},"export changed during read")
        require(all(digest(data[name])==m["sha256"][name] for name in CSV_FILES),"export digest mismatch")
    finally:
        os.close(fd)
    items=parse_csv(data["items.csv"],ITEM_FIELDS,MAX_ROWS)
    links=parse_csv(data["links.csv"],LINK_FIELDS,MAX_LINKS)
    require(type(m["counts"]["items.csv"]) is int and type(m["counts"]["links.csv"]) is int and
            m["counts"]=={"items.csv":len(items),"links.csv":len(links)},"declared counts mismatch")
    return observation(expected_scope,expected_revision,"CSV",items,links)


def initialize_sqlite(path):
    with sqlite3.connect(path) as db:
        db.executescript("""
          PRAGMA foreign_keys=ON;
          CREATE TABLE version(revision TEXT NOT NULL UNIQUE);
          CREATE TABLE revision_history(revision TEXT NOT NULL PRIMARY KEY);
          CREATE TABLE item(sku TEXT PRIMARY KEY,name TEXT NOT NULL,description TEXT NOT NULL,quantity TEXT NOT NULL);
          CREATE TABLE link(link_id TEXT PRIMARY KEY,owner_sku TEXT NOT NULL REFERENCES item(sku),
            target_sku TEXT NOT NULL REFERENCES item(sku),kind TEXT NOT NULL,note TEXT NOT NULL);
        """)


def replace_sqlite(path,scope,revision,items,links):
    observation(scope,revision,"HTTP",items,links)
    with sqlite3.connect(path) as db:
        db.execute("PRAGMA foreign_keys=ON")
        db.execute("BEGIN IMMEDIATE")
        try:
            db.execute("INSERT INTO revision_history VALUES (?)",(revision,))
        except sqlite3.IntegrityError as exc:
            raise InvalidSource("immutable source revision reused") from exc
        db.execute("DELETE FROM link")
        db.execute("DELETE FROM item")
        db.execute("DELETE FROM version")
        db.execute("INSERT INTO version VALUES (?)",(revision,))
        db.executemany("INSERT INTO item VALUES (?,?,?,?)", [tuple(row[k] for k in ITEM_FIELDS) for row in items])
        db.executemany("INSERT INTO link VALUES (?,?,?,?,?)", [tuple(row[k] for k in LINK_FIELDS) for row in links])


def sqlite_document(path,scope):
    # A single read-only transaction: version, rows, and link rows share one SQLite snapshot.
    uri=Path(path).resolve().as_uri()+"?mode=ro"
    connection=sqlite3.connect(uri,uri=True,timeout=3)
    connection.row_factory=sqlite3.Row
    try:
        connection.execute("BEGIN")
        versions=connection.execute("SELECT revision FROM version LIMIT 2").fetchall()
        require(len(versions)==1,"missing or ambiguous revision")
        revision=versions[0]["revision"]
        items=[dict(row) for row in connection.execute("SELECT sku,name,description,quantity FROM item ORDER BY sku LIMIT ?",(MAX_ROWS+1,))]
        links=[dict(row) for row in connection.execute("SELECT link_id,owner_sku,target_sku,kind,note FROM link ORDER BY link_id LIMIT ?",(MAX_LINKS+1,))]
        observation(scope,revision,"HTTP",items,links)
        content={"items":items,"links":links}
        body=json_bytes({"format":"eda-reference-http-v1","scope":scope,"revision":revision,
                         "itemCount":len(items),"linkCount":len(links),"dataDigest":digest(json_bytes(content)),**content})
        require(len(body)<=MAX_BYTES,"HTTP export byte limit")
        connection.commit()
        return body
    finally:
        connection.close()


@contextmanager
def sqlite_http_source(path,scope,token):
    checked_scope(scope,"HTTP")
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
        def do_GET(self):
            auth=self.headers.get_all("Authorization") or []
            if len(auth)!=1 or not hmac.compare_digest(auth[0].encode("utf-8"),("Bearer "+token).encode("ascii")):
                self.send_error(401)
                return
            if self.path!="/reference/v1/snapshot":
                self.send_error(404)
                return
            try:
                raw=sqlite_document(path,scope)
            except (InvalidSource,sqlite3.Error,OSError):
                self.send_error(503)
                return
            self.send_response(200)
            self.send_header("Content-Type","application/json")
            self.send_header("Content-Length",str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)
    server=HTTPServer(("127.0.0.1",0),Handler)
    thread=threading.Thread(target=server.serve_forever,daemon=True)
    thread.start()
    try:
        yield server.server_port
    finally:
        server.shutdown()
        thread.join(timeout=5)
        server.server_close()


def loopback_request(port,method,path,token=None,body=None,headers=None,max_bytes=MAX_BYTES,timeout=5):
    """Numeric loopback only. No DNS target choice, proxy, redirects or automatic retries."""
    require(type(port) is int and 1<=port<=65535,"invalid loopback port")
    require(method in {"GET","POST"} and isinstance(path,str) and path.startswith("/") and
            not path.startswith("//") and all(32<ord(c)<127 for c in path),"invalid request")
    hdr=dict(headers or {})
    if token is not None: hdr["Authorization"]="Bearer "+token_ok(token)
    require(isinstance(timeout,(int,float)) and 0<timeout<=30,"invalid request deadline")
    connection=http.client.HTTPConnection("127.0.0.1",port,timeout=timeout)
    timer=None
    expired=threading.Event()
    deadline=time.monotonic()+timeout
    try:
        connection.connect()
        sock=connection.sock
        def expire():
            expired.set()
            try: sock.shutdown(socket.SHUT_RDWR)
            except OSError: pass
        timer=threading.Timer(max(0,deadline-time.monotonic()),expire)
        timer.daemon=True
        timer.start()
        connection.request(method,path,body=body,headers=hdr)
        response=connection.getresponse()
        lengths=response.headers.get_all("Content-Length") or []
        require(len(lengths)<=1,"ambiguous HTTP length")
        if lengths:
            require(re.fullmatch(r"[0-9]+",lengths[0]) and int(lengths[0])<=max_bytes,"HTTP response too large")
        raw=response.read(max_bytes+1)
        require(len(raw)<=max_bytes and (not lengths or len(raw)==int(lengths[0])),"truncated or oversized response")
        require(not expired.is_set() and time.monotonic()<=deadline,"HTTP deadline exceeded")
        return response.status,response.headers,raw
    except (OSError,http.client.HTTPException) as exc:
        if expired.is_set(): raise InvalidSource("HTTP deadline exceeded") from exc
        raise
    finally:
        if timer is not None: timer.cancel()
        connection.close()


def read_http_snapshot(port,scope,revision,token):
    checked_scope(scope,"HTTP")
    identifier(revision)
    status,headers,raw=loopback_request(port,"GET","/reference/v1/snapshot",token)
    require(status==200 and headers.get_content_type()=="application/json","HTTP snapshot unavailable")
    doc=parse_json(raw)
    require(type(doc) is dict and set(doc)=={"format","scope","revision","itemCount","linkCount","dataDigest","items","links"} and
            doc["format"]=="eda-reference-http-v1" and doc["scope"]==scope and doc["revision"]==revision,"snapshot identity mismatch")
    require(type(doc["items"]) is list and type(doc["links"]) is list and
            type(doc["itemCount"]) is int and type(doc["linkCount"]) is int and doc["itemCount"]==len(doc["items"]) and
            doc["linkCount"]==len(doc["links"]) and
            doc["dataDigest"]==digest(json_bytes({"items":doc["items"],"links":doc["links"]})),"snapshot coverage mismatch")
    return observation(scope,revision,"HTTP",doc["items"],doc["links"])


def validate_observation(obs):
    """Rebuild and validate a bounded canonical observation, including caller-constructed instances."""
    require(isinstance(obs,Observation),"validated observation required")
    require(isinstance(obs.scope,str) and SCOPE.fullmatch(obs.scope),"invalid observation scope")
    require(type(obs._raw) is bytes and len(obs._raw)<=MAX_BYTES,"observation byte cap")
    kind=obs.scope.split("-")[1]
    checked_scope(obs.scope,kind)
    identifier(obs.revision)
    items,links=[],[]
    for r in obs.resources:
        require(type(r) is dict and type(r.get("attributes")) is dict and
                type(r.get("relations")) is list,"invalid observation row")
        try:
            items.append({"sku":r["externalId"],"name":r["title"],"description":r["content"],"quantity":r["attributes"]["quantity"]})
            links.extend({"link_id":l["relationId"],"owner_sku":r["externalId"],"target_sku":l["targetExternalId"],
                          "kind":l["relationType"],"note":l["attributes"]["note"]} for l in r["relations"])
        except (TypeError,KeyError) as exc: raise InvalidSource("invalid observation mapping") from exc
        require(len(items)<=MAX_ROWS and len(links)<=MAX_LINKS,"observation row cap")
    canonical=observation(obs.scope,obs.revision,kind,items,links)
    require(canonical._raw==obs._raw,"noncanonical or modified observation")
    return canonical


def snapshot_zip(obs):
    """Standard EDA v1 ZIP; integrity proven only by this controlled reference producer."""
    canonical=validate_observation(obs)
    resources=canonical.resources
    parts=[resources[i:i+100] for i in range(0,len(resources),100)]
    batch="ref-"+obs.scope+"-"+obs.revision
    root="snapshot_"+obs.scope+"_"+obs.revision
    mem=io.BytesIO()
    with zipfile.ZipFile(mem,"w",zipfile.ZIP_DEFLATED) as z:
        z.writestr(root+"/metadata.json",json_bytes({"schemaVersion":1,"batchId":batch,"scopeKey":obs.scope,
                    "recordCount":len(resources),"partCount":len(parts)}))
        for i,part in enumerate(parts):
            z.writestr(f"{root}/part_{i}.json",json_bytes(part))
    require(mem.tell()<=MAX_BYTES,"ZIP export limit")
    return mem.getvalue()
