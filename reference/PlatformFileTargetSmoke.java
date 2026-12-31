package com.eda.platform;

import com.eda.delivery.protocol.PlatformWireV2.*;
import com.eda.domain.enums.AccessMode;
import com.eda.domain.model.CanonicalTypedValue;
import com.eda.domain.model.CanonicalTypedValue.Type;
import com.eda.platform.PlatformPlanningV2.*;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

public class PlatformFileTargetSmoke {
    static final Route ROUTE=new Route("source","scope",AccessMode.BATCH,"file-target","file-engine","partition");
    static final Key KEY=Key.resource("catalog","Item","A");
    static int checks;
    static void check(boolean b){checks++;if(!b)throw new AssertionError("check "+checks);}
    static void rejects(Runnable r){try{r.run();}catch(IllegalArgumentException|IllegalStateException expected){checks++;return;}throw new AssertionError("expected rejection");}
    static ProjectionPayload value(String v){return ProjectionPayload.encode(Map.of("name",new CanonicalTypedValue(Type.STRING,v)));}
    static Projection projection(String v){return new Projection(List.of(new Entry(KEY,value(v))));}
    static Claim initial(long epoch){
        Projection next=projection("Pen");
        Plan p=new Plan(ROUTE,"sv","tv","map","r1","a".repeat(64),0,null,next.digest());
        Event e=new Event(p,1,"one",KEY,Operation.CREATE,null,value("Pen"));
        return new Claim(new Manifest(p,1,"one",List.of(new Batch(0,List.of(e)))),epoch);
    }
    static Claim change(long seq,long epoch,long success,String from,String to){return change(seq,epoch,success,from,to,"batch-"+seq);}
    static Claim change(long seq,long epoch,long success,String from,String to,String batchId){
        Projection old=projection(from),next=projection(to);
        Plan p=new Plan(ROUTE,"sv","tv","map","r2","b".repeat(64),success,old.digest(),next.digest());
        List<Batch> batches=from.equals(to)?List.of():List.of(new Batch(0,List.of(new Event(p,seq,batchId,KEY,
                Operation.UPDATE,value(from).digest(),value(to)))));
        return new Claim(new Manifest(p,seq,batchId,batches),epoch);
    }
    static void stage(ReferenceFileTargetV2 t,Claim c){t.claim(c);for(Batch b:c.manifest().batches())check(t.apply(c,b).equals(b.digest()));}
    static void worker(String[] args){
        try{
            var t=new ReferenceFileTargetV2(Path.of(args[1]),ROUTE,false);
            t.claim(initial(Long.parseLong(args[2])));
            System.out.println("claimed");
        }catch(IllegalArgumentException rejected){System.out.println("stale or rejected");}
    }
    public static void main(String[] args)throws Exception{
        if(args.length>0){worker(args);return;}
        Path root=Files.createTempDirectory("file-target-test-");
        try{
            var dir=root.resolve("normal");
            var t=new ReferenceFileTargetV2(dir,ROUTE,true);
            Claim c1=initial(1);stage(t,c1);
            check(t.inspect().projection().entries().isEmpty());
            TerminalEvidence first=t.finish(c1);
            var reopened=new ReferenceFileTargetV2(dir,ROUTE,false);
            check(reopened.terminal(c1).orElseThrow().equals(first));
            check(reopened.inspect().projection().digest().equals(projection("Pen").digest()));
            check(reopened.finish(c1).equals(first));
            Claim c2=change(2,2,1,"Pen","Note","one"); // Same batch ID on a different sequence is valid.
            stage(reopened,c2);
            var abort=reopened.abort(c2);check(abort.committedSuccessSequence()==1&&reopened.inspect().consumed()==2);
            check(reopened.inspect().projection().digest().equals(projection("Pen").digest()));
            Claim c3=change(3,3,1,"Pen","Note");stage(reopened,c3);reopened.finish(c3);
            Claim c4=change(4,4,3,"Note","Note");stage(reopened,c4);reopened.finish(c4);
            check(reopened.inspect().successful()==4&&reopened.inspect().projection().digest().equals(projection("Note").digest()));

            var pre=root.resolve("pre");
            var p=new ReferenceFileTargetV2(pre,ROUTE,true);stage(p,c1);
            var beforeFault=new ReferenceFileTargetV2(pre,ROUTE,false,point->{if(point==ReferenceFileTargetV2.FaultPoint.BEFORE_RENAME)throw new IOException("test before rename");});
            rejects(()->beforeFault.finish(c1));
            var beforeRecovered=new ReferenceFileTargetV2(pre,ROUTE,false);
            check(beforeRecovered.terminal(c1).isEmpty()&&beforeRecovered.inspect().projection().entries().isEmpty());
            beforeRecovered.finish(c1);

            var post=root.resolve("post");
            var q=new ReferenceFileTargetV2(post,ROUTE,true);stage(q,c1);
            var afterFault=new ReferenceFileTargetV2(post,ROUTE,false,point->{if(point==ReferenceFileTargetV2.FaultPoint.AFTER_RENAME)throw new IOException("test after rename");});
            rejects(()->afterFault.finish(c1));
            var afterRecovered=new ReferenceFileTargetV2(post,ROUTE,false);
            check(afterRecovered.terminal(c1).orElseThrow().kind()==TerminalKind.FINISHED);
            check(afterRecovered.inspect().terminalCount()==1&&afterRecovered.inspect().projection().digest().equals(projection("Pen").digest()));

            // Actual two independent JVMs contend for one stable file lock and immutable plan.
            var multi=root.resolve("multiprocess");new ReferenceFileTargetV2(multi,ROUTE,true);
            String executable=Path.of(System.getProperty("java.home"),"bin","java").toString(),cp=System.getProperty("java.class.path");
            Process low=new ProcessBuilder(executable,"-cp",cp,PlatformFileTargetSmoke.class.getName(),"worker",multi.toString(),"1").redirectErrorStream(true).start();
            Process high=new ProcessBuilder(executable,"-cp",cp,PlatformFileTargetSmoke.class.getName(),"worker",multi.toString(),"2").redirectErrorStream(true).start();
            check(low.waitFor(15,java.util.concurrent.TimeUnit.SECONDS)&&high.waitFor(15,java.util.concurrent.TimeUnit.SECONDS));
            check(low.exitValue()==0&&high.exitValue()==0);
            var recovered=new ReferenceFileTargetV2(multi,ROUTE,false);check(recovered.inspect().epoch()==2);
            rejects(()->recovered.apply(c1,c1.manifest().batches().get(0)));
            Claim newer=initial(2);recovered.apply(newer,newer.manifest().batches().get(0));recovered.finish(newer);
            check(recovered.inspect().successful()==1);

            var bad=root.resolve("bad");var corrupt=new ReferenceFileTargetV2(bad,ROUTE,true);stage(corrupt,c1);corrupt.finish(c1);
            Path state=bad.resolve("target-state.bin");byte[] damaged=Files.readAllBytes(state);damaged[damaged.length-2]^=1;Files.write(state,damaged);
            rejects(()->new ReferenceFileTargetV2(bad,ROUTE,false));
            Route wrong=new Route("source","scope",AccessMode.BATCH,"other","file-engine","partition");
            rejects(()->new ReferenceFileTargetV2(dir,wrong,false));
            System.out.println("PlatformFileTargetSmoke checks="+checks+"; actual local atomic file state, faults & multi-process lock");
        }finally{
            try(var paths=Files.walk(root)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}
        }
    }
}
