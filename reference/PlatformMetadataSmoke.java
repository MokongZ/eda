import com.eda.product.MetadataObservationService;
import com.eda.platform.PlatformPlanningV2.*;
import com.eda.delivery.protocol.PlatformWireV2.*;
import com.eda.domain.enums.AccessMode;
import com.eda.domain.model.CanonicalTypedValue;
import com.eda.domain.model.CanonicalTypedValue.Type;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

public class PlatformMetadataSmoke {
    static int checks;
    static void check(boolean b){checks++;if(!b)throw new AssertionError("check "+checks);}
    static void rejects(Runnable r){try{r.run();}catch(IllegalArgumentException|IllegalStateException|MetadataObservationService.Busy expected){checks++;return;}throw new AssertionError("expected reject");}
    public static void main(String[] args)throws Exception{
        var projection=new Projection(List.of(new Entry(Key.resource("store","Item","N1"),
                ProjectionPayload.encode(Map.of("name",new CanonicalTypedValue(Type.STRING,"Notebook"))))));
        AtomicInteger reads=new AtomicInteger();AtomicBoolean wrong=new AtomicBoolean(false),block=new AtomicBoolean(false);
        CountDownLatch started=new CountDownLatch(1),release=new CountDownLatch(1);
        var source=new SourceRegistration("src","version",AccessMode.BATCH,Set.of("inventory"),scope->{
            reads.incrementAndGet();
            if(block.get()){started.countDown();try{if(!release.await(10,TimeUnit.SECONDS))throw new IllegalStateException("test timeout");}
                catch(InterruptedException e){Thread.currentThread().interrupt();throw new IllegalStateException(e);}}
            return new FullReferenceObservation("src",wrong.get()?"other":scope,"version",1,"r1",projection);
        });
        var transport=new PlatformPlanningSmoke.TestTransport();
        var binding=new Binding(source,"inventory",new TargetRegistration("target","version","local","p1",transport),
                new MapperRegistration("identity",(k,v)->v));
        var cat=new Catalog(List.of(binding));var s=binding.selection();
        var viewer=new Principal("viewer",Set.of(new Grant(s,Permission.OBSERVE)));var denied=new Principal("denied",Set.of());
        var service=new MetadataObservationService();
        rejects(()->service.discover(cat,denied,s));check(reads.get()==0);
        var metadata=service.discover(cat,viewer,s);
        check(metadata.shapes().size()==1&&metadata.projectionDigest().equals(projection.digest()));
        check(metadata.shapes().get(0).fields().get(0).name().equals("name")&&!metadata.toString().contains("Notebook"));
        wrong.set(true);rejects(()->service.discover(cat,viewer,s));wrong.set(false);
        block.set(true);
        var pool=Executors.newSingleThreadExecutor();
        try{
            var pending=pool.submit(()->service.discover(cat,viewer,s));check(started.await(10,TimeUnit.SECONDS));
            int before=reads.get();rejects(()->service.discover(cat,viewer,s));check(reads.get()==before);
            release.countDown();check(pending.get(10,TimeUnit.SECONDS).shapes().size()==1);
        }finally{release.countDown();pool.shutdownNow();}
        check(transport.calls==0);
        System.out.println("P8-A metadata service checks="+checks);
    }
}
