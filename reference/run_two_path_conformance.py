"""Actual CSV reference → Java file source → Java planner → atomic file target;
actual SQLite → authenticated HTTP source → Java planner → independent SQLite HTTP receiver.
"""
import argparse
from contextlib import ExitStack
import os
from pathlib import Path
import secrets
import subprocess
import tempfile
from platform_conformance import stages
from platform_source import initialize_sqlite,publish_csv,read_csv_export,replace_sqlite,require
from platform_source_wire_v2 import publish_file,sqlite_wire_source
from platform_wire_target_v2 import WireTarget,wire_http

def run(classes):
    classes=Path(classes).resolve(strict=True)
    csv_scope="REF-CSV-0123456789abcdef";http_scope="REF-HTTP-0123456789abcdef"
    target_route=["http-source",http_scope,"API","http-target","sqlite-engine","partition-http"]
    with tempfile.TemporaryDirectory(prefix="eda-two-path-") as tmp:
        root=Path(tmp);exports=root/"exports";exports.mkdir(mode=0o700)
        binary=root/"binary";binary.mkdir(mode=0o700)
        source_token=secrets.token_urlsafe(32);target_token=secrets.token_urlsafe(32)
        receiver_path=root/"business-target.sqlite";receiver=WireTarget(receiver_path,target_route,create=True)
        with ExitStack() as stack:
            ports=[]
            for n,(revision,items,links) in enumerate(stages(),1):
                folder,_=publish_csv(exports,csv_scope,revision,items,links)
                obs=read_csv_export(folder,csv_scope,revision)
                publish_file(binary,f"stage-{n}.bin",obs,"csv-source","src-v1",n)
                sqlite=root/f"source-{n}.sqlite";initialize_sqlite(sqlite)
                replace_sqlite(sqlite,http_scope,revision,items,links)
                ports.append(stack.enter_context(sqlite_wire_source(sqlite,http_scope,"http-source","src-v1",n,revision,source_token)))
            port=stack.enter_context(wire_http(receiver,target_token))
            env={"PATH":os.environ.get("PATH","/usr/bin:/bin"),"LANG":"C.UTF-8","EDA_CSV_DIR":str(binary),
                 "EDA_FILE_TARGET":str(root/"file-target"),"EDA_SOURCE_PORTS":",".join(map(str,ports)),
                 "EDA_SOURCE_TOKEN":source_token,"EDA_HTTP_TARGET_PORT":str(port),"EDA_HTTP_TARGET_TOKEN":target_token}
            r=subprocess.run(["java","-cp",str(classes),"PlatformTwoPathSmoke"],env=env,cwd=root,capture_output=True,text=True,timeout=120)
            if r.returncode:raise RuntimeError("two path Java integration failed: "+r.stderr[-2500:])
            print(r.stdout.strip())
            result=dict(line.split("=",1) for line in r.stdout.strip().splitlines())
        actual=WireTarget(receiver_path,target_route).inspect()
        require(actual["consumed"]==actual["successful"]==actual["terminal_count"]==4 and actual["projection"]==result["projection"],
                "reopened SQLite target projection differs from independently reopened file target")
        print("PASS two distinct sources and two distinct local target storage mechanisms; both Java planner paths ran")
        print("Reference only, not Spring/Maven native DELTA, production authority or HA.")

if __name__=="__main__":
    p=argparse.ArgumentParser(description=__doc__);p.add_argument("--classes",type=Path,required=True)
    args=p.parse_args();run(args.classes)
