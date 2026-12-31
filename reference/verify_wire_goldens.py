"""Independent Python vectors for the B2-P0 scalar typed Java wire codec."""
import hashlib
import struct
import sys
from decimal import Decimal
from pathlib import Path

def frame(value):
    if value is None:
        return struct.pack(">i",-1)
    raw=value.encode("utf-8",errors="strict")
    return struct.pack(">i",len(raw))+raw

def sha(raw):
    return hashlib.sha256(raw).hexdigest()

def hash_fields(*values):
    return sha(b"".join(map(frame,values)))

def scalar_payload(entries):
    out=bytearray(frame("eda-platform-projection-scalar-v2"))
    fields=[(k,t,v) for k,(t,v) in entries.items() if t!="MISSING"]
    out.extend(struct.pack(">i",len(fields)))
    for key,kind,value in sorted(fields,key=lambda x:x[0].encode("utf-8")):
        if kind=="INTEGER": value=str(int(value))
        if kind=="DECIMAL":
            number=Decimal(value)
            value="0" if number==0 else format(number,"f")
            if "." in value: value=value.rstrip("0").rstrip(".")
        if kind=="BOOLEAN": value="true" if value else "false"
        out.extend(frame(key)+frame(kind)+frame(value))
    return bytes(out)

def vectors():
    raw=scalar_payload({"missing":("MISSING",None),"nullable":("NULL",None),"bool":("BOOLEAN",True),
        "int":("INTEGER","-9223372036854775809"),"decimal":("DECIMAL","-0.00000"),"decimal2":("DECIMAL","-001.23000"),
        "empty":("STRING",""),"\uE000":("STRING","BMP"),"\U0001f600":("STRING","Astral")})
    payload=sha(raw)
    lane=hash_fields("eda-platform-lane-v2","csv-reference","inventory","BATCH","http-reference","physical-test","partition-A")
    plan=hash_fields("eda-platform-plan-v2",lane,"source-v1","target-v1","map-v2","rev-7","a"*64,"4","b"*64,"c"*64)
    key=hash_fields("eda-platform-business-key-v2","RESOURCE","catalog","InventoryItem","SKU-1",*[None]*6)
    relation_key=hash_fields("eda-platform-business-key-v2","RELATION","catalog","InventoryItem","SKU-1",
                             "OUT","related","catalog","InventoryItem","SKU-2","L1")
    event=hash_fields("eda-platform-event-id-v2",plan,"7","batch-7",key,"CREATE",None,payload)
    relation_event=hash_fields("eda-platform-event-id-v2",plan,"7","batch-7",relation_key,"DELETE","d"*64,None)
    event_digest=hash_fields("eda-platform-event-v2",event,key,"CREATE",None,payload)
    relation_digest=hash_fields("eda-platform-event-v2",relation_event,relation_key,"DELETE","d"*64,None)
    batch=hash_fields("eda-platform-batch-v2","0","2",event_digest,relation_digest)
    manifest=hash_fields("eda-platform-manifest-v2",plan,"7","batch-7","1",batch)
    finished=hash_fields("eda-platform-terminal-v2",lane,plan,"7","batch-7","10",manifest,"FINISHED","7","c"*64)
    aborted=hash_fields("eda-platform-terminal-v2",lane,plan,"7","batch-7","10",manifest,"ABORTED","4","b"*64)
    return dict(payloadHex=raw.hex(),payload=payload,lane=lane,plan=plan,key=key,relationKey=relation_key,
                event=event,relationEvent=relation_event,batch=batch,manifest=manifest,finished=finished,aborted=aborted)

def main(path):
    lines=Path(path).read_text(encoding="utf-8").splitlines()
    actual={}
    for line in lines:
        key,value=line.split("=",1)
        if key in actual: raise AssertionError("duplicate Java vector key")
        actual[key]=value
    count=int(actual.pop("checks"))
    expected=vectors()
    if actual!=expected:
        raise AssertionError("cross-language vector mismatch: "+str([k for k in set(actual)|set(expected) if actual.get(k)!=expected.get(k)]))
    print(f"{len(expected)} independent Java/Python vectors matched; Java smoke checks={count}")

if __name__=="__main__":
    main(sys.argv[1])
