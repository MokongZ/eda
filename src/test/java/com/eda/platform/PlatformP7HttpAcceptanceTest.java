package com.eda.platform;

import com.eda.EdaApplication;
import com.eda.delivery.protocol.PlatformWireV2.*;
import com.eda.domain.model.CanonicalTypedValue;
import com.eda.domain.model.CanonicalTypedValue.Type;
import com.eda.platform.PlatformPlanningV2.*;
import com.eda.product.ConnectorProfiles;
import com.eda.product.MappingDraftV1;
import com.eda.product.MappingDraftV1.*;
import com.eda.product.BusinessMetadataV1.*;
import com.eda.product.LowCodeMappingV1.*;
import com.eda.product.ConnectorProfiles.*;
import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.context.WebServerApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.sql.*;
import java.time.Duration;
import java.util.*;
import java.io.*;
import static org.junit.jupiter.api.Assertions.*;

/** Opt-in actual Spring HTTP + disposable PostgreSQL P7 enrollment + metadata + P6 business delivery. */
@EnabledIfEnvironmentVariable(named="EDA_P7_HTTP_ACCEPTANCE",matches="true")
class PlatformP7HttpAcceptanceTest {
    @TempDir Path root;
    private static final String SOURCE="managed-source",SCOPE="inventory",TARGET="managed-target";
    private static final String QUERY="source="+SOURCE+"&scope="+SCOPE+"&target="+TARGET;
    private static final String WITH_MODE=QUERY+"&mode=BATCH";
    private static final String KEY="p7-http-accept-00001";
    private static String env(String key){return Objects.requireNonNull(System.getenv(key),"missing "+key);}
    private static void sql(Connection c,String sql,Object... values)throws SQLException{
        try(PreparedStatement p=c.prepareStatement(sql)){for(int i=0;i<values.length;i++)p.setObject(i+1,values[i]);p.execute();}
    }
    private static void migrate(Connection c,String file)throws Exception{
        var buf=new StringBuilder();
        for(String l:Files.readAllLines(Path.of("docs/migrations",file)))if(!l.stripLeading().startsWith("--"))buf.append(l).append('\n');
        for(String statement:buf.toString().split(";"))if(!statement.isBlank())sql(c,statement);
    }
    private static void provision(String url,String user,String pass,boolean mapping)throws Exception{
        if(!url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]{1,5}/eda_ref_[A-Za-z0-9_]{1,40}"))
            throw new IllegalArgumentException("disposable localhost eda_ref_* PostgreSQL only");
        try(Connection c=DriverManager.getConnection(url,user,pass)){
            c.setAutoCommit(false);
            try{
                assertEquals("PostgreSQL",c.getMetaData().getDatabaseProductName());
                try(var stmt=c.createStatement();var rs=stmt.executeQuery("SELECT current_database(),current_schema()")){
                    assertTrue(rs.next());assertTrue(rs.getString(1).matches("eda_ref_[A-Za-z0-9_]{1,40}"));assertEquals("public",rs.getString(2));
                }
                try(var stmt=c.createStatement();var rs=stmt.executeQuery("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='public'")){
                    assertTrue(rs.next());assertEquals(0L,rs.getLong(1),"test database must be empty");
                }
                migrate(c,"V2-P1-DRAFT.sql");sql(c,"INSERT INTO eda_v2_schema_version VALUES(1,?,clock_timestamp())",JdbcPlatformLedger.SCHEMA_VERSION);
                migrate(c,"V2-P6-DRAFT.sql");migrate(c,"V2-P7A-DRAFT.sql");if(mapping)migrate(c,"V2-P9B-DRAFT.sql");
                migrate(c,"V2-STAGE1-CONTROL-DRAFT.sql");c.commit();
            }catch(Exception|Error e){c.rollback();throw e;}
        }
    }
    private static String sha(byte[] b)throws Exception{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));}
    private static void bytes(DataOutputStream out,byte[] b)throws IOException{out.writeInt(b.length);out.write(b);}
    private static void text(DataOutputStream out,String s)throws IOException{bytes(out,s.getBytes(StandardCharsets.UTF_8));}
    private static byte[] frame(Binding binding,Projection projection)throws Exception{
        ByteArrayOutputStream body=new ByteArrayOutputStream();
        try(DataOutputStream out=new DataOutputStream(body)){
            text(out,"eda-reference-source-body-v2");text(out,SOURCE);text(out,SCOPE);text(out,binding.sourceVersion());
            out.writeLong(1);text(out,"r1");bytes(out,PlatformStoredCodec.encodeProjection(projection));text(out,projection.digest());
        }
        byte[] raw=body.toByteArray();ByteArrayOutputStream frame=new ByteArrayOutputStream();
        try(DataOutputStream out=new DataOutputStream(frame)){
            text(out,"eda-reference-source-frame-v2");bytes(out,raw);text(out,sha(raw));
        }
        return frame.toByteArray();
    }
    private static void token(Map<String,Object> p,int i,String principal,String token)throws Exception{
        String prefix="eda.security.tokens["+i+"].";
        p.put(prefix+"principal-id",principal);p.put(prefix+"sha256",sha(token.getBytes(StandardCharsets.UTF_8)));
        String[] roles=i==2?new String[]{"OPERATOR"}:new String[]{"SOURCE_ADMIN","INGESTOR","OPERATOR","OBSERVER"};
        for(int n=0;n<roles.length;n++)p.put(prefix+"roles["+n+"]",roles[n]);
        p.put(prefix+"grants[0].source",SOURCE);p.put(prefix+"grants[0].scope",SCOPE);p.put(prefix+"grants[0].target",TARGET);
    }
    @Test void configuredProfileEnrollmentMetadataAndRealDelivery()throws Exception{
        String url=env("EDA_REF_PG_URL"),user=env("EDA_REF_PG_USER"),pass=env("EDA_REF_PG_PASSWORD");
        boolean mapping="true".equals(System.getenv("EDA_P9_HTTP_ACCEPTANCE"));
        provision(url,user,pass,mapping);
        Path source=Files.createDirectory(root.resolve("source"),PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Path target=root.resolve("target");
        var sp=new Profile("csv",Kind.SOURCE_FILE,SCOPE,"producer",source.toString(),"r1.bin",null,null,null,null);
        var tp=new Profile("file",Kind.TARGET_FILE,null,null,target.toString(),null,null,null,"office-file","p1");
        var grant=new UseGrant("p7-owner",SOURCE,SCOPE,TARGET,"csv","file");
        var profiles=new ConnectorProfiles(List.of(sp,tp),List.of(grant),ref->{throw new AssertionError("unexpected credential resolution");});
        Binding binding=profiles.authorizeEnrollment("p7-owner",new Enrollment(SOURCE,SCOPE,TARGET,"csv","file")).binding();
        Projection expected=new Projection(List.of(new Entry(Key.resource("catalog","Item","N1"),
            ProjectionPayload.encode(Map.of("name",new CanonicalTypedValue(Type.STRING,"Notebook"))))));
        Files.write(source.resolve("r1.bin"),frame(binding,expected),StandardOpenOption.CREATE_NEW);
        new ReferenceFileTargetV2(target,binding.route(),true);
        Map<String,Object> p=new HashMap<>();
        p.put("spring.datasource.url",url);p.put("spring.datasource.username",user);p.put("spring.datasource.password",pass);
        p.put("spring.datasource.driver-class-name","org.postgresql.Driver");
        p.put("spring.sql.init.mode","never");
        p.put("server.address","127.0.0.1");p.put("server.port","0");
        p.put("eda.fixture-mode","true");p.put("eda.fixture-queue-auto","false");p.put("eda.drop.auto-extract","false");p.put("eda.schedule.enabled","false");
        p.put("eda.security.allow-test-fixture","false");p.put("eda.platform-v2.enabled","true");p.put("eda.platform-v2.managed-registry","true");
        p.put("eda.platform-v2.retention.recent-plans","0");
        p.put("eda.platform-v2.retention.max-requests","2");
        p.put("eda.platform-v2.mapping-management",Boolean.toString(mapping));
        p.put("eda.snapshot.store-dir",root.resolve("snapshots").toString());p.put("eda.snapshot.drop-dir",root.resolve("drop").toString());
        String a="eda.platform-v2.registry.profiles[0].",b="eda.platform-v2.registry.profiles[1].",g="eda.platform-v2.registry.profile-grants[0].";
        p.put(a+"id","csv");p.put(a+"kind","SOURCE_FILE");p.put(a+"scope",SCOPE);p.put(a+"producer","producer");p.put(a+"root",source.toString());p.put(a+"filename","r1.bin");
        p.put(b+"id","file");p.put(b+"kind","TARGET_FILE");p.put(b+"root",target.toString());p.put(b+"physical-id","office-file");p.put(b+"partition","p1");
        p.put(g+"principal","p7-owner");p.put(g+"source",SOURCE);p.put(g+"scope",SCOPE);p.put(g+"target",TARGET);p.put(g+"source-profile","csv");p.put(g+"target-profile","file");
        String owner=UUID.randomUUID().toString(),other=UUID.randomUUID().toString();
        token(p,0,"p7-owner",owner);token(p,1,"p7-other",other);
        String operator=UUID.randomUUID().toString();
        token(p,2,"p7-owner",operator);
        StandardEnvironment environment=new StandardEnvironment();environment.getPropertySources().addFirst(new MapPropertySource("p7-test-config",p));
        try(var context=new SpringApplicationBuilder(EdaApplication.class).environment(environment).run()){
            String base="http://127.0.0.1:"+((WebServerApplicationContext)context).getWebServer().getPort();
            HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();ObjectMapper json=new ObjectMapper();
            var ui=send(client,base+"/platform-ui.html","GET",null,null);
            assertEquals(200,ui.statusCode());assertTrue(ui.headers().firstValue("Content-Security-Policy").orElseThrow().contains("frame-ancestors 'none'"));
            for(String asset:List.of("/console/index.html","/console/app.js","/console/app.css")){
                var consoleAsset=send(client,base+asset,"GET",null,null);
                assertEquals(200,consoleAsset.statusCode(),"missing "+asset+"; run npm --prefix frontend run build before PG acceptance");
                assertEquals("default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'",
                        consoleAsset.headers().firstValue("Content-Security-Policy").orElseThrow());
                assertEquals("no-store",consoleAsset.headers().firstValue("Cache-Control").orElseThrow());
            }
            assertEquals(401,send(client,base+"/api/control","GET",null,null).statusCode());
            assertEquals(401,send(client,base+"/api/platform/v2/registry/routes","GET",null,null).statusCode());
            String api=base+"/api/platform/v2/";
            assertEquals(0,ok(json,send(client,api+"registry/choices?"+QUERY,"GET",other,null)).size());
            assertEquals(1,ok(json,send(client,api+"registry/choices?"+QUERY,"GET",owner,null)).size());
            String register=api+"registry/routes?"+QUERY+"&sourceProfile=csv&targetProfile=file";
            assertEquals(400,send(client,register,"POST",other,null).statusCode());
            assertEquals(0,ok(json,send(client,api+"registry/routes","GET",owner,null)).size());
            JsonNode enrolled=ok(json,send(client,register,"POST",owner,null));
            assertEquals(binding.route().laneId(),enrolled.get("laneId").asText());
            assertEquals(enrolled,ok(json,send(client,register,"POST",owner,null)));
            assertEquals(0,ok(json,send(client,api+"registry/routes","GET",other,null)).size());
            assertEquals(1,ok(json,send(client,api+"registry/routes","GET",owner,null)).size());
            assertEquals(1,ok(json,send(client,api+"registry/routes","GET",operator,null)).size());
            assertEquals(403,send(client,register,"POST",operator,null).statusCode());
            var metadata=ok(json,send(client,api+"metadata?"+WITH_MODE,"POST",owner,null));
            assertEquals(expected.digest(),metadata.get("projectionDigest").asText());
            assertEquals(1,metadata.get("shapes").size());assertFalse(metadata.toString().contains("Notebook"));
            assertEquals(400,send(client,api+"metadata?"+WITH_MODE,"POST",other,null).statusCode());
            assertEquals(400,send(client,api+"requests?"+WITH_MODE,"POST",other,KEY).statusCode());
            JsonNode frozen=ok(json,send(client,api+"requests?"+WITH_MODE,"POST",owner,KEY));
            assertEquals("FROZEN",frozen.get("state").asText());
            String pending=api+"requests/pending?"+WITH_MODE;
            assertEquals(frozen,ok(json,send(client,pending,"GET",operator,null)).get(0));
            assertEquals(0,ok(json,send(client,api+"requests/pending-reservation?"+WITH_MODE,"GET",operator,null)).size());
            var terminal=ok(json,send(client,api+"requests/"+frozen.get("runId").asText()+"/resume?"+WITH_MODE+"&sequence=1&operation=EXECUTE","POST",owner,null));
            assertEquals("FINISHED",terminal.get("terminalKind").asText());
            assertEquals(0,ok(json,send(client,pending,"GET",operator,null)).size());
            var cp=context.getBean(JdbcPlatformLedger.class).loadCheckpoint(binding.route());
            var actual=new ReferenceFileTargetV2(target,binding.route(),false).inspect();
            assertEquals(1,cp.successfulSequence());assertEquals(1,actual.successful());
            assertEquals(expected.digest(),actual.projection().digest());assertEquals(cp.projection().digest(),actual.projection().digest());
            var lineage=ok(json,send(client,api+"requests/"+frozen.get("runId").asText()+"/lineage?"+WITH_MODE+"&sequence=1","GET",owner,null));
            assertEquals("VERIFIED_LOCAL_LEDGER",lineage.get("evidenceState").asText());assertEquals("NOT_EVALUATED",lineage.get("qualityState").asText());
            assertFalse(lineage.toString().contains("Notebook"));
            assertEquals(frozen.get("runId").asText(),lineage.get("runId").asText());
            assertEquals(binding.route().laneId(),lineage.get("laneId").asText());assertEquals(1,lineage.get("sequence").asLong());
            assertEquals(binding.sourceVersion(),lineage.get("sourceRegistrationVersion").asText());
            assertEquals(binding.mappingVersion(),lineage.get("mappingVersion").asText());
            assertEquals(expected.digest(),lineage.get("sourceProjectionDigest").asText());
            assertEquals(expected.digest(),lineage.get("nextTargetProjectionDigest").asText());
            assertEquals(expected.digest(),lineage.get("committedProjectionDigest").asText());
            assertEquals(terminal.get("receiptId").asText(),lineage.get("receiptId").asText());
            if(!mapping){
                String control=base+"/api/control";
                var otherWs=ok(json,send(client,control,"GET",other,null));
                assertEquals(0,otherWs.get("routes").size());
                var operatorWs=ok(json,send(client,control,"GET",operator,null));
                assertEquals(1,operatorWs.get("routes").size());
                var ownerWs=ok(json,send(client,control,"GET",owner,null));
                assertEquals(1,ownerWs.get("routes").size());
                assertEquals("platform-v2",ownerWs.get("routes").get(0).get("engine").asText());
                String draftJson="{\"route\":{\"engine\":\"platform-v2\",\"source\":\""+SOURCE+"\",\"scope\":\""+SCOPE
                        +"\",\"mode\":\"BATCH\",\"target\":\""+TARGET+"\"},\"title\":\"Managed Inventory\",\"description\":\"pg control test\",\"expected\":0}";
                assertEquals(403,sendJson(client,control+"/pipelines",operator,draftJson,null).statusCode());
                var created=ok(json,sendJson(client,control+"/pipelines",owner,draftJson,null));
                String pid=created.get("id").asText();
                // Cross-principal lookup normalizes revoked/absent profile grants to 404 (not 400).
                assertEquals(404,send(client,control+"/pipelines/"+pid+"/history","GET",other,null).statusCode());
                var publishedPipeline=ok(json,send(client,control+"/pipelines/"+pid+"/publish?expected=1","POST",owner,null));
                assertEquals(2,publishedPipeline.get("active").asInt());
                String req1=UUID.randomUUID().toString();
                String launchJson="{\"requestId\":\""+req1+"\",\"version\":2}";
                var launched=ok(json,sendJson(client,control+"/pipelines/"+pid+"/runs",owner,launchJson,null));
                assertEquals("FINISHED",launched.get("result").get("state").asText());
                assertEquals(2,launched.get("result").get("sequence").asLong());
                var replayLaunch=ok(json,sendJson(client,control+"/pipelines/"+pid+"/runs",owner,launchJson,null));
                assertEquals(launched.get("result").get("nativeId").asText(),replayLaunch.get("result").get("nativeId").asText());
                assertEquals(2,replayLaunch.get("result").get("sequence").asLong());
                // Operator-only principal (no OBSERVER) does NOT receive forged OBSERVE access to historical runs:
                // finished history reports HISTORICAL while active pending runs expose live state and recovery.
                var opRunsBefore=ok(json,send(client,control+"/pipelines/"+pid+"/runs","GET",operator,null));
                assertEquals(1,opRunsBefore.size());
                assertEquals("HISTORICAL",opRunsBefore.get(0).get("result").get("state").asText());
                var reconciledHistorical=ok(json,send(client,control+"/pipelines/"+pid+"/runs/"+req1+"/recover?action=RECONCILE","POST",operator,null));
                assertEquals("HISTORICAL",reconciledHistorical.get("result").get("state").asText());
                // Simulate a FROZEN v2 run whose control-plane row was interrupted before native_id backfill.
                // Prove operator-only principal can recover via RECONCILE (finding owner's key & backfilling native_id),
                // then see live FROZEN state, and owner can RESUME to FINISHED cleanly.
                String interruptedReq=UUID.randomUUID().toString();
                var d=new com.eda.delivery.protocol.ReceiverProtocol.Digester("eda-pipeline-run-key-v1");
                d.add(pid);d.add(interruptedReq);
                String frozenKey="pl_"+d.finish().substring(0,40);
                var preFrozen=ok(json,send(client,api+"requests?"+WITH_MODE,"POST",owner,frozenKey));
                assertEquals("FROZEN",preFrozen.get("state").asText());
                assertEquals(3,preFrozen.get("sequence").asLong());
                try(Connection c=DriverManager.getConnection(url,user,pass)){
                    sql(c,"INSERT INTO eda_pipeline_run(pipeline_id,id,revision,actor) VALUES(?,?,2,'p7-owner')",pid,interruptedReq);
                }
                var opReconciled=ok(json,send(client,control+"/pipelines/"+pid+"/runs/"+interruptedReq+"/recover?action=RECONCILE","POST",operator,null));
                assertEquals("FROZEN",opReconciled.get("result").get("state").asText());
                assertEquals(preFrozen.get("runId").asText(),opReconciled.get("result").get("nativeId").asText());
                assertEquals(3,opReconciled.get("result").get("sequence").asLong());
                var opRunsLive=ok(json,send(client,control+"/pipelines/"+pid+"/runs","GET",operator,null));
                assertEquals(2,opRunsLive.size());
                assertEquals("FROZEN",opRunsLive.get(0).get("result").get("state").asText());
                assertEquals("HISTORICAL",opRunsLive.get(1).get("result").get("state").asText());
                var recovered=ok(json,send(client,control+"/pipelines/"+pid+"/runs/"+interruptedReq+"/recover?action=RESUME","POST",owner,null));
                assertEquals("FINISHED",recovered.get("result").get("state").asText());
                assertEquals(3,recovered.get("result").get("sequence").asLong());
                assertEquals(preFrozen.get("runId").asText(),recovered.get("result").get("nativeId").asText());
                assertEquals(3,context.getBean(JdbcPlatformLedger.class).loadCheckpoint(binding.route()).successfulSequence());
                assertEquals(3,new ReferenceFileTargetV2(target,binding.route(),false).inspect().successful());
                assertEquals(2,ok(json,send(client,control+"/pipelines/"+pid+"/runs","GET",owner,null)).size());
                assertEquals(2,ok(json,send(client,control+"/pipelines/"+pid+"/history","GET",owner,null)).size());
                var disabled=ok(json,send(client,control+"/pipelines/"+pid+"/disable?expected=2","POST",owner,null));
                assertNull(disabled.get("active"));
                if("true".equals(System.getenv("EDA_LIVE_BROWSER_E2E"))){
                    String npx=Objects.requireNonNullElse(System.getenv("EDA_NPX_BIN"),"npx");
                    var pb=new ProcessBuilder(npx,"playwright","test","tests/live.spec.ts")
                            .directory(Path.of("frontend").toFile())
                            .redirectErrorStream(true);
                    pb.environment().put("EDA_LIVE_BASE_URL",base);
                    pb.environment().put("EDA_LIVE_TOKEN",owner);
                    var proc=pb.start();
                    proc.getOutputStream().close();
                    String output=new String(proc.getInputStream().readAllBytes(),StandardCharsets.UTF_8);
                    assertEquals(0,proc.waitFor(),"live Playwright E2E against Spring+PG failed:\n"+output);
                    assertEquals(4,context.getBean(JdbcPlatformLedger.class).loadCheckpoint(binding.route()).successfulSequence());
                    assertEquals(4,new ReferenceFileTargetV2(target,binding.route(),false).inspect().successful());
                }
            }
            if(mapping){
                String control=base+"/api/control";
                String draftJson="{\"route\":{\"engine\":\"platform-v2\",\"source\":\""+SOURCE+"\",\"scope\":\""+SCOPE
                        +"\",\"mode\":\"BATCH\",\"target\":\""+TARGET+"\"},\"title\":\"Drift Check\",\"description\":\"before remap\",\"expected\":0}";
                String driftPid=ok(json,sendJson(client,control+"/pipelines",owner,draftJson,null)).get("id").asText();
                assertEquals(2,ok(json,send(client,control+"/pipelines/"+driftPid+"/publish?expected=1","POST",owner,null)).get("active").asInt());
                Shape shape=Shape.of(Key.resource("catalog","Item","N1"));
                var draft=new MappingDraftV1(new ModelDraft("source-model",List.of(new EntitySpec(shape,List.of(new FieldSpec("name",Type.STRING,true,false))))),
                        new ModelDraft("target-model",List.of(new EntitySpec(shape,List.of(new FieldSpec("label",Type.STRING,true,false))))),
                        List.of(new EntityRules(shape,List.of(new RuleSpec("label","name",Op.COPY,AbsentPolicy.ERROR,AbsentPolicy.ERROR)))));
                String body=json.writeValueAsString(draft),params=WITH_MODE+"&current="+enrolled.get("mappingVersion").asText();
                assertEquals(400,sendJson(client,api+"mapping/preview?"+params,other,body,null).statusCode());
                var preview=ok(json,sendJson(client,api+"mapping/preview?"+params,owner,body,null));
                assertFalse(preview.toString().contains("Notebook"));
                assertEquals(400,sendJson(client,api+"mapping/publish?"+params,owner,body,"invalid-token").statusCode());
                assertEquals(enrolled.get("mappingVersion").asText(),ok(json,send(client,api+"registry/routes","GET",owner,null)).get(0).get("mappingVersion").asText());
                var published=ok(json,sendJson(client,api+"mapping/publish?"+params,owner,body,preview.get("previewToken").asText()));
                // Active mapping changed -> stale published control pipeline must fail closed with 409 Conflict
                // and leave zero orphan UNCONFIRMED rows in eda_pipeline_run.
                assertEquals(409,sendJson(client,control+"/pipelines/"+driftPid+"/runs",owner,
                        "{\"requestId\":\""+UUID.randomUUID()+"\",\"version\":2}",null).statusCode());
                assertEquals(0,ok(json,send(client,control+"/pipelines/"+driftPid+"/runs","GET",owner,null)).size());
                var compiled=MappingDraftV1.encode(draft);assertEquals(compiled.digest(),published.get("mappingVersion").asText());
                var second=ok(json,send(client,api+"requests?"+WITH_MODE,"POST",owner,"p9-http-accept-00002"));
                assertEquals(2,second.get("sequence").asInt());
                var finish=ok(json,send(client,api+"requests/"+second.get("runId").asText()+"/resume?"+WITH_MODE+"&sequence=2&operation=EXECUTE","POST",owner,null));
                assertEquals("FINISHED",finish.get("terminalKind").asText());
                var usage=ok(json,send(client,api+"capacity?"+WITH_MODE,"GET",owner,null));
                assertEquals(1,usage.get("plans").asInt());
                assertEquals(1,usage.get("requests").asInt());
                assertEquals(2,usage.get("archivedRows").asInt());
                assertTrue(usage.get("archivedBytes").asLong()>0);
                assertEquals(403,send(client,api+"capacity?"+WITH_MODE,"GET",operator,null).statusCode());
                var actualMapped=new ReferenceFileTargetV2(target,binding.route(),false).inspect();
                assertEquals(2,actualMapped.successful());
                assertEquals(compiled.mapping().transform(expected).digest(),actualMapped.projection().digest());
                assertEquals("Notebook",actualMapped.projection().entries().values().iterator().next().payload().fields().get("label").value());
                var cpMapped=context.getBean(JdbcPlatformLedger.class).loadCheckpoint(binding.route());
                assertEquals(2,cpMapped.successfulSequence());assertEquals(actualMapped.projection().digest(),cpMapped.projection().digest());
                var lineage2=ok(json,send(client,api+"requests/"+second.get("runId").asText()+"/lineage?"+WITH_MODE+"&sequence=2","GET",owner,null));
                assertEquals(second.get("runId").asText(),lineage2.get("runId").asText());
                assertEquals(binding.route().laneId(),lineage2.get("laneId").asText());assertEquals(2,lineage2.get("sequence").asLong());
                assertEquals(binding.sourceVersion(),lineage2.get("sourceRegistrationVersion").asText());
                assertEquals(compiled.digest(),lineage2.get("mappingVersion").asText());
                assertEquals(expected.digest(),lineage2.get("sourceProjectionDigest").asText());
                assertEquals(expected.digest(),lineage2.get("priorTargetProjectionDigest").asText());
                assertEquals(actualMapped.projection().digest(),lineage2.get("nextTargetProjectionDigest").asText());
                assertEquals(actualMapped.projection().digest(),lineage2.get("committedProjectionDigest").asText());
                assertEquals(finish.get("receiptId").asText(),lineage2.get("receiptId").asText());
                assertEquals(lineage,ok(json,send(client,api+"requests/"+frozen.get("runId").asText()+"/lineage?"+WITH_MODE+"&sequence=1","GET",owner,null)));
                var old=ok(json,send(client,api+"requests/"+frozen.get("runId").asText()+"/resume?"+WITH_MODE+"&sequence=1&operation=EXECUTE","POST",owner,null));
                assertEquals(terminal.get("receiptId").asText(),old.get("receiptId").asText());
                var replay=ok(json,send(client,api+"requests?"+WITH_MODE,"POST",owner,KEY));
                assertEquals(terminal,replay);
                var third=ok(json,send(client,api+"requests?"+WITH_MODE,"POST",owner,"p9-http-accept-00003"));
                assertEquals(3,third.get("sequence").asInt());
                var full=ok(json,send(client,api+"capacity?"+WITH_MODE,"GET",owner,null));
                assertTrue(full.get("warning").asBoolean());
            }
        }
    }
    private static HttpResponse<String> send(HttpClient client,String url,String method,String token,String key)throws Exception{
        var req=HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(90));
        if(token!=null)req.header("Authorization","Bearer "+token);if(key!=null)req.header("Idempotency-Key",key);
        return client.send(req.method(method,HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.ofString());
    }
    private static HttpResponse<String> sendJson(HttpClient client,String url,String token,String body,String preview)throws Exception{
        var req=HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(90)).header("Authorization","Bearer "+token)
                .header("Content-Type","application/json");
        if(preview!=null)req.header("X-Preview-Token",preview);
        return client.send(req.POST(HttpRequest.BodyPublishers.ofString(body)).build(),HttpResponse.BodyHandlers.ofString());
    }
    private static JsonNode ok(ObjectMapper mapper,HttpResponse<String> response)throws Exception{
        assertEquals(200,response.statusCode());return mapper.readTree(response.body());
    }
}
