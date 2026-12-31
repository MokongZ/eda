import com.eda.delivery.protocol.PlatformWireV2.*;
import com.eda.domain.enums.AccessMode;
import com.eda.domain.model.CanonicalTypedValue;
import com.eda.domain.model.CanonicalTypedValue.Type;
import com.eda.platform.PlatformPlanningV2.*;
import com.eda.platform.PlatformStoredCodec;
import com.eda.platform.JdbcPlatformLedger;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

public class PlatformStoredSmoke {
    static int checks;
    static void check(boolean ok){checks++;if(!ok)throw new AssertionError("check "+checks);}
    static void rejects(Runnable r){
        try{r.run();}catch(IllegalArgumentException expected){checks++;return;}
        throw new AssertionError("expected reject "+(checks+1));
    }
    public static void main(String[] args){
        ProjectionPayload payload=ProjectionPayload.encode(Map.of("name",new CanonicalTypedValue(Type.STRING,"普通办公用品"),
                "qty",new CanonicalTypedValue(Type.INTEGER,"42"),"null",new CanonicalTypedValue(Type.NULL,null)));
        Key key=Key.resource("catalog","InventoryItem","sku-1");
        Projection p=new Projection(List.of(new Entry(key,payload)));
        Route route=new Route("source","scope",AccessMode.BATCH,"target","physical-id","partition-1");
        Plan plan=new Plan(route,"a".repeat(64),"b".repeat(64),"c".repeat(64),"1:r1","d".repeat(64),0,null,p.digest());
        Event e=new Event(plan,1,"batch1",key,Operation.CREATE,null,payload);
        Batch batch=new Batch(0,List.of(e));
        Manifest m=new Manifest(plan,1,"batch1",List.of(batch));
        byte[] stored=PlatformStoredCodec.encodeManifest(m);
        Manifest reloaded=PlatformStoredCodec.decodeManifest(stored);
        check(reloaded.equals(m)&&reloaded.digest().equals(m.digest()));
        JdbcPlatformLedger.verifyTransform(m,Projection.empty(),p);checks++;
        Projection fakeAfter=new Projection(List.of(new Entry(key,ProjectionPayload.encode(Map.of("different",new CanonicalTypedValue(Type.STRING,"bad"))))));
        rejects(()->JdbcPlatformLedger.verifyTransform(m,Projection.empty(),fakeAfter));
        Key extra=Key.resource("catalog","InventoryItem","sku-2");
        Projection incomplete=new Projection(List.of(new Entry(key,payload),new Entry(extra,payload)));
        Plan wrong=new Plan(route,"a".repeat(64),"b".repeat(64),"c".repeat(64),"1:r1","d".repeat(64),0,null,incomplete.digest());
        Event only=new Event(wrong,1,"batch1",key,Operation.CREATE,null,payload);
        rejects(()->JdbcPlatformLedger.verifyTransform(new Manifest(wrong,1,"batch1",List.of(new Batch(0,List.of(only)))),Projection.empty(),incomplete));
        check(Arrays.equals(PlatformStoredCodec.encodeManifest(reloaded),stored));
        byte[] projected=PlatformStoredCodec.encodeProjection(p);
        Projection decoded=PlatformStoredCodec.decodeProjection(projected);
        check(decoded.digest().equals(p.digest())&&decoded.entries().equals(p.entries()));
        check(Arrays.equals(PlatformStoredCodec.encodeProjection(decoded),projected));
        byte[] empty=PlatformStoredCodec.encodeProjection(Projection.empty());
        check(PlatformStoredCodec.decodeProjection(empty).entries().isEmpty());
        check(Confirmation.class.getConstructors().length==0); // not public user-constructible proof
        byte[] trailing=Arrays.copyOf(stored,stored.length+1);
        rejects(()->PlatformStoredCodec.decodeManifest(trailing));
        rejects(()->PlatformStoredCodec.decodeManifest(Arrays.copyOf(stored,stored.length-1)));
        rejects(()->PlatformStoredCodec.decodeProjection(Arrays.copyOf(projected,projected.length-1)));
        byte[] corrupt=stored.clone();corrupt[corrupt.length-1]^=1;
        rejects(()->PlatformStoredCodec.decodeManifest(corrupt));
        byte[] corruptProjection=projected.clone();corruptProjection[corruptProjection.length-1]^=1;
        rejects(()->PlatformStoredCodec.decodeProjection(corruptProjection));
        byte[] huge=stored.clone();ByteBuffer.wrap(huge).putInt(Integer.MAX_VALUE);
        rejects(()->PlatformStoredCodec.decodeManifest(huge));
        byte[] payloadBytes=decoded.entries().values().iterator().next().payload().bytes();payloadBytes[0]^=1;
        check(decoded.digest().equals(p.digest())); // caller array cannot mutate durable projection
        rejects(()->PlatformStoredCodec.decodeManifest(new byte[PlatformStoredCodec.MAX_MANIFEST_BYTES+1]));
        System.out.println("PlatformStoredSmoke checks="+checks+"; no JDBC database executed");
    }
}
