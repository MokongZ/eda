import com.eda.delivery.protocol.PlatformWireV2.*;
import com.eda.domain.enums.AccessMode;
import com.eda.platform.PlatformPlanningV2.*;
import com.eda.platform.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

public class PlatformTwoPathSmoke {
    static int checks;
    static void check(boolean b){checks++;if(!b)throw new AssertionError("check "+checks);}
    static void rejects(Runnable r){try{r.run();}catch(IllegalArgumentException|IllegalStateException expected){checks++;return;}throw new AssertionError("expected rejection");}
    static Principal owner(Selection... selections){
        var grants=new HashSet<Grant>();for(var s:selections)for(var p:Permission.values())grants.add(new Grant(s,p));
        return new Principal("two-path-test",grants);
    }
    static Checkpoint run(Catalog catalog,Principal actor,Binding b,Checkpoint prior,int stage){
        FrozenRun run=catalog.plan(actor,b.selection(),prior,"stage-"+stage);
        Claim claim=run.claim(stage);catalog.claim(actor,run,claim,prior);
        for(Batch batch:run.manifest().batches()){catalog.apply(actor,run,claim,prior,batch);catalog.apply(actor,run,claim,prior,batch);}
        TerminalEvidence val=catalog.finish(actor,run,claim,prior);
        check(catalog.observe(actor,run,claim).orElseThrow().equals(val));
        int changes=run.manifest().batches().stream().mapToInt(batch->batch.events().size()).sum();
        check(changes==new int[]{6,7,1,0}[stage-1]);
        return catalog.confirm(actor,run,claim,prior,TerminalKind.FINISHED).after();
    }
    public static void main(String[] args)throws Exception{
        Path csvDir=Path.of(System.getenv("EDA_CSV_DIR")),fileRoot=Path.of(System.getenv("EDA_FILE_TARGET"));
        String csvScope="REF-CSV-0123456789abcdef",httpScope="REF-HTTP-0123456789abcdef";
        int[] ports=Arrays.stream(System.getenv("EDA_SOURCE_PORTS").split(",")).mapToInt(Integer::parseInt).toArray();
        check(ports.length==4);
        String sourceToken=System.getenv("EDA_SOURCE_TOKEN");
        AtomicInteger stage=new AtomicInteger(1);
        ReferenceObservationV2.FileSource fileSource=new ReferenceObservationV2.FileSource(csvDir,()->"stage-"+stage.get()+".bin","csv-source",csvScope,"src-v1");
        ReferenceObservationV2.HttpSource httpSource=new ReferenceObservationV2.HttpSource(()->ports[stage.get()-1],sourceToken,"http-source",httpScope,"src-v1");
        byte[] good=Files.readAllBytes(csvDir.resolve("stage-1.bin"));
        byte[] bad=good.clone();bad[bad.length-2]^=1;
        rejects(()->ReferenceObservationV2.decode(bad,"csv-source",csvScope,"src-v1"));
        rejects(()->ReferenceObservationV2.decode(Arrays.copyOf(good,good.length-1),"csv-source",csvScope,"src-v1"));
        rejects(()->ReferenceObservationV2.decode(good,"wrong-source",csvScope,"src-v1"));
        Path link=csvDir.resolve("bad-link.bin");Files.createSymbolicLink(link,csvDir.resolve("stage-1.bin"));
        rejects(()->new ReferenceObservationV2.FileSource(csvDir,()->"bad-link.bin","csv-source",csvScope,"src-v1").readComplete(csvScope));
        rejects(()->new ReferenceObservationV2.HttpSource(()->ports[0],"wrong-token-123456789","http-source",httpScope,"src-v1").readComplete(httpScope));
        rejects(()->new ReferenceObservationV2.HttpSource(()->ports[0],sourceToken,"wrong-source",httpScope,"src-v1").readComplete(httpScope));
        Route fileRoute=new Route("csv-source",csvScope,AccessMode.BATCH,"file-target","file-engine","partition-file");
        var fileTarget=new ReferenceFileTargetV2(fileRoot,fileRoute,true);
        var httpTarget=new ReferenceHttpTargetV2(Integer.parseInt(System.getenv("EDA_HTTP_TARGET_PORT")),System.getenv("EDA_HTTP_TARGET_TOKEN"));
        var a=new Binding(new SourceRegistration("csv-source","src-v1",AccessMode.BATCH,Set.of(csvScope),fileSource),csvScope,
                new TargetRegistration("file-target","target-v1","file-engine","partition-file",fileTarget),
                new MapperRegistration("map-v1",(k,v)->v));
        var b=new Binding(new SourceRegistration("http-source","src-v1",AccessMode.API,Set.of(httpScope),httpSource),httpScope,
                new TargetRegistration("http-target","target-v1","sqlite-engine","partition-http",httpTarget),
                new MapperRegistration("map-v1",(k,v)->v));
        Catalog catalog=new Catalog(List.of(a,b));Principal actor=owner(a.selection(),b.selection());
        Checkpoint ca=Checkpoint.initial(a.route()),cb=Checkpoint.initial(b.route());
        for(int n=1;n<=4;n++){
            stage.set(n);
            FullReferenceObservation x=fileSource.readComplete(csvScope),y=httpSource.readComplete(httpScope);
            check(x.ordinal()==n&&y.ordinal()==n&&x.sourceProjection().digest().equals(y.sourceProjection().digest()));
            for(var obs:List.of(x,y)){
                var entries=obs.sourceProjection().entries();
                var item=entries.get(Key.resource("catalog","InventoryItem","A").identity());
                check(item!=null&&item.payload().fields().get("quantity").value().toString().equals(n==1?"10":"11"));
                check(entries.containsKey(Key.resource("catalog","InventoryItem",n==1?"C":"D").identity())
                      &&!entries.containsKey(Key.resource("catalog","InventoryItem",n==1?"D":"C").identity()));
                var notes=entries.values().stream().filter(e->"L1".equals(e.key().relationId())).toList();
                check(notes.size()==1&&notes.get(0).payload().fields().get("note").value().equals(
                      n==1?"original":n==2?"updated":"relation-only edit"));
            }
            ca=run(catalog,actor,a,ca,n);cb=run(catalog,actor,b,cb,n);
            check(ca.projection().digest().equals(cb.projection().digest()));
            check(new ReferenceFileTargetV2(fileRoot,fileRoute,false).inspect().projection().digest().equals(ca.projection().digest()));
        }
        check(ca.successfulSequence()==4&&cb.successfulSequence()==4);
        System.out.println("Two-path integration checks="+checks);
        System.out.println("projection="+ca.projection().digest());
    }
}
