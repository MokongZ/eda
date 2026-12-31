"""Run vendor-neutral reference observations through a fresh, local EDA application.

Run only with an EDA executable jar built by an authorized Maven environment.
Without --jar no platform result is reported. No remote service or business input.
"""
from __future__ import annotations

import argparse
import collections
import contextlib
import hashlib
import json
import os
import re
import secrets
import struct
import subprocess
import tempfile
import time
from pathlib import Path

from platform_source import (MAX_BYTES, InvalidSource, digest, identifier, initialize_sqlite,
                             json_bytes, loopback_request, parse_json, publish_csv,
                             read_csv_export, read_http_snapshot, replace_sqlite,
                             require, snapshot_zip, sqlite_http_source)


def stages():
    def item(sku,name,quantity):
        return dict(sku=sku,name=name,description="Ordinary office inventory",quantity=str(quantity))
    def link(lid,owner,target,note):
        return dict(link_id=lid,owner_sku=owner,target_sku=target,kind="related",note=note)
    a,b,c,d=item("A","Pen",10),item("B","Notebook",20),item("C","Folder",5),item("D","Tape",7)
    items1=[a,b,c]
    links1=[link("L1","A","B","original"),link("L2","B","C","remove"),link("L3","A","C","remove")]
    items2=[{**a,"quantity":"11"},b,d]
    links2=[link("L1","A","B","updated"),link("L4","A","D","new")]
    links3=[link("L1","A","B","relation-only edit"),links2[1]]
    return [("r1",items1,links1),("r2",items2,links2),("r3",items2,links3),("r4",items2,links3)]


def sha_fields(domain,*parts):
    """Independent mirror of documented ContentHasher v2 length-delimited format."""
    h=hashlib.sha256()
    for val in (domain,*parts):
        if val is None:
            h.update(struct.pack(">i",-1))
        else:
            encoded=val.encode("utf-8")
            h.update(struct.pack(">i",len(encoded)))
            h.update(encoded)
    return h.hexdigest()


def attrs_fields(attrs):
    if attrs is None: return (None,)
    return (str(len(attrs)),*(value for k,v in sorted(attrs.items()) for value in (k,"STRING",v)))


def item_hash(r):
    return sha_fields("eda-resource-content-v2",r["resourceType"],r["title"],r["content"],r["parentExternalId"],
                      str(r["deleted"]).lower(),*attrs_fields(r["attributes"]))


def relation_identity(link):
    return sha_fields("eda-relation-identity-v2",link["relationId"],link["direction"],link["relationType"],
                      link["targetContainerKey"],link["targetResourceType"],link["targetExternalId"])


def relation_hash(link):
    return sha_fields("eda-relation-content-v2",relation_identity(link),link["targetVersion"],link["targetVisibility"],
                      *attrs_fields(link["attributes"]))


def changes(before,after):
    """Expected phase order, change keys and exact hashes from independent observations."""
    def keyed(seq):
        return {(r["containerKey"],r["externalId"],r["resourceType"]):r for r in seq}
    old,new=keyed(before),keyed(after)
    out=[]
    def add(kind,owner,left,right,rel=None):
        change="CREATE" if left is None else "DELETE" if right is None else "UPDATE"
        event={"subjectType":kind,"changeType":change,"resourceType":owner["resourceType"],
               "containerKey":owner["containerKey"],"externalId":owner["externalId"],
               "beforeHash":left,"afterHash":right}
        if rel is not None:
            event.update({k:rel[k] for k in ("targetResourceType","targetContainerKey","targetExternalId",
                        "relationType","relationId","targetVersion","targetVisibility")})
            event["relationDirection"]=rel["direction"]
        out.append(event)
    for key in sorted(set(old)|set(new)):
        l,r=old.get(key),new.get(key)
        lh,rh=item_hash(l) if l else None,item_hash(r) if r else None
        if lh!=rh and r is not None: add("RESOURCE",r,lh,rh)
        ol={relation_identity(x):x for x in l["relations"]} if l else {}
        nr={relation_identity(x):x for x in r["relations"]} if r else {}
        for rid in sorted(set(ol)|set(nr)):
            a,b=ol.get(rid),nr.get(rid)
            ah,bh=relation_hash(a) if a else None,relation_hash(b) if b else None
            if ah!=bh: add("RELATION",r if b else l,ah,bh,b or a)
        if lh!=rh and r is None: add("RESOURCE",l,lh,rh)
    def phase(e):
        if e["subjectType"]=="RESOURCE": return 3 if e["changeType"]=="DELETE" else 0
        return 1 if e["changeType"]=="DELETE" else 2
    return sorted(out,key=phase)


def normalized(event):
    # Spring omits null-valued fields. Reject unknown non-null keys by exact normalized equality.
    return {k:v for k,v in event.items() if v is not None}


def compare_changes(actual,expected):
    require(type(actual) is list and all(type(e) is dict for e in actual),"invalid change response")
    require([normalized(e) for e in actual]==[normalized(e) for e in expected],
            "ordered changes or content hashes differ from reference")


def request_json(port,method,path,token=None,body=None,headers=None,expected_status=200):
    status, response_headers, raw=loopback_request(port,method,path,token,body,headers,timeout=8)
    require(status==expected_status,f"unexpected HTTP status {status}, expected {expected_status}")
    return response_headers,parse_json(raw) if raw else None


def multipart(payload):
    boundary="EDARef"+secrets.token_hex(24)
    require(boundary.encode() not in payload,"multipart boundary collision")
    header=(f"--{boundary}\r\n"
            'Content-Disposition: form-data; name="file"; filename="reference.zip"\r\n'
            "Content-Type: application/zip\r\n\r\n").encode("ascii")
    return header+payload+f"\r\n--{boundary}--\r\n".encode("ascii"),{"Content-Type":"multipart/form-data; boundary="+boundary}


def upload(port,token,obs):
    body,headers=multipart(snapshot_zip(obs))
    # Never retry this POST: failure/timeout may mean the server committed it.
    try:
        _,result=request_json(port,"POST","/api/drop",token,body,headers)
    except Exception as exc:
        raise InvalidSource("upload not confirmed; stop and reconcile run/bundle before resubmission") from exc
    try:
        require(result["ok"] is True and re.fullmatch(r"snapshot_upload_[a-f0-9]{32}",result["bundleRef"]),
                "upload did not return an immutable bound ref")
        entries=result["autoExtract"]["results"]
        require(len(entries)==1,"no exact queued run")
        entry=entries[0]
        require(entry["snapshotDir"]==result["bundleRef"] and entry["scopeKey"]==obs.scope and entry["status"]=="QUEUED"
                and type(entry["runId"]) is int and entry["runId"]>0 and "error" not in entry,"upload did not bind exact run")
        return entry["runId"]
    except (KeyError,TypeError,InvalidSource) as exc:
        raise InvalidSource("upload result not confirmed; stop and reconcile run/bundle before resubmission") from exc


def await_run(port,token,run_id,seconds=90):
    deadline=time.monotonic()+seconds
    while time.monotonic()<deadline:
        _,run=request_json(port,"GET",f"/api/extractions/{run_id}",token)
        require(type(run) is dict and run["id"]==run_id,"run identity mismatch")
        if run["status"]=="SUCCEEDED": return run
        if run["status"] in {"FAILED","CANCELLED"}:
            raise InvalidSource(f"run {run_id} ended in {run['status']}")
        time.sleep(.25)
    raise InvalidSource(f"run {run_id} completion timed out; no resubmission attempted")


def all_changes(port,token,run_id):
    cursor=(-1,0)
    results=[]
    for _ in range(10000):
        h,page=request_json(port,"GET",f"/api/extractions/{run_id}/changes?afterPhase={cursor[0]}&afterId={cursor[1]}&limit=2",token)
        require(type(page) is list and len(page)<=2,"invalid change page")
        if not page: return results
        require(len(h.get_all("X-Next-Change-Phase") or [])==1 and len(h.get_all("X-Next-Change-Id") or [])==1,"missing or ambiguous cursor")
        next_cursor=(int(h["X-Next-Change-Phase"]),int(h["X-Next-Change-Id"]))
        require(next_cursor>cursor and 0<=next_cursor[0]<=3 and next_cursor[1]>0,"non-progressing change cursor")
        cursor=next_cursor
        results.extend(page)
        require(len(results)<=20000,"fixture change cap")
    raise InvalidSource("change pagination limit")


def business_observation(resources):
    """Translate pinned synthetic source observations; Java ChangeResp lacks payload bytes."""
    from platform_receiver import observations
    items,links=[],[]
    for r in resources:
        items.append({"sku":r["externalId"],"name":r["title"],"description":r["content"],"quantity":r["attributes"]["quantity"]})
        links.extend({"link_id":l["relationId"],"owner_sku":r["externalId"],"target_sku":l["targetExternalId"],
                      "kind":l["relationType"],"note":l["attributes"]["note"]} for l in r["relations"])
    return observations(items,links),items,links


def event_handoff(actual,before,after,receiver,client,sequence,run_id):
    """Post-SUCCEEDED reference consumer, NOT the EDA coordinator or target checkpoint."""
    from platform_receiver import event_diff,batches,claim_for
    compare_changes(actual,changes(before,after))
    left,_,_=business_observation(before)
    right,items,links=business_observation(after)
    batch_id="run-"+str(run_id)
    events=event_diff(left,right,receiver.lane,sequence,batch_id)
    # Verify a bijection with the actual change subjects/types/identities before delivering.
    def eda_key(e):
        return (e["subjectType"],e["changeType"],e["containerKey"],e["resourceType"],e["externalId"],
                e.get("relationDirection"),e.get("relationType"),e.get("targetContainerKey"),
                e.get("targetResourceType"),e.get("targetExternalId"),e.get("relationId"))
    def rx_key(e):
        k=e["key"]
        return (e["kind"],e["operation"],*k[:3],*(k[3:] if len(k)>3 else [None]*6))
    require(collections.Counter(map(eda_key,actual))==collections.Counter(map(rx_key,events)),
            "reference mapper does not cover exact EDA change identities")
    parts=batches(events)
    c=claim_for(receiver.lane,sequence,batch_id,sequence,parts)
    claim_ack=client.claim(c)
    require(claim_ack=={"manifestDigest":digest(json_bytes(c["manifest"])),"epoch":sequence},"target claim receipt differs")
    for b in parts:
        expected={"ordinal":b["ordinal"],"digest":digest(json_bytes(b))}
        require(client.apply(c,b)==expected and client.apply(c,b)==expected,"target batch receipt differs")
    receipt=client.finish(c)
    require(receipt==client.terminal(c)==client.finish(c) and receipt["kind"]=="FINISHED" and receipt["baseline"]==sequence,
            "target receipt reconciliation mismatch")
    state=receiver.inspect()
    require(state["items"]==sorted(items,key=lambda r:r["sku"]) and state["links"]==sorted(links,key=lambda r:r["link_id"]) and
            state["baseline"]==sequence and state["consumed"]==sequence,"receiver business state mismatch")
    return receipt["receiptId"]


def run_case(port,source,kind,scope,token,other,viewer,receiver=None,client=None):
    before=()
    previous_id=None
    result=[]
    known_ids=set()
    for sequence,(revision,obs) in enumerate(source,1):
        if revision=="r1":
            _,mine_before=request_json(port,"GET","/api/extractions",token)
            _,other_before=request_json(port,"GET","/api/extractions",other)
            denied_body,denied_headers=multipart(snapshot_zip(obs))
            request_json(port,"POST","/api/drop",other,denied_body,denied_headers,expected_status=404)
            _,mine_after=request_json(port,"GET","/api/extractions",token)
            _,other_after=request_json(port,"GET","/api/extractions",other)
            require(mine_before==mine_after and other_before==other_after,"denied upload created a run")
        run_id=upload(port,token,obs)
        require(run_id not in known_ids,"run ID reused")
        known_ids.add(run_id)
        run=await_run(port,token,run_id)
        require(run["scopeKey"]==scope and run["dataSourceId"]=="reference-drop" and run["triggerType"]=="DROP"
                and run["extractionType"]==("FULL" if previous_id is None else "INCREMENTAL")
                and run.get("previousSnapshotId")==previous_id and isinstance(run["snapshotId"],str),
                "incorrect extraction provenance or checkpoint baseline")
        expected=changes(before,obs.resources)
        actual=all_changes(port,token,run_id)
        compare_changes(actual,expected)
        counts=collections.Counter(e["changeType"] for e in expected)
        require((run["recordsCreated"],run["recordsUpdated"],run["recordsDeleted"])==
                (counts["CREATE"],counts["UPDATE"],counts["DELETE"]),"incorrect run change totals")
        _,meta=request_json(port,"GET","/api/snapshots/"+run["snapshotId"],token)
        require(meta["snapshotId"]==run["snapshotId"] and meta["scopeKey"]==scope and
                meta["resourceCount"]==len(obs.resources) and meta["relationCount"]==sum(len(r["relations"]) for r in obs.resources),
                "snapshot metadata mismatch")
        for path in (f"/api/extractions/{run_id}",f"/api/extractions/{run_id}/changes","/api/snapshots/"+run["snapshotId"]):
            request_json(port,"GET",path,other,expected_status=404)
            request_json(port,"GET",path,expected_status=401)
        request_json(port,"POST",f"/api/extractions/{run_id}/replay",other,expected_status=404)
        if revision=="r1":
            payload,headers=multipart(snapshot_zip(obs))
            request_json(port,"POST","/api/drop",viewer,payload,headers,expected_status=403)
        # Replay successful run must NOT re-deliver; error status may be 409 or 400 in current API.
        status,_,_=loopback_request(port,"POST",f"/api/extractions/{run_id}/replay",token)
        require(status in (400,409,422),"successful run replay did not reject")
        # Re-read exact finalized history after negative tests.
        compare_changes(all_changes(port,token,run_id),expected)
        entry={"revision":revision,"runId":run_id,"counts":dict(counts),"snapshotId":run["snapshotId"]}
        if receiver is not None:
            require(client is not None,"missing reference consumer client")
            entry["postSuccessConsumerReceipt"]=event_handoff(actual,before,obs.resources,receiver,client,sequence,run_id)
        result.append(entry)
        previous_id=run["snapshotId"]
        before=obs.resources
    return {"kind":kind,"scope":scope,"runs":result}


def csv_cases(path,scope):
    for revision,items,links in stages():
        export,_=publish_csv(path,scope,revision,items,links)
        yield revision,read_csv_export(export,scope,revision)


def http_cases(path,port,scope,token):
    for revision,items,links in stages():
        replace_sqlite(path,scope,revision,items,links)
        yield revision,read_http_snapshot(port,scope,revision,token)


def safe_root(root):
    resolved=Path(root).resolve()
    require(re.fullmatch(r"[A-Za-z0-9/_.-]+",str(resolved)),"reference directory path must use safe ASCII path characters")
    return resolved


def launch_local_eda(jar,root,grants):
    """Fresh isolated loopback fixture executable; never connect to an existing installation."""
    root=safe_root(root)
    token_config=[]
    tokens={}
    for name,scope,roles in grants:
        token=secrets.token_urlsafe(32)
        tokens[name]=token
        token_config.append({"principalId":"ref-"+name,"sha256":digest(token.encode()),"roles":roles,
                "grants":[{"source":"reference-drop","scope":scope,"target":"offline-fixture-v1"}]})
    config={"server":{"address":"127.0.0.1","port":0},
            "spring":{"datasource":{"url":"jdbc:h2:file:"+str(root/"db")+";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
                         "username":"sa","password":"","driver-class-name":"org.h2.Driver"},
                      "profiles":{"active":"reference"}},
            "eda":{"fixture-mode":True,"fixture-queue-auto":True,
                   "security":{"allow-test-fixture":False,"tokens":token_config},
                   "drop":{"auto-extract":True,"data-source-id":"reference-drop"},
                   "snapshot":{"store-dir":str(root/"snapshots"),"drop-dir":str(root/"drop"),"retention-days":7},
                   "schedule":{"enabled":False}}}
    log_path=root/"eda.log"
    # Fixed local settings, no inherited Spring overrides/DB credentials or shell.
    env={"PATH":os.environ.get("PATH","/usr/bin:/bin"),"LANG":"C.UTF-8","SPRING_APPLICATION_JSON":json.dumps(config)}
    log=open(log_path,"wb")
    process=subprocess.Popen(["java","-jar",str(jar)],cwd=root,env=env,stdin=subprocess.DEVNULL,stdout=log,stderr=subprocess.STDOUT)
    return process,log,log_path,tokens


def conformance(jar,root):
    csv_scope="REF-CSV-"+secrets.token_hex(8)
    http_scope="REF-HTTP-"+secrets.token_hex(8)
    csv_dir=root/"csv"
    csv_dir.mkdir()
    sqlite_path=root/"source.sqlite"
    initialize_sqlite(sqlite_path)
    source_token=secrets.token_urlsafe(32)
    grants=[("csv",csv_scope,["INGESTOR","OBSERVER","OPERATOR"]),("http",http_scope,["INGESTOR","OBSERVER","OPERATOR"]),
            ("viewer",csv_scope,["OBSERVER"])]
    process,log,log_path,tokens=launch_local_eda(jar,root,grants)
    try:
        deadline=time.monotonic()+90
        port=None
        while time.monotonic()<deadline and process.poll() is None:
            if log_path.stat().st_size>4*MAX_BYTES: raise InvalidSource("EDA startup log exceeds cap")
            m=re.search(r"Tomcat started on port(?:\(s\))?\s+(\d+)",log_path.read_text(errors="replace"))
            if m:
                port=int(m.group(1))
                break
            time.sleep(.25)
        require(port is not None,"EDA failed to start; inspect isolated local log")
        request_json(port,"GET","/api/extractions",tokens["csv"])
        from platform_receiver import Receiver,http_receiver,HttpReceiverClient
        csv_receiver=Receiver(root/"csv-receiver.sqlite",csv_scope,create=True)
        http_target=Receiver(root/"http-receiver.sqlite",http_scope,create=True)
        target_token=secrets.token_urlsafe(32)
        with sqlite_http_source(sqlite_path,http_scope,source_token) as source_port, http_receiver(http_target,target_token) as target_port:
            left=run_case(port,csv_cases(csv_dir,csv_scope),"CSV",csv_scope,tokens["csv"],tokens["http"],tokens["viewer"],
                          csv_receiver,csv_receiver)
            # Different source and target lane; two transports, same receiver engine.
            right=run_case(port,http_cases(sqlite_path,source_port,http_scope,source_token),
                           "HTTP",http_scope,tokens["http"],tokens["csv"],tokens["viewer"],http_target,HttpReceiverClient(target_port,target_token))
        return {"status":"PASS_REFERENCE_FIXTURE_THEN_POST_SUCCESS_CONSUMER_ONLY","csv":left,"http":right,
                "notValidated":["authoritative external FULL/DELTA","EDA coordinator business payload delivery","multiple target checkpoint",
                                "receiver fault injection and process restart","production connectivity"]}
    finally:
        process.terminate()
        try: process.wait(timeout=10)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()
        log.close()


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar",type=Path,required=True,help="existing locally built EDA executable JAR")
    parser.add_argument("--keep-dir",type=Path,help="new safe ASCII directory for retained synthetic logs; default state is discarded")
    args=parser.parse_args()
    jar=args.jar.resolve(strict=True)
    require(jar.is_file() and jar.suffix==".jar","invalid jar")
    if args.keep_dir:
        root=safe_root(args.keep_dir)
        root.mkdir(mode=0o700,parents=False,exist_ok=False)
        print(json.dumps(conformance(jar,root),indent=2))
    else:
        with tempfile.TemporaryDirectory(prefix="eda-reference-") as tmp:
            print(json.dumps(conformance(jar,Path(tmp)),indent=2))


if __name__=="__main__":
    main()
