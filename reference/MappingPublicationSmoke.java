import com.eda.product.*;
import com.eda.product.MappingDraftV1.*;
import com.eda.product.BusinessMetadataV1.*;
import com.eda.product.LowCodeMappingV1.*;
import com.eda.platform.PlatformPlanningV2.*;
import com.eda.delivery.protocol.PlatformWireV2.*;
import com.eda.domain.enums.AccessMode;
import com.eda.domain.model.CanonicalTypedValue;
import com.eda.domain.model.CanonicalTypedValue.Type;
import java.util.*;
import java.util.concurrent.atomic.*;
import java.time.*;

public class MappingPublicationSmoke {
    static int checks;
    static void check(boolean b){checks++;if(!b)throw new AssertionError("check "+checks);}
    static void rejects(Runnable r){try{r.run();}catch(IllegalArgumentException|IllegalStateException expected){checks++;return;}throw new AssertionError("expected reject");}
    static final Key ITEM=Key.resource("catalog","Item","N1");
    static MappingDraftV1.Compiled draft(String targetName){
        var shape=Shape.of(ITEM);
        var src=new ModelDraft("source",List.of(new EntitySpec(shape,List.of(new FieldSpec("name",Type.STRING,true,false)))));
        var dst=new ModelDraft("target",List.of(new EntitySpec(shape,List.of(new FieldSpec(targetName,Type.STRING,true,false)))));
        return MappingDraftV1.encode(new MappingDraftV1(src,dst,List.of(new EntityRules(shape,List.of(
            new RuleSpec(targetName,"name",Op.TRIM_ASCII,AbsentPolicy.ERROR,AbsentPolicy.ERROR))))));
    }
    static Projection projection(String name){return new Projection(List.of(new Entry(ITEM,ProjectionPayload.encode(Map.of("name",new CanonicalTypedValue(Type.STRING,name))))));}
    static final class TestClock extends Clock {
        final AtomicReference<Instant> time=new AtomicReference<>(Instant.parse("2026-01-01T00:00:00Z"));
        public ZoneId getZone(){return ZoneOffset.UTC;}public Clock withZone(ZoneId z){return this;}public Instant instant(){return time.get();}
    }
    public static void main(String[] args){
        AtomicInteger reads=new AtomicInteger();AtomicReference<Projection> state=new AtomicReference<>(projection(" Notebook "));
        var transport=new PlatformPlanningSmoke.TestTransport();
        var source=new SourceRegistration("src","a".repeat(64),AccessMode.BATCH,Set.of("inventory"),scope->{
            reads.incrementAndGet();return new FullReferenceObservation("src",scope,"a".repeat(64),1,"r1",state.get());});
        var binding=new Binding(source,"inventory",new TargetRegistration("dst","b".repeat(64),"local","p1",transport),
                new MapperRegistration("c".repeat(64),(k,v)->v));
        var cat=new Catalog(List.of(binding));var s=binding.selection();
        var actor=new Principal("admin",Set.of(new Grant(s,Permission.OBSERVE)));var other=new Principal("other",actor.grants());
        var denied=new Principal("denied",Set.of());var clock=new TestClock();
        var service=new MappingPublicationService(clock,"ab".repeat(32));var d=draft("label");
        rejects(()->service.preview(cat,denied,s,binding.mappingVersion(),d));check(reads.get()==0);
        var preview=service.preview(cat,actor,s,binding.mappingVersion(),d);
        check(preview.evidence().records()==1&&preview.evidence().mappingVersion().equals(d.digest()));
        check(!preview.evidence().toString().contains("Notebook")&&!preview.previewToken().contains("Notebook"));
        var replica=new MappingPublicationService(clock,"ab".repeat(32));
        rejects(()->new MappingPublicationService(clock,"cd".repeat(32)).confirm(cat,actor,s,binding.mappingVersion(),d,preview.previewToken()));
        check(replica.confirm(cat,actor,s,binding.mappingVersion(),d,preview.previewToken()).evidence().equals(preview.evidence()));
        rejects(()->service.confirm(cat,other,s,binding.mappingVersion(),d,preview.previewToken()));
        rejects(()->service.confirm(cat,actor,s,binding.mappingVersion(),draft("different"),preview.previewToken()));
        var changedCatalog=new Catalog(List.of(binding.withMapping(new MapperRegistration("d".repeat(64),(k,v)->v))));
        rejects(()->service.confirm(changedCatalog,actor,s,"d".repeat(64),d,preview.previewToken()));
        state.set(projection("Pencil"));rejects(()->service.confirm(cat,actor,s,binding.mappingVersion(),d,preview.previewToken()));
        state.set(projection(" Notebook "));
        clock.time.set(clock.instant().plusSeconds(301));int before=reads.get();
        rejects(()->service.confirm(cat,actor,s,binding.mappingVersion(),d,preview.previewToken()));check(reads.get()==before);
        check(transport.calls==0);
        System.out.println("P9-B mapping preview token checks="+checks);
    }
}
