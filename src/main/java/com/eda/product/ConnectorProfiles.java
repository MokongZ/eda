package com.eda.product;

import com.eda.delivery.protocol.ReceiverProtocol;
import com.eda.delivery.protocol.PlatformWireV2.*;
import com.eda.domain.enums.AccessMode;
import com.eda.platform.*;
import com.eda.platform.PlatformPlanningV2.*;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Function;

/** Server-owned, immutable allowlisted reference connector profiles. No client endpoint or secret. */
public final class ConnectorProfiles {
    public enum Kind { SOURCE_FILE,SOURCE_HTTP,TARGET_FILE,TARGET_HTTP }
    public record Profile(String id,Kind kind,String scope,String producer,String root,String filename,
                          Integer port,String credentialRef,String physicalId,String partition){
        public Profile{
            label(id);Objects.requireNonNull(kind);
            boolean source=kind==Kind.SOURCE_FILE||kind==Kind.SOURCE_HTTP;
            boolean file=kind==Kind.SOURCE_FILE||kind==Kind.TARGET_FILE;
            if(source){bounded(scope,512);label(producer);check(physicalId==null&&partition==null,"source physical target not permitted");}
            else{label(physicalId);label(partition);check(scope==null&&producer==null,"target source scope not permitted");}
            if(file){
                bounded(root,4096);check(Path.of(root).isAbsolute(),"configured private absolute root required");
                check(port==null&&credentialRef==null,"file profile has HTTP fields");
                if(source)check(filename!=null&&filename.matches("[A-Za-z0-9_-]{1,80}\\.bin"),"configured immutable file required");
                else check(filename==null,"target must use private reference root");
            }else{
                check(root==null&&filename==null&&port!=null&&port>=1&&port<=65535,"numeric-loopback HTTP port required");
                check(credentialRef!=null&&credentialRef.matches("[A-Z][A-Z0-9_]{2,127}"),"server credential reference required");
            }
        }
        boolean source(){return kind==Kind.SOURCE_FILE||kind==Kind.SOURCE_HTTP;}
        String digest(){return hash("eda-p7-profile-v1",id,kind.name(),scope,producer,root,filename,port==null?null:port.toString(),credentialRef,physicalId,partition);}
    }
    public record UseGrant(String principal,String source,String scope,String target,String sourceProfile,String targetProfile){
        public UseGrant{bounded(principal,128);label(source);bounded(scope,512);label(target);label(sourceProfile);label(targetProfile);}
    }
    public record Enrollment(String source,String scope,String target,String sourceProfile,String targetProfile){
        public Enrollment{label(source);bounded(scope,512);label(target);label(sourceProfile);label(targetProfile);
            check(!target.equals("offline-fixture-v1"),"legacy fixture target reserved");}
    }
    public record Choice(String sourceProfile,Kind sourceKind,String targetProfile,Kind targetKind){}
    public record Resolved(Enrollment enrollment,Binding binding,String sourceProfileDigest,String targetProfileDigest,
                           String producer,String credentialRef){}
    private final Map<String,Profile> profiles;
    private final Set<UseGrant> acl;
    private final Function<String,String> secrets;
    public ConnectorProfiles(List<Profile> profiles,List<UseGrant> acl,Function<String,String> secrets){
        check(profiles!=null&&profiles.size()<=1000&&acl!=null&&acl.size()<=10000,"profile registry cap");
        Map<String,Profile> indexed=new LinkedHashMap<>();
        Set<String> targetEndpoints=new HashSet<>(),targetPartitions=new HashSet<>();
        for(Profile p:profiles){
            check(indexed.putIfAbsent(p.id(),p)==null,"duplicate trusted profile");
            if(!p.source()){
                String endpoint=p.kind==Kind.TARGET_FILE?"file:"+Path.of(p.root).normalize():"loopback:"+p.port;
                check(targetEndpoints.add(endpoint)&&targetPartitions.add(hash("p7-physical-partition",p.physicalId,p.partition)),
                        "aliased configured target endpoint or physical partition");
            }
        }
        this.profiles=Map.copyOf(indexed);this.acl=Set.copyOf(acl);this.secrets=Objects.requireNonNull(secrets);
        for(UseGrant g:this.acl){
            Profile src=indexed.get(g.sourceProfile()),dst=indexed.get(g.targetProfile());
            check(src!=null&&src.source()&&src.scope().equals(g.scope())&&dst!=null&&!dst.source(),"invalid trusted profile grant");
        }
    }
    private static void check(boolean b,String message){if(!b)throw new IllegalArgumentException(message);}
    private static void bounded(String value,int max){
        check(value!=null&&!value.isBlank()&&value.equals(value.strip())&&value.getBytes(java.nio.charset.StandardCharsets.UTF_8).length<=max
                &&value.codePoints().noneMatch(c->Character.isISOControl(c)||c>=0xd800&&c<=0xdfff),"invalid bounded identifier");
    }
    private static void label(String value){check(value!=null&&value.matches("[A-Za-z0-9_-]{1,128}"),"invalid identifier");}
    private static String hash(String domain,String... fields){
        var d=new ReceiverProtocol.Digester(domain);for(String s:fields)d.add(s);return d.finish();
    }
    private Profile profile(String id){Profile p=profiles.get(id);check(p!=null,"unavailable configured connector profile");return p;}
    private UseGrant use(String principal,Enrollment e){return new UseGrant(principal,e.source(),e.scope(),e.target(),e.sourceProfile(),e.targetProfile());}
    /** Exact runtime physical-profile ACL, independently of logical role/route grants. */
    public boolean canUse(String principal,Enrollment e){return acl.contains(use(principal,e));}
    /** Must be invoked after server-side SOURCE_ADMIN logical route grant. ACL before profile lookup. */
    public Resolved authorizeEnrollment(String principal,Enrollment e){
        check(canUse(principal,e),"physical connector profile use denied");return restore(e);
    }
    public List<Choice> choices(String principal,String source,String scope,String target){
        bounded(principal,128);label(source);bounded(scope,512);label(target);
        return acl.stream().filter(g->g.principal.equals(principal)&&g.source.equals(source)&&g.scope.equals(scope)&&g.target.equals(target))
                .sorted(Comparator.comparing(UseGrant::sourceProfile).thenComparing(UseGrant::targetProfile))
                .map(g->new Choice(g.sourceProfile,profile(g.sourceProfile).kind,g.targetProfile,profile(g.targetProfile).kind)).toList();
    }
    private String secret(Profile p){
        String s=secrets.apply(p.credentialRef);check(s!=null&&s.matches("[A-Za-z0-9_-]{16,512}"),"configured credential unavailable");return s;
    }
    /** Trusted registry only. No filesystem/network/credential resolver access until actual authorized operation. */
    public Resolved restore(Enrollment e){
        Profile src=profile(e.sourceProfile()),dst=profile(e.targetProfile());
        check(src.source()&&src.scope.equals(e.scope())&&!dst.source(),"profile/source scope or target direction mismatch");
        AccessMode mode=src.kind==Kind.SOURCE_FILE?AccessMode.BATCH:AccessMode.API;
        Route route=new Route(e.source,e.scope,mode,e.target,dst.physicalId,dst.partition);
        String sv=hash("eda-p7-source-v1",src.digest(),e.source,e.scope,mode.name());
        String tv=hash("eda-p7-target-v1",dst.digest(),e.target,dst.physicalId,dst.partition);
        String mv=hash("eda-p7-identity-map-v1",route.laneId());
        ReferenceSource source=scope->{
            check(scope.equals(e.scope),"configured exact source scope required");
            if(src.kind==Kind.SOURCE_FILE)return new ReferenceObservationV2.FileSource(Path.of(src.root),()->src.filename,e.source,e.scope,sv).readComplete(scope);
            return new ReferenceObservationV2.HttpSource(()->src.port,secret(src),e.source,e.scope,sv).readComplete(scope);
        };
        TargetTransport target=new TargetTransport(){
            private TargetTransport port(){
                return dst.kind==Kind.TARGET_FILE?new ReferenceFileTargetV2(Path.of(dst.root),route,false)
                        :new ReferenceHttpTargetV2(dst.port,secret(dst));
            }
            public Optional<TerminalEvidence> terminal(Claim claim){return port().terminal(claim);}
            public void claim(Claim claim){port().claim(claim);}
            public String apply(Claim claim,Batch batch){return port().apply(claim,batch);}
            public TerminalEvidence finish(Claim claim){return port().finish(claim);}
            public TerminalEvidence abort(Claim claim){return port().abort(claim);}
        };
        var binding=new Binding(new SourceRegistration(e.source,sv,mode,Set.of(e.scope),source),e.scope,
                new TargetRegistration(e.target,tv,dst.physicalId,dst.partition,target),
                new MapperRegistration(mv,(k,v)->v));
        return new Resolved(e,binding,src.digest(),dst.digest(),src.producer,dst.credentialRef==null?"private-file":dst.credentialRef);
    }
}
