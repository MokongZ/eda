package com.eda.product;

import com.eda.product.ConnectorProfiles.*;
import com.eda.platform.PlatformPlanningV2.*;
import com.eda.platform.JdbcPlatformLedger;
import java.sql.*;
import javax.sql.DataSource;
import java.util.*;
import java.util.function.Predicate;

/** P7-A PostgreSQL append-only route provisioning. No remote I/O inside registry transactions. */
public final class ManagedPlatformRegistry {
    private static final String VERSION="v2-p7a-registry-reference";
    private static final int MAX_ROUTES=1000,MAX_MAPPING_HISTORY=512;
    private static final long MAX_MAPPING_HEX=16L*1024*1024;
    public record RouteView(String laneId,String source,String scope,String mode,String target,
                            String sourceProfile,String targetProfile,String sourceVersion,String targetVersion,String mappingVersion){}
    private record Row(String lane,Enrollment enrollment,String mode,String physical,String partition,String sourceProfileDigest,
                       String targetProfileDigest,String sv,String tv,String mv,String storedSv,String storedTv,String storedMv,
                       String producer,String credentialRef,boolean checkpoint){}
    @FunctionalInterface private interface Work<T>{T run(Connection db)throws SQLException;}
    private final DataSource datasource;
    private final ConnectorProfiles profiles;
    private final boolean mappingManaged;
    public ManagedPlatformRegistry(DataSource datasource,ConnectorProfiles profiles){this(datasource,profiles,false);}
    public ManagedPlatformRegistry(DataSource datasource,ConnectorProfiles profiles,boolean mappingManaged){
        this.datasource=Objects.requireNonNull(datasource);this.profiles=Objects.requireNonNull(profiles);this.mappingManaged=mappingManaged;
    }
    private static void check(boolean ok,String message){if(!ok)throw new IllegalArgumentException(message);}
    private static PreparedStatement stmt(Connection db,String sql,Object... parameters)throws SQLException{
        PreparedStatement p=db.prepareStatement(sql);
        try{for(int i=0;i<parameters.length;i++)p.setObject(i+1,parameters[i]);return p;}
        catch(SQLException failure){p.close();throw failure;}
    }
    private static void insert(Connection db,String sql,Object... parameters)throws SQLException{
        try(var p=stmt(db,sql,parameters)){check(p.executeUpdate()==1,"registry row creation failed");}
    }
    private static String one(Connection db,String sql,Object... parameters)throws SQLException{
        try(var p=stmt(db,sql,parameters);var rs=p.executeQuery()){
            check(rs.next(),"registry marker not installed");String answer=rs.getString(1);check(!rs.next(),"registry marker ambiguity");return answer;
        }
    }
    private <T>T transaction(boolean write,Work<T> work){
        try(Connection db=datasource.getConnection()){
            check("PostgreSQL".equals(db.getMetaData().getDatabaseProductName()),"managed registry requires PostgreSQL");
            db.setAutoCommit(false);
            db.setTransactionIsolation(write?Connection.TRANSACTION_READ_COMMITTED:Connection.TRANSACTION_REPEATABLE_READ);
            try{
                check(JdbcPlatformLedger.SCHEMA_VERSION.equals(one(db,"SELECT version_name FROM eda_v2_schema_version WHERE singleton=1"))
                        &&"v2-p6-request-reference".equals(one(db,"SELECT version_name FROM eda_v2_p6_schema_version WHERE singleton=1")),
                        "validated P5/P6 migration required");
                check(VERSION.equals(one(db,"SELECT version_name FROM eda_v2_p7a_schema_version WHERE singleton=1"+(write?" FOR UPDATE":""))),
                        "validated P7-A migration required");
                String marker=one(db,"SELECT CASE WHEN to_regclass('eda_v2_p9b_schema_version') IS NOT NULL THEN 'yes' ELSE 'no' END");
                String definitions=one(db,"SELECT CASE WHEN to_regclass('eda_v2_mapping_definition') IS NOT NULL THEN 'yes' ELSE 'no' END");
                check(marker.equals(definitions)&&mappingManaged==marker.equals("yes"),"P9-B managed mapping mode/schema mismatch");
                if(mappingManaged)check("v2-p9b-mapping-reference".equals(one(db,"SELECT version_name FROM eda_v2_p9b_schema_version WHERE singleton=1")),
                        "validated P9-B mapping migration required");
                T result=work.run(db);db.commit();return result;
            }catch(SQLException|RuntimeException|Error failure){
                try{db.rollback();}catch(SQLException rollback){failure.addSuppressed(rollback);}throw failure;
            }
        }catch(SQLException failure){
            throw new IllegalStateException("registry SQL outcome unconfirmed; repeat exact same enrollment",failure);
        }
    }
    private static List<Row> rows(Connection db)throws SQLException{
        // Every route is managed in P7-A mode. No mixing static P6 and mutable unmanaged routes.
        check(one(db,"SELECT COUNT(*) FROM eda_v2_route").equals(one(db,"SELECT COUNT(*) FROM eda_v2_managed_route")),
                "unmanaged route present; explicit migration required");
        List<Row> results=new ArrayList<>();
        try(var p=stmt(db,"""
            SELECT m.lane_id,m.source_id,r.scope_key,m.target_id,m.source_profile,m.target_profile,
            s.access_mode,t.physical_identity,t.partition_id,m.source_profile_digest,m.target_profile_digest,
            m.source_version,m.target_version,m.mapping_version,sr.config_digest,tr.config_digest,mr.mapping_digest,
            sr.producer_subject,tr.credential_ref,cp.lane_id IS NOT NULL
            FROM eda_v2_managed_route m JOIN eda_v2_route r ON r.lane_id=m.lane_id
            JOIN eda_v2_source_identity s ON s.source_id=m.source_id
            JOIN eda_v2_target_identity t ON t.target_id=m.target_id
            JOIN eda_v2_source_registration sr ON sr.source_id=m.source_id AND sr.registration_version=m.source_version
            JOIN eda_v2_target_registration tr ON tr.target_id=m.target_id AND tr.registration_version=m.target_version
            JOIN eda_v2_mapping_registration mr ON mr.lane_id=m.lane_id AND mr.mapping_version=m.mapping_version
            LEFT JOIN eda_v2_checkpoint cp ON cp.lane_id=m.lane_id
            ORDER BY m.lane_id LIMIT 1001
            """);var rs=p.executeQuery()){
            while(rs.next()){
                check(results.size()<MAX_ROUTES,"managed route cap");
                results.add(new Row(rs.getString(1),new Enrollment(rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5),rs.getString(6)),
                        rs.getString(7),rs.getString(8),rs.getString(9),rs.getString(10),rs.getString(11),
                        rs.getString(12),rs.getString(13),rs.getString(14),rs.getString(15),rs.getString(16),rs.getString(17),
                        rs.getString(18),rs.getString(19),rs.getBoolean(20)));
            }
        }
        check(Long.toString(results.size()).equals(one(db,"SELECT COUNT(*) FROM eda_v2_managed_route")),"managed registry referential drift");
        return List.copyOf(results);
    }
    private Resolved restoreBase(Row row){
        Resolved resolved=profiles.restore(row.enrollment);Binding b=resolved.binding();var route=b.route();
        check(route.laneId().equals(row.lane)&&route.accessMode().name().equals(row.mode)&&route.physicalTargetId().equals(row.physical)
                &&route.partition().equals(row.partition)&&resolved.sourceProfileDigest().equals(row.sourceProfileDigest)
                &&resolved.targetProfileDigest().equals(row.targetProfileDigest)&&b.sourceVersion().equals(row.sv)
                &&b.targetVersion().equals(row.tv)&&row.sv.equals(row.storedSv)
                &&row.tv.equals(row.storedTv)&&row.mv.equals(row.storedMv)&&resolved.producer().equals(row.producer)
                &&resolved.credentialRef().equals(row.credentialRef)&&row.checkpoint,"immutable managed registry drift");
        return resolved;
    }
    // Keyed by exact serialized content, never by a user-supplied version alone.
    private final Map<String,MappingDraftV1.Compiled> cache=Collections.synchronizedMap(
            new LinkedHashMap<>(32,0.75f,true){
                @Override protected boolean removeEldestEntry(Map.Entry<String,MappingDraftV1.Compiled> entry){
                    return size()>32;
                }
            });

    private Map<String,Map<String,MappingDraftV1.Compiled>> definitions(Connection db)throws SQLException{
        return definitions(db,null,null);
    }

    private Map<String,Map<String,MappingDraftV1.Compiled>> definitions(Connection db,Row selected,Long sequence)throws SQLException{
        if(!mappingManaged)return Map.of();
        if(selected==null)check(Long.parseLong(one(db,"SELECT COUNT(*) FROM eda_v2_mapping_definition"))<=MAX_MAPPING_HISTORY
                &&Long.parseLong(one(db,"SELECT COALESCE(SUM(octet_length(definition_hex)),0) FROM eda_v2_mapping_definition"))<=MAX_MAPPING_HEX,
                "mapping history cap; explicit archive design required");
        Map<String,Map<String,MappingDraftV1.Compiled>> out=new HashMap<>();
        String sql="SELECT lane_id,mapping_version,definition_hex FROM eda_v2_mapping_definition";
        if(selected!=null)sql+=" WHERE lane_id=? AND (mapping_version=? OR mapping_version IN "+
                "(SELECT mapping_version FROM eda_v2_plan WHERE lane_id=? AND candidate_sequence=?))";
        Object[] args=selected==null?new Object[0]:new Object[]{selected.lane,selected.mv,selected.lane,sequence==null?0L:sequence};
        try(var p=stmt(db,sql+" ORDER BY lane_id,mapping_version LIMIT 513",args);
            var rs=p.executeQuery()){
            int count=0;long bytes=0;
            while(rs.next()){
                String lane=rs.getString(1),version=rs.getString(2),hex=rs.getString(3);
                check(++count<=MAX_MAPPING_HISTORY&&hex!=null&&hex.length()<=512*1024
                        &&(bytes+=hex.length())<=MAX_MAPPING_HEX,"mapping history cap");
                com.eda.delivery.protocol.ReceiverProtocol.requireDigest(lane);
                com.eda.delivery.protocol.ReceiverProtocol.requireDigest(version);
                var compiled=cache.get(hex);
                if(compiled==null){
                    compiled=MappingDraftV1.decode(HexFormat.of().parseHex(hex));
                    check(compiled.digest().equals(version),"immutable mapping definition digest mismatch");
                    cache.put(hex,compiled);
                }
                check(compiled.digest().equals(version),"immutable mapping definition digest mismatch");
                check(out.computeIfAbsent(lane,ignored->new HashMap<>()).putIfAbsent(version,compiled)==null,"mapping version collision");
            }
        }
        return out;
    }
    private static Resolved mapped(Resolved base,MappingDraftV1.Compiled mapping){
        Binding b=base.binding().withMapping(new MapperRegistration(mapping.digest(),mapping.mapping()));
        return new Resolved(base.enrollment(),b,base.sourceProfileDigest(),base.targetProfileDigest(),base.producer(),base.credentialRef());
    }
    private Resolved restore(Row row,Map<String,Map<String,MappingDraftV1.Compiled>> history){
        Resolved base=restoreBase(row);
        if(base.binding().mappingVersion().equals(row.mv))return base;
        var definition=history.getOrDefault(row.lane,Map.of()).get(row.mv);
        check(definition!=null,"active mapping definition missing");return mapped(base,definition);
    }
    private Catalog catalog(Connection db,String principal)throws SQLException{
        return catalog(db,principal,null,null);
    }
    public Catalog catalogForRoute(String principal,Selection selection,Long sequence){
        Objects.requireNonNull(principal);
        Objects.requireNonNull(selection);
        return transaction(false,db->catalog(db,principal,selection,sequence));
    }
    private Catalog catalog(Connection db,String principal,Selection selection,Long sequence)throws SQLException{
        var all=selection==null?definitions(db):null;
        List<Binding> active=new ArrayList<>(),historical=new ArrayList<>();
        for(Row row:rows(db)){
            if(principal!=null&&!profiles.canUse(principal,row.enrollment))continue;
            if(selection!=null&&!matches(row,selection))continue;
            var history=all==null?definitions(db,row,sequence):all;
            Resolved base=restoreBase(row);
            var versions=history.getOrDefault(row.lane,Map.of());
            Binding current;
            if(base.binding().mappingVersion().equals(row.mv))current=base.binding();
            else{
                var definition=versions.get(row.mv);check(definition!=null,"active mapping definition missing");
                current=mapped(base,definition).binding();historical.add(base.binding());
            }
            active.add(current);
            for(var entry:versions.entrySet())if(!entry.getKey().equals(row.mv)){
                check(!entry.getKey().equals(base.binding().mappingVersion()),"identity mapping version collision");
                historical.add(mapped(base,entry.getValue()).binding());
            }
        }
        return new Catalog(active,historical);
    }
    private static boolean matches(Row row,Selection selection){
        Enrollment e=row.enrollment;
        return e.source().equals(selection.sourceId()) && e.scope().equals(selection.scopeKey())
                && e.target().equals(selection.targetId()) && row.mode.equals(selection.mode().name());
    }
    private static RouteView view(Resolved r){
        Binding b=r.binding();var e=r.enrollment();return new RouteView(b.route().laneId(),e.source(),e.scope(),
                b.route().accessMode().name(),e.target(),e.sourceProfile(),e.targetProfile(),b.sourceVersion(),b.targetVersion(),b.mappingVersion());
    }
    /** Caller must have authorized exact logical route separately; physical ACL checked before profile lookup. */
    public RouteView enroll(String principal,Enrollment request){
        Resolved resolved=profiles.authorizeEnrollment(principal,request);
        return transaction(true,db->{
            List<Row> all=rows(db);
            for(Row row:all){
                Resolved old=restoreBase(row);
                if(row.enrollment.equals(request)){
                    check(view(old).equals(view(resolved)),"managed route version drift");return view(restore(row,definitions(db,row,null)));
                }
                check(!row.enrollment.source().equals(request.source())&&!row.enrollment.target().equals(request.target()),
                        "source/target logical ID already enrolled; P7-A append only");
            }
            check(all.size()<MAX_ROUTES,"managed route cap");
            Binding b=resolved.binding();var r=b.route();
            insert(db,"INSERT INTO eda_v2_source_identity VALUES(?,?)",r.sourceId(),r.accessMode().name());
            insert(db,"INSERT INTO eda_v2_source_registration VALUES(?,?,?,?,?)",r.sourceId(),b.sourceVersion(),b.sourceVersion(),resolved.producer(),resolved.sourceProfileDigest());
            insert(db,"INSERT INTO eda_v2_target_identity VALUES(?,?,?)",r.targetId(),r.physicalTargetId(),r.partition());
            insert(db,"INSERT INTO eda_v2_target_registration VALUES(?,?,?,?,?)",r.targetId(),b.targetVersion(),b.targetVersion(),"v2",resolved.credentialRef());
            insert(db,"INSERT INTO eda_v2_route VALUES(?,?,?,?)",r.laneId(),r.sourceId(),r.scopeKey(),r.targetId());
            insert(db,"INSERT INTO eda_v2_mapping_registration VALUES(?,?,?)",r.laneId(),b.mappingVersion(),b.mappingVersion());
            insert(db,"INSERT INTO eda_v2_checkpoint VALUES(?,?,0,0,NULL,NULL,NULL,NULL,NULL,NULL,0,0)",r.laneId(),r.sourceId());
            insert(db,"INSERT INTO eda_v2_managed_route VALUES(?,?,?,?,?,?,?,?,?,?)",r.laneId(),r.sourceId(),r.targetId(),
                    request.sourceProfile(),request.targetProfile(),resolved.sourceProfileDigest(),resolved.targetProfileDigest(),b.sourceVersion(),b.targetVersion(),b.mappingVersion());
            return view(resolved);
        });
    }
    public Catalog catalog(){
        return transaction(false,db->catalog(db,null));
    }
    public Catalog catalogForPrincipal(String principal){
        return transaction(false,db->catalog(db,principal));
    }
    public List<RouteView> list(String principal,Predicate<Selection> visible){
        return transaction(false,db->{
            List<RouteView> result=new ArrayList<>();
            for(Row row:rows(db)){
                if(!profiles.canUse(principal,row.enrollment))continue;
                var base=restoreBase(row);
                if(!visible.test(base.binding().selection()))continue;
                result.add(view(row.mv.equals(base.binding().mappingVersion())?base:restore(row,definitions(db,row,null))));
            }
            return List.copyOf(result);
        });
    }
    /** Trusted preview-confirmed service caller only; locks before active pointer change, no remote I/O. */
    public RouteView publishMapping(String principal,Selection selection,String expectedVersion,MappingDraftV1.Compiled compiled,
                                    MappingPublicationService.Confirmed confirmation){
        check(mappingManaged,"mapping management disabled");
        Objects.requireNonNull(compiled);Objects.requireNonNull(confirmation);
        var evidence=confirmation.evidence();
        check(principal.equals(confirmation.principal())&&expectedVersion.equals(evidence.currentMappingVersion())
                &&compiled.digest().equals(evidence.mappingVersion()),"preview confirmation identity mismatch");
        com.eda.delivery.protocol.ReceiverProtocol.requireDigest(expectedVersion);
        return transaction(true,db->{
            Row selected=null;Resolved current=null;
            for(Row row:rows(db)){
                if(!profiles.canUse(principal,row.enrollment)||!matches(row,selection))continue;
                Resolved restored=restore(row,definitions(db,row,null));
                if(restored.binding().selection().equals(selection)){selected=row;current=restored;break;}
            }
            check(selected!=null&&current!=null,"authorized mapping route unavailable");
            String lane=selected.lane;
            check(lane.equals(evidence.lane())&&selected.sv.equals(evidence.sourceRegistrationVersion()),"preview route/source version mismatch");
            // Same checkpoint lock as reservation/freeze. Compare complete observation against last successful source lineage.
            try(var statement=stmt(db,"SELECT successful_sequence,successful_source_ordinal,successful_source_revision,successful_source_registration_version,successful_source_digest FROM eda_v2_checkpoint WHERE lane_id=? FOR UPDATE",lane);
                var result=statement.executeQuery()){
                check(result.next(),"route checkpoint missing");
                if(result.getLong(1)>0){
                    long prior=result.getLong(2);
                    check(evidence.sourceRegistrationVersion().equals(result.getString(4))&&evidence.sourceOrdinal()>=prior,"source observation regressed");
                    if(evidence.sourceOrdinal()==prior)
                        check(evidence.sourceRevision().equals(result.getString(3))&&evidence.sourceProjectionDigest().equals(result.getString(5)),"source revision evidence drift");
                    else check(!evidence.sourceRevision().equals(result.getString(3)),"source revision reused");
                }
                check(!result.next(),"checkpoint ambiguous");
            }
            long now=Long.parseLong(one(db,"SELECT CAST(FLOOR(EXTRACT(EPOCH FROM clock_timestamp())) AS BIGINT)"));
            check(confirmation.expiresEpochSeconds()>=now&&confirmation.expiresEpochSeconds()-now<=300,"preview confirmation expired; preview again");
            check(expectedVersion.equals(selected.mv),"active mapping version changed; preview again");
            check("0".equals(one(db,"SELECT COUNT(*) FROM eda_v2_request WHERE lane_id=? AND state='RESERVED'",lane))
                    &&"0".equals(one(db,"SELECT COUNT(*) FROM eda_v2_plan WHERE lane_id=? AND state NOT IN ('CONFIRMED','ABORT_CONFIRMED')",lane)),
                    "route has pending reservation or plan");
            if(expectedVersion.equals(compiled.digest()))return view(current);
            var existing=one(db,"SELECT COUNT(*) FROM eda_v2_mapping_definition WHERE lane_id=? AND mapping_version=?",lane,compiled.digest());
            // P9-B does not reactivate inactive historical versions: avoids active pointer ABA.
            check("0".equals(existing),"historical mapping versions are immutable; reactivation requires future version-generation workflow");
            {
                String hex=HexFormat.of().formatHex(compiled.bytes());
                check(Long.parseLong(one(db,"SELECT COUNT(*) FROM eda_v2_mapping_definition"))<MAX_MAPPING_HISTORY
                        &&Long.parseLong(one(db,"SELECT COALESCE(SUM(octet_length(definition_hex)),0) FROM eda_v2_mapping_definition"))+hex.length()<=MAX_MAPPING_HEX,
                        "mapping version retention cap; no implicit eviction");
                insert(db,"INSERT INTO eda_v2_mapping_registration VALUES(?,?,?)",lane,compiled.digest(),compiled.digest());
                insert(db,"INSERT INTO eda_v2_mapping_definition VALUES(?,?,?)",lane,compiled.digest(),hex);
            }
            insert(db,"UPDATE eda_v2_managed_route SET mapping_version=? WHERE lane_id=? AND mapping_version=?",compiled.digest(),lane,expectedVersion);
            return view(mapped(restoreBase(selected),compiled));
        });
    }
    public List<Choice> choices(String principal,String source,String scope,String target){
        return profiles.choices(principal,source,scope,target);
    }
}
