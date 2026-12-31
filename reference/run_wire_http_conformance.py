"""Launch two isolated IPv4 loopback v2 SQLite lanes then run real Java planner+HTTP."""
from pathlib import Path
import argparse
import os
import secrets
import subprocess
import tempfile
from platform_wire_target_v2 import WireTarget,wire_http
from platform_source import require


def run(classes):
    classes=Path(classes).resolve(strict=True)
    route_a=["ref-source","inventory","BATCH","target-A","wire-db","partition-a"]
    route_b=["ref-source","inventory","BATCH","target-B","wire-db","partition-b"]
    with tempfile.TemporaryDirectory(prefix="eda-wire-v2-") as tmp:
        root=Path(tmp)
        a=WireTarget(root/"a.sqlite",route_a,create=True)
        b=WireTarget(root/"b.sqlite",route_b,create=True)
        token_a=secrets.token_urlsafe(32);token_b=secrets.token_urlsafe(32)
        with wire_http(a,token_a,drop_first_finish=True) as port_a,wire_http(b,token_b) as port_b:
            env={"PATH":os.environ.get("PATH","/usr/bin:/bin"),"LANG":"C.UTF-8",
                 "EDA_REF_PORT_A":str(port_a),"EDA_REF_PORT_B":str(port_b),
                 "EDA_REF_TOKEN_A":token_a,"EDA_REF_TOKEN_B":token_b}
            r=subprocess.run(["java","-cp",str(classes),"PlatformHttpIntegrationSmoke"],env=env,
                             cwd=root,capture_output=True,text=True,timeout=90,check=False)
            if r.returncode!=0:
                raise RuntimeError("Java reference integration failed: "+r.stderr[-2000:])
            print(r.stdout.strip())
            results=dict(line.split("=",1) for line in r.stdout.strip().splitlines())
        aa=WireTarget(root/"a.sqlite",route_a).inspect()
        bb=WireTarget(root/"b.sqlite",route_b).inspect()
        require(aa["consumed"]==aa["successful"]==aa["terminal_count"]==5,"A receipt/sequence mismatch")
        require(bb["consumed"]==bb["successful"]==bb["terminal_count"]==1,"B receipt/sequence mismatch")
        require(aa["projection"]==aa["committed"]==results["targetA"] and len(aa["rows"])==3,"A reopened projection differs")
        require(bb["projection"]==bb["committed"]==results["targetB"] and len(bb["rows"])==3,"B reopened projection differs")
        print("PASS actual Java planner -> binary HTTP v2 -> distinct SQLite DB lanes; reopen projected state verified")
        print("Two lanes share one target engine; no Spring/Maven/core DB claims.")

if __name__=="__main__":
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--classes",type=Path,required=True)
    args=p.parse_args();run(args.classes)
