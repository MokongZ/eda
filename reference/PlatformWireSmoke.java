import com.eda.delivery.protocol.PlatformWireV2.*;
import com.eda.domain.enums.AccessMode;
import com.eda.domain.model.CanonicalTypedValue;
import com.eda.domain.model.CanonicalTypedValue.Type;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class PlatformWireSmoke {
    static int tests;
    static String digest(char c){return String.valueOf(c).repeat(64);}
    static void test(boolean condition){tests++;if(!condition)throw new AssertionError("test "+tests);}
    static void rejects(Runnable run){
        try{run.run();}catch(IllegalArgumentException expected){tests++;return;}
        throw new AssertionError("expected rejection at "+(tests+1));
    }
    static CanonicalTypedValue cv(Type t,Object v){return new CanonicalTypedValue(t,v);}
    static void wireField(DataOutputStream s,String value)throws Exception {
        if(value==null){s.writeInt(-1);return;}byte[] b=value.getBytes(StandardCharsets.UTF_8);s.writeInt(b.length);s.write(b);
    }
    static byte[] malformed(String[] keys,String type,String value,boolean invalidUtf8)throws Exception{
        var bytes=new ByteArrayOutputStream();
        try(var out=new DataOutputStream(bytes)){
            wireField(out,"eda-platform-projection-scalar-v2");out.writeInt(keys.length);
            for(String k:keys){
                if(invalidUtf8){out.writeInt(1);out.writeByte(0xFF);}else wireField(out,k);
                wireField(out,type);wireField(out,value);
            }
        }
        return bytes.toByteArray();
    }
    public static void main(String[] args)throws Exception {
        Map<String,CanonicalTypedValue> source=new LinkedHashMap<>();
        source.put("missing",cv(Type.MISSING,null));
        source.put("nullable",cv(Type.NULL,null));
        source.put("bool",cv(Type.BOOLEAN,true));
        source.put("int",cv(Type.INTEGER,"-9223372036854775809"));
        source.put("decimal",cv(Type.DECIMAL,"-0.00000"));
        source.put("decimal2",cv(Type.DECIMAL,"-001.23000"));
        source.put("empty",cv(Type.STRING,""));
        source.put("\uE000",cv(Type.STRING,"BMP"));
        source.put("\uD83D\uDE00",cv(Type.STRING,"Astral"));
        ProjectionPayload payload=ProjectionPayload.encode(source);
        test(payload.fields().size()==8);
        test(!payload.fields().containsKey("missing"));
        test(payload.fields().get("nullable").type()==Type.NULL);
        test(payload.fields().get("decimal").value().equals("0"));
        test(payload.fields().get("decimal2").value().equals("-1.23"));
        test(payload.equals(ProjectionPayload.decode(payload.bytes())));
        var beforeBytes=payload.bytes();source.clear();beforeBytes[0]^=1;
        test(payload.equals(ProjectionPayload.decode(payload.bytes())));
        rejects(()->ProjectionPayload.decode(beforeBytes));
        byte[] trailing=Arrays.copyOf(payload.bytes(),payload.size()+1);
        rejects(()->ProjectionPayload.decode(trailing));
        byte[] huge=payload.bytes();ByteBuffer.wrap(huge).putInt(Integer.MAX_VALUE);
        rejects(()->ProjectionPayload.decode(huge));
        rejects(()->ProjectionPayload.encode(Map.of("bad",cv(Type.DATE,"2025-01-02"))));
        rejects(()->ProjectionPayload.encode(Map.of("bad",cv(Type.STRING,"\uD800"))));
        rejects(()->ProjectionPayload.encode(Map.of("a",cv(Type.STRING,"x".repeat(150000)),"b",cv(Type.STRING,"x".repeat(150000)))));
        // Expanded huge decimal otherwise decodes inconsistently with CanonicalTypedValue input length.
        var expanded=cv(Type.DECIMAL,new java.math.BigDecimal("9".repeat(9000)+"e10000"));
        rejects(()->ProjectionPayload.encode(Map.of("large",expanded)));
        var within=cv(Type.DECIMAL,"9".repeat(9999));
        test(ProjectionPayload.decode(ProjectionPayload.encode(Map.of("big",within)).bytes()).fields().get("big").value().equals(within.value()));
        rejects(()->ProjectionPayload.encode(Map.of("\u00a0bad",cv(Type.STRING,"x"))));
        rejects(()->ProjectionPayload.encode(Map.of("bad\u3000",cv(Type.STRING,"x"))));
        byte[] duplicate=malformed(new String[]{"x","x"},"STRING","abc",false);
        rejects(()->ProjectionPayload.decode(duplicate));
        byte[] badOrder=malformed(new String[]{"z","a"},"STRING","abc",false);
        rejects(()->ProjectionPayload.decode(badOrder));
        byte[] invalidUtf8=malformed(new String[]{"a"},"STRING","abc",true);
        rejects(()->ProjectionPayload.decode(invalidUtf8));
        byte[] noncanonicalInt=malformed(new String[]{"x"},"INTEGER","01",false);
        rejects(()->ProjectionPayload.decode(noncanonicalInt));
        byte[] noncanonicalDecimal=malformed(new String[]{"x"},"DECIMAL","-0.00",false);
        rejects(()->ProjectionPayload.decode(noncanonicalDecimal));

        Route route=new Route("csv-reference","inventory",AccessMode.BATCH,"http-reference","physical-test","partition-A");
        Route other=new Route("csv-reference","inventory",AccessMode.BATCH,"http-reference","physical-test","partition-B");
        test(!route.laneId().equals(other.laneId()));
        Plan plan=new Plan(route,"source-v1","target-v1","map-v2","rev-7",digest('a'),4,digest('b'),digest('c'));
        Plan priorMapping=new Plan(route,"source-v1","target-v1","map-v1","rev-7",digest('a'),4,digest('b'),digest('c'));
        test(!plan.digest().equals(priorMapping.digest()));
        test(plan.route().laneId().equals(priorMapping.route().laneId()));
        rejects(()->new Plan(route,"s","t","m","r",digest('a'),0,digest('b'),digest('c')));
        Key key=Key.resource("catalog","InventoryItem","SKU-1");
        Key relation=new Key(Subject.RELATION,"catalog","InventoryItem","SKU-1","OUT","related","catalog","InventoryItem","SKU-2","L1");
        Key alternative=new Key(Subject.RELATION,"catalog","InventoryItem","SKU-1","OUT","related","catalog","InventoryItem","SKU-3","L1");
        test(!relation.identity().equals(alternative.identity()));
        Event event=new Event(plan,7,"batch-7",key,Operation.CREATE,null,payload);
        Event rel=new Event(plan,7,"batch-7",relation,Operation.DELETE,digest('d'),null);
        test(event.afterDigest().equals(payload.digest()));
        rejects(()->new Event(plan,7,"batch-7",key,Operation.CREATE,digest('b'),payload));
        rejects(()->new Event(plan,7,"batch-7",key,Operation.UPDATE,payload.digest(),payload));
        rejects(()->new Event(plan,7,"batch-7",key,Operation.DELETE,digest('b'),payload));
        Batch batch=new Batch(0,List.of(event,rel));
        rejects(()->new Batch(0,List.of(rel,event)));
        rejects(()->new Batch(0,List.of(event,event)));
        Manifest manifest=new Manifest(plan,7,"batch-7",List.of(batch));
        rejects(()->new Manifest(plan,4,"batch-7",List.of()));
        rejects(()->new Manifest(plan,7,"batch-7",List.of()));
        Plan noOp=new Plan(route,"s","t","m","r",digest('a'),4,digest('b'),digest('b'));
        test(new Manifest(noOp,7,"batch-7",List.of()).orderedBatchDigests().isEmpty());
        rejects(()->new Manifest(plan,7,"batch-7",List.of(new Batch(1,List.of(event)))));
        rejects(()->new Manifest(plan,7,"batch-7",List.of(new Batch(0,List.of(event)),new Batch(1,List.of(event)))));
        rejects(()->new Manifest(plan,7,"batch-other",List.of(batch)));
        Claim claim=new Claim(manifest,10);
        Claim adopted=new Claim(manifest,11);
        test(claim.manifest().digest().equals(adopted.manifest().digest()));
        TerminalEvidence finished=TerminalEvidence.of(claim,TerminalKind.FINISHED);
        TerminalEvidence aborted=TerminalEvidence.of(claim,TerminalKind.ABORTED);
        test(finished.committedSuccessSequence()==7&&finished.committedProjectionDigest().equals(digest('c')));
        test(aborted.committedSuccessSequence()==4&&aborted.committedProjectionDigest().equals(digest('b')));
        finished.verifyExact(adopted,TerminalKind.FINISHED);tests++;
        aborted.verifyExact(adopted,TerminalKind.ABORTED);tests++;
        rejects(()->finished.verifyExact(new Claim(manifest,9)));
        rejects(()->finished.verifyExact(adopted,TerminalKind.ABORTED));
        TerminalEvidence corrupt=new TerminalEvidence(finished.laneId(),finished.planDigest(),finished.sequence(),finished.batchId(),
                finished.receiverEpoch(),finished.manifestDigest(),finished.kind(),finished.committedSuccessSequence(),
                finished.committedProjectionDigest(),digest('f'));
        rejects(()->corrupt.verifyExact(adopted));
        Plan initial=new Plan(route,"s","t","m","r",digest('a'),0,null,com.eda.delivery.protocol.PlatformWireV2.emptyProjectionDigest());
        TerminalEvidence firstAbort=TerminalEvidence.of(new Claim(new Manifest(initial,1,"first",List.of()),1),TerminalKind.ABORTED);
        test(firstAbort.committedSuccessSequence()==0&&firstAbort.committedProjectionDigest()==null);
        Plan invalidInitial=new Plan(route,"s","t","m","r",digest('a'),0,null,digest('c'));
        rejects(()->new Manifest(invalidInitial,1,"first",List.of()));
        List<Batch> overEventCap=new ArrayList<>();
        for(int i=0;i<21;i++){
            List<Event> events=new ArrayList<>();
            for(int j=0;j<100;j++)events.add(new Event(plan,7,"batch-7",Key.resource("catalog","InventoryItem","id-"+i+"-"+j),Operation.CREATE,null,payload));
            overEventCap.add(new Batch(i,events));
        }
        rejects(()->new Manifest(plan,7,"batch-7",overEventCap));
        System.out.println("payloadHex="+HexFormat.of().formatHex(payload.bytes()));
        System.out.println("payload="+payload.digest());
        System.out.println("lane="+route.laneId());
        System.out.println("plan="+plan.digest());
        System.out.println("key="+key.identity());
        System.out.println("relationKey="+relation.identity());
        System.out.println("event="+event.id());
        System.out.println("relationEvent="+rel.id());
        System.out.println("batch="+batch.digest());
        System.out.println("manifest="+manifest.digest());
        System.out.println("finished="+finished.receiptId());
        System.out.println("aborted="+aborted.receiptId());
        System.out.println("checks="+tests);
    }
}
