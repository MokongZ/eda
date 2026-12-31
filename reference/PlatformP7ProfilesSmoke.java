import com.eda.product.ConnectorProfiles;
import com.eda.product.ConnectorProfiles.*;
import com.eda.platform.PlatformPlanningV2.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Dependency-free guard/descriptor checks; no PostgreSQL/network/file path reads. */
public class PlatformP7ProfilesSmoke {
    static int checks;
    static void check(boolean b){checks++;if(!b)throw new AssertionError("check "+checks);}
    static void rejects(Runnable r){try{r.run();}catch(IllegalArgumentException|IllegalStateException expected){checks++;return;}throw new AssertionError("expected rejection");}
    public static void main(String[] args){
        var file=new Profile("csv",Kind.SOURCE_FILE,"inventory","producer", "/no-such-p7-source","r1.bin",null,null,null,null);
        var http=new Profile("http",Kind.SOURCE_HTTP,"inventory","producer",null,null,12345,"SOURCE_TOKEN",null,null);
        var target=new Profile("file",Kind.TARGET_FILE,null,null,"/no-such-p7-target",null,null,null,"file-storage","p1");
        var remote=new Profile("rest",Kind.TARGET_HTTP,null,null,null,null,23456,"TARGET_TOKEN","sqlite-storage","p2");
        var grant=new UseGrant("admin","src","inventory","dest","csv","file");
        var second=new UseGrant("admin","src2","inventory","dest2","http","rest");
        AtomicInteger secretReads=new AtomicInteger();
        var catalog=new ConnectorProfiles(List.of(file,http,target,remote),List.of(grant,second),ref->{secretReads.incrementAndGet();throw new AssertionError("secret lookup during registration");});
        var e=new Enrollment("src","inventory","dest","csv","file");
        var r=catalog.authorizeEnrollment("admin",e);
        check(catalog.canUse("admin",e));check(!catalog.canUse("other",e));
        rejects(()->catalog.authorizeEnrollment("other",e));
        rejects(()->catalog.authorizeEnrollment("admin",new Enrollment("src","inventory","dest","http","file")));
        check(catalog.choices("admin","src","inventory","dest").size()==1);
        check(catalog.choices("other","src","inventory","dest").isEmpty());
        check(catalog.choices("admin","src","wrong","dest").isEmpty());
        check(r.binding().sourceVersion().equals(catalog.restore(e).binding().sourceVersion()));
        check(r.binding().targetVersion().equals(catalog.restore(e).binding().targetVersion()));
        check(r.binding().route().accessMode().name().equals("BATCH"));
        var h=catalog.authorizeEnrollment("admin",new Enrollment("src2","inventory","dest2","http","rest"));
        check(h.binding().route().accessMode().name().equals("API"));
        check(h.sourceProfileDigest().length()==64&&h.targetProfileDigest().length()==64);
        check(new Catalog(List.of(r.binding(),h.binding())).currentBindings().size()==2);
        check(secretReads.get()==0);
        rejects(()->new Enrollment("src","inventory","offline-fixture-v1","csv","file"));
        rejects(()->new Profile("raw-url",Kind.SOURCE_HTTP,"inventory","producer",null,null,0,"TOKEN",null,null));
        rejects(()->new Profile("raw-file",Kind.SOURCE_FILE,"inventory","producer","relative","r.bin",null,null,null,null));
        rejects(()->new Profile("traversal",Kind.SOURCE_FILE,"inventory","producer","/tmp","../r.bin",null,null,null,null));
        rejects(()->new ConnectorProfiles(List.of(file,target,new Profile("alias",Kind.TARGET_FILE,null,null,"/no-such-p7-target/.",null,null,null,"other","p2")),List.of(),ref->null));
        var drifted=new ConnectorProfiles(List.of(new Profile("csv",Kind.SOURCE_FILE,"inventory","producer","/no-such-other","r1.bin",null,null,null,null),target),List.of(grant),ref->null);
        check(!drifted.restore(e).binding().sourceVersion().equals(r.binding().sourceVersion()));
        System.out.println("P7 profile guard/immutable descriptor tests="+checks);
    }
}
