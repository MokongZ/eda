package com.eda.platform;

import com.eda.EdaApplication;
import com.eda.delivery.protocol.PlatformWireV2.*;
import com.eda.domain.enums.AccessMode;
import com.eda.domain.model.CanonicalTypedValue;
import com.eda.domain.model.CanonicalTypedValue.Type;
import com.eda.platform.PlatformPlanningV2.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.context.WebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.sql.*;
import java.time.Duration;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** Explicit disposable local PostgreSQL/Spring HTTP test. Ordinary office inventory only. */
@EnabledIfEnvironmentVariable(named="EDA_P6_HTTP_ACCEPTANCE",matches="true")
class PlatformP6HttpAcceptanceTest {
    private static final String S="p6-test-source",T="p6-test-target",SCOPE="inventory";
    private static final String SV="a".repeat(64),TV="b".repeat(64),MV="c".repeat(64);
    private static final Route ROUTE=new Route(S,SCOPE,AccessMode.BATCH,T,"p6-file-reference","partition1");
    private static final String QUERY="source="+S+"&scope="+SCOPE+"&mode=BATCH&target="+T;
    private static final String KEY="request-key-test-0001";
    @TempDir Path temporary;
    private static String env(String name){
        return Objects.requireNonNull(System.getenv(name),"missing "+name);
    }
    private static void sql(Connection c,String sql,Object... values)throws SQLException{
        try(PreparedStatement stmt=c.prepareStatement(sql)){
            for(int i=0;i<values.length;i++)stmt.setObject(i+1,values[i]);
            stmt.execute();
        }
    }
    private static void migrate(Connection c,Path path)throws Exception{
        StringBuilder script=new StringBuilder();
        for(String line:Files.readAllLines(path))if(!line.stripLeading().startsWith("--"))script.append(line).append('\n');
        for(String fragment:script.toString().split(";"))if(!fragment.isBlank())sql(c,fragment);
    }
    private static void provision(String url,String user,String password)throws Exception{
        if(!url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]{1,5}/eda_ref_[A-Za-z0-9_]{1,40}"))
            throw new IllegalArgumentException("disposable numeric-localhost eda_ref_* PostgreSQL only");
        try(Connection c=DriverManager.getConnection(url,user,password)){
            c.setAutoCommit(false);
            try{
                assertEquals("PostgreSQL",c.getMetaData().getDatabaseProductName());
                try(var stmt=c.createStatement();var rs=stmt.executeQuery("SELECT current_database(),current_schema()")){
                    assertTrue(rs.next());assertTrue(rs.getString(1).matches("eda_ref_[A-Za-z0-9_]{1,40}"));assertEquals("public",rs.getString(2));
                }
                try(var stmt=c.createStatement();var rs=stmt.executeQuery("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='public'")){
                    assertTrue(rs.next());assertEquals(0L,rs.getLong(1),"DB must be empty");
                }
                migrate(c,Path.of("docs/migrations/V2-P1-DRAFT.sql"));
                sql(c,"INSERT INTO eda_v2_schema_version VALUES(1,?,clock_timestamp())",JdbcPlatformLedger.SCHEMA_VERSION);
                sql(c,"INSERT INTO eda_v2_source_identity VALUES(?,?)",S,"BATCH");
                sql(c,"INSERT INTO eda_v2_source_registration VALUES(?,?,?,?,?)",S,SV,SV,"inventory-fixture","d".repeat(64));
                sql(c,"INSERT INTO eda_v2_target_identity VALUES(?,?,?)",T,ROUTE.physicalTargetId(),ROUTE.partition());
                sql(c,"INSERT INTO eda_v2_target_registration VALUES(?,?,?,?,?)",T,TV,TV,"v2","local-file");
                sql(c,"INSERT INTO eda_v2_route VALUES(?,?,?,?)",ROUTE.laneId(),S,SCOPE,T);
                sql(c,"INSERT INTO eda_v2_mapping_registration VALUES(?,?,?)",ROUTE.laneId(),MV,MV);
                sql(c,"INSERT INTO eda_v2_checkpoint VALUES(?,?,0,0,NULL,NULL,NULL,NULL,NULL,NULL,0,0)",ROUTE.laneId(),S);
                migrate(c,Path.of("docs/migrations/V2-P6-DRAFT.sql"));
                c.commit();
            }catch(Exception|Error e){c.rollback();throw e;}
        }
    }
    @TestConfiguration(proxyBeanMethods=false)
    static class ReferenceCatalog {
        @Bean Catalog catalog(@Value("${p6.test.target-root}") String root){
            var payload=ProjectionPayload.encode(Map.of("name",new CanonicalTypedValue(Type.STRING,"Notebook")));
            var projection=new Projection(List.of(new Entry(Key.resource("store","Item","N1"),payload)));
            var source=new SourceRegistration(S,SV,AccessMode.BATCH,Set.of(SCOPE),
                    scope->new FullReferenceObservation(S,scope,SV,1,"r1",projection));
            var target=new TargetRegistration(T,TV,ROUTE.physicalTargetId(),ROUTE.partition(),
                    new ReferenceFileTargetV2(Path.of(root),ROUTE,true));
            return new Catalog(List.of(new Binding(source,SCOPE,target,new MapperRegistration(MV,(k,v)->v))));
        }
    }
    @Test void actualHttpRequestToFrozenRunToAtomicFileAndCheckpoint()throws Exception{
        String url=env("EDA_REF_PG_URL"),user=env("EDA_REF_PG_USER"),password=env("EDA_REF_PG_PASSWORD");
        provision(url,user,password);
        String token=UUID.randomUUID().toString()+UUID.randomUUID();
        String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        Map<String,Object> props=new HashMap<>();
        props.put("spring.datasource.url",url);props.put("spring.datasource.driver-class-name","org.postgresql.Driver");
        props.put("spring.datasource.username",user);props.put("spring.datasource.password",password);
        props.put("server.address","127.0.0.1");props.put("server.port","0");
        props.put("eda.fixture-mode","true");props.put("eda.fixture-queue-auto","false");
        props.put("eda.platform-v2.enabled","true");props.put("eda.drop.auto-extract","false");props.put("eda.schedule.enabled","false");
        props.put("eda.security.allow-test-fixture","false");
        props.put("eda.security.tokens[0].principal-id","p6-test-user");props.put("eda.security.tokens[0].sha256",hash);
        props.put("eda.security.tokens[0].roles[0]","INGESTOR");props.put("eda.security.tokens[0].roles[1]","OPERATOR");
        props.put("eda.security.tokens[0].roles[2]","OBSERVER");props.put("eda.security.tokens[0].grants[0].source",S);
        props.put("eda.security.tokens[0].grants[0].scope",SCOPE);props.put("eda.security.tokens[0].grants[0].target",T);
        props.put("eda.snapshot.store-dir",temporary.resolve("snapshots").toString());
        props.put("eda.snapshot.drop-dir",temporary.resolve("drop").toString());
        props.put("p6.test.target-root",temporary.resolve("target").toString());
        StandardEnvironment environment=new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("p6-http-fixture",props));
        try(var context=new SpringApplicationBuilder(EdaApplication.class,ReferenceCatalog.class)
                .environment(environment).run()){
            int port=((WebServerApplicationContext)context).getWebServer().getPort();
            String base="http://127.0.0.1:"+port+"/api/platform/v2/requests";
            HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            ObjectMapper json=new ObjectMapper();
            assertEquals(401,send(client,base+"?"+QUERY,"POST",null,KEY).statusCode());
            assertEquals(404,send(client,base+"?"+QUERY.replace("scope=inventory","scope=outside"),"POST",token,KEY).statusCode());
            JsonNode accepted=ok(json,send(client,base+"?"+QUERY,"POST",token,KEY));
            assertEquals("FROZEN",accepted.get("state").asText());assertEquals(1,accepted.get("sequence").asLong());
            String id=accepted.get("runId").asText();
            assertEquals(id,ok(json,send(client,base+"/by-key?"+QUERY,"GET",token,KEY)).get("runId").asText());
            assertEquals(id,ok(json,send(client,base+"?"+QUERY,"POST",token,KEY)).get("runId").asText());
            var terminal=ok(json,send(client,base+"/"+id+"/resume?"+QUERY+"&sequence=1&operation=EXECUTE","POST",token,null));
            assertEquals("FINISHED",terminal.get("terminalKind").asText());assertEquals("TERMINAL",terminal.get("state").asText());
            assertEquals(terminal.get("receiptId").asText(),ok(json,send(client,base+"/"+id+"?"+QUERY+"&sequence=1","GET",token,null)).get("receiptId").asText());
            var cp=context.getBean(JdbcPlatformLedger.class).loadCheckpoint(ROUTE);
            assertEquals(1,cp.successfulSequence());assertEquals(1,cp.projection().entries().size());
            var actual=new ReferenceFileTargetV2(temporary.resolve("target"),ROUTE,false).inspect();
            assertEquals(1,actual.consumed());assertEquals(1,actual.successful());assertEquals(1,actual.terminalCount());
            assertEquals(cp.projection().digest(),actual.projection().digest());
            var delivered=actual.projection().entries().get(Key.resource("store","Item","N1").identity());
            assertNotNull(delivered);
            assertEquals("Notebook",delivered.payload().fields().get("name").value());
        }
    }
    private static HttpResponse<String> send(HttpClient client,String url,String method,String token,String key)throws Exception{
        var request=HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(90));
        if(token!=null)request.header("Authorization","Bearer "+token);
        if(key!=null)request.header("Idempotency-Key",key);
        return client.send(request.method(method,HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.ofString());
    }
    private static JsonNode ok(ObjectMapper json,HttpResponse<String> response)throws Exception{
        assertEquals(200,response.statusCode());
        return json.readTree(response.body());
    }
}
