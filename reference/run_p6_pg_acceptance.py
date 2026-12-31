"""Opt-in actual P6 request service JDBC acceptance against a disposable localhost eda_ref_* database.

Requires a real PostgreSQL JDBC jar in classpath and a pre-created EMPTY local DB.
Intentionally writes schema and synthetic rows; never run against an existing DB.
This runner was NOT executed in the unavailable driver/environment of P5 delivery.
"""
import argparse
import os
from pathlib import Path
import secrets
import subprocess
import tempfile
from platform_wire_target_v2 import WireTarget,wire_http
from platform_source import require


def main(classes,driver):
    import re
    url=os.environ.get("EDA_REF_PG_URL","")
    require(re.fullmatch(r"jdbc:postgresql://127\.0\.0\.1:[0-9]{1,5}/eda_ref_[A-Za-z0-9_]{1,40}",url),"use disposable numeric-loopback eda_ref_* DB only")
    classes=Path(classes).resolve(strict=True);driver=Path(driver).resolve(strict=True)
    require(driver.is_file() and driver.suffix==".jar","PostgreSQL JDBC jar required")
    ddl=Path(__file__).resolve().parent.parent/"docs"/"migrations"/"V2-P1-DRAFT.sql"
    p6=ddl.with_name("V2-P6-DRAFT.sql")
    route=["pg-source","inventory","BATCH","pg-target","pg-sqlite-ref","p1"]
    with tempfile.TemporaryDirectory(prefix="eda-pg-wire-target-") as tmp:
        sqlite=Path(tmp)/"receiver.sqlite"
        receiver=WireTarget(sqlite,route,create=True)
        token=secrets.token_urlsafe(32)
        with wire_http(receiver,token,drop_first_finish=True) as port:
            env={"PATH":os.environ.get("PATH","/usr/bin:/bin"),"LANG":"C.UTF-8",
                 "EDA_REF_PG_URL":url,"EDA_REF_PG_USER":os.environ["EDA_REF_PG_USER"],
                 "EDA_REF_PG_PASSWORD":os.environ["EDA_REF_PG_PASSWORD"],"EDA_REF_PG_TARGET_PORT":str(port),"EDA_REF_PG_TARGET_TOKEN":token}
            r=subprocess.run(["java","-cp",str(classes)+os.pathsep+str(driver),"PlatformP6PgAcceptance",str(ddl),str(p6)],
                             cwd=tmp,env=env,capture_output=True,text=True,timeout=180)
            if r.returncode:raise RuntimeError("actual Pg acceptance failed (inspect your local test database/Java logs)")
            print(r.stdout.strip())
            info=dict(line.split("=",1) for line in r.stdout.strip().splitlines())
        result=WireTarget(sqlite,route).inspect()
        require(result["consumed"]==result["successful"]==2 and result["projection"]==info["projection"],"target reopen mismatch")
        print("PASS P6 request service + PostgreSQL durable ledger + SQLite target (not Spring HTTP acceptance)")

if __name__=="__main__":
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--classes",type=Path,required=True)
    p.add_argument("--driver",type=Path,required=True)
    args=p.parse_args();main(args.classes,args.driver)
