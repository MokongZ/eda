package com.eda.platform;

import com.eda.EdaApplication;
import com.eda.mvp.MvpScheduleService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.File;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.context.WebServerApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Stage 2 MVP full-loop acceptance test on disposable PostgreSQL 17 + local PLM REST server:
 * verifies zero-code ERP(PG) + PLM(REST) onboarding, visual mapping (trim/decimal/dictionary),
 * cross-system 1:N association, scheduled occurrence deduplication, incremental source mutation
 * (update + insert + delete), and dual-side scope authorization on /api/data/**.
 */
@EnabledIfEnvironmentVariable(named = "EDA_STAGE2_PG_ACCEPTANCE", matches = "true")
class Stage2MvpPgAcceptanceTest {
    @TempDir Path tempRoot;

    private static String env(String key) {
        return Objects.requireNonNull(System.getenv(key), "missing " + key);
    }

    private static String sha256(String raw) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(raw.getBytes(StandardCharsets.UTF_8)));
    }

    private static void sql(Connection c, String sql, Object... values) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) ps.setObject(i + 1, values[i]);
            ps.execute();
        }
    }

    private static void migrate(Connection c, String file) throws Exception {
        StringBuilder buf = new StringBuilder();
        for (String line : Files.readAllLines(Path.of("docs/migrations", file))) {
            if (!line.stripLeading().startsWith("--")) buf.append(line).append('\n');
        }
        for (String stmt : buf.toString().split(";")) {
            if (!stmt.isBlank()) sql(c, stmt);
        }
    }

    private static void provisionAndSeedErp(String url, String user, String pass) throws Exception {
        if (!url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]{1,5}/eda_ref_[A-Za-z0-9_]{1,40}")) {
            throw new IllegalArgumentException("disposable localhost eda_ref_* PostgreSQL only");
        }
        try (Connection c = DriverManager.getConnection(url, user, pass)) {
            c.setAutoCommit(false);
            try {
                migrate(c, "V2-STAGE1-CONTROL-DRAFT.sql");
                migrate(c, "V2-STAGE2-MVP-DRAFT.sql");
                // Simulated external ERP schema & material table in the disposable PG instance
                sql(c, "CREATE SCHEMA erp_sim");
                sql(c, """
                        CREATE TABLE erp_sim.erp_materials (
                            material_code VARCHAR(64) PRIMARY KEY,
                            material_name VARCHAR(200) NOT NULL,
                            unit_price_text VARCHAR(64) NOT NULL,
                            active_flag BOOLEAN NOT NULL
                        )
                        """);
                sql(c, "INSERT INTO erp_sim.erp_materials VALUES ('MAT-1001', '  航空铝合金板  ', '128.50', TRUE)");
                sql(c, "INSERT INTO erp_sim.erp_materials VALUES ('MAT-1002', '钛合金紧固件', '45.00', TRUE)");
                sql(c, "INSERT INTO erp_sim.erp_materials VALUES ('MAT-1003', '退役旧垫片', '3.20', FALSE)");
                c.commit();
            } catch (Exception | Error e) {
                c.rollback();
                throw e;
            }
        }
    }

    @Test
    void fullErpPostgresAndPlmRestNoCodeMvpClosedLoop() throws Exception {
        String url = env("EDA_REF_PG_URL");
        String user = env("EDA_REF_PG_USER");
        String pass = env("EDA_REF_PG_PASSWORD");
        provisionAndSeedErp(url, user, pass);

        URI jdbcUri = URI.create(url.substring("jdbc:".length()));
        int pgPort = jdbcUri.getPort();
        String pgDb = jdbcUri.getPath().substring(1);

        String plmSecret = "plm-secret-" + UUID.randomUUID();
        String plmPayload = """
                {"items":[
                  {"part_no":"PRT-9001","part_title":"机翼主肋组件","mat_code":"MAT-1001","lifecycle_state":"REL"},
                  {"part_no":"PRT-9002","part_title":"舱门加强框","mat_code":"MAT-1001","lifecycle_state":"WIP"},
                  {"part_no":"PRT-9003","part_title":"连接螺栓总成","mat_code":"MAT-1002","lifecycle_state":"REL"}
                ]}
                """;

        HttpServer plmServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        plmServer.createContext("/api/plm/parts", exchange -> {
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            if (!("Bearer " + plmSecret).equals(auth) || !"GET".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(401, -1);
                exchange.close();
                return;
            }
            byte[] bytes = plmPayload.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        plmServer.start();
        int plmPort = plmServer.getAddress().getPort();

        try {
            String adminToken = UUID.randomUUID().toString();
            String erpOnlyToken = UUID.randomUUID().toString();

            Map<String, Object> p = new HashMap<>();
            p.put("spring.datasource.url", url);
            p.put("spring.datasource.username", user);
            p.put("spring.datasource.password", pass);
            p.put("spring.datasource.driver-class-name", "org.postgresql.Driver");
            p.put("spring.sql.init.mode", "never");
            p.put("server.address", "127.0.0.1");
            p.put("server.port", "0");
            p.put("eda.fixture-mode", "true");
            p.put("eda.fixture-queue-auto", "false");
            p.put("eda.drop.auto-extract", "false");
            p.put("eda.schedule.enabled", "false");
            p.put("eda.security.allow-test-fixture", "false");
            p.put("eda.mvp.enabled", "true");
            p.put("eda.mvp.allow-plain-loopback-http", "true");
            p.put("eda.mvp.scheduler-enabled", "false"); // deterministic tickNow verification below
            p.put("eda.mvp.allowed-endpoints[0]", "127.0.0.1:" + pgPort);
            p.put("eda.mvp.allowed-endpoints[1]", "127.0.0.1:" + plmPort);
            p.put("eda.mvp.credentials.ERP_DB_PASSWORD", pass);
            p.put("eda.mvp.credentials.PLM_API_TOKEN", plmSecret);
            p.put("eda.snapshot.store-dir", tempRoot.resolve("snapshots").toString());
            p.put("eda.snapshot.drop-dir", tempRoot.resolve("drop").toString());

            // Principal 0: full admin + operator + ingestor + observer on both erp and plm scopes
            p.put("eda.security.tokens[0].principal-id", "mvp-admin");
            p.put("eda.security.tokens[0].sha256", sha256(adminToken));
            String[] allRoles = {"SOURCE_ADMIN", "INGESTOR", "OPERATOR", "OBSERVER"};
            for (int i = 0; i < allRoles.length; i++) p.put("eda.security.tokens[0].roles[" + i + "]", allRoles[i]);
            p.put("eda.security.tokens[0].grants[0].source", "erp-pg");
            p.put("eda.security.tokens[0].grants[0].scope", "erp");
            p.put("eda.security.tokens[0].grants[0].target", "*");
            p.put("eda.security.tokens[0].grants[1].source", "plm-rest");
            p.put("eda.security.tokens[0].grants[1].scope", "plm");
            p.put("eda.security.tokens[0].grants[1].target", "*");

            // Principal 1: observer granted ONLY erp scope (must NOT see linked PLM parts!)
            p.put("eda.security.tokens[1].principal-id", "erp-only-reader");
            p.put("eda.security.tokens[1].sha256", sha256(erpOnlyToken));
            p.put("eda.security.tokens[1].roles[0]", "OBSERVER");
            p.put("eda.security.tokens[1].grants[0].source", "erp-pg");
            p.put("eda.security.tokens[1].grants[0].scope", "erp");
            p.put("eda.security.tokens[1].grants[0].target", "material");

            StandardEnvironment env = new StandardEnvironment();
            env.getPropertySources().addFirst(new MapPropertySource("stage2-mvp-test", p));

            try (var context = new SpringApplicationBuilder(EdaApplication.class).environment(env).run()) {
                String base = "http://127.0.0.1:" + ((WebServerApplicationContext) context).getWebServer().getPort();
                HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
                ObjectMapper json = new ObjectMapper();

                if ("true".equals(System.getenv("EDA_LIVE_BROWSER_E2E"))) {
                    // Drive the entire 10-step onboarding & association workflow through REAL Chrome!
                    String npx = Objects.requireNonNullElse(System.getenv("EDA_NPX_BIN"), "npx");
                    var pb = new ProcessBuilder(npx, "playwright", "test", "tests/mvp-live.spec.ts")
                            .directory(new File("frontend"))
                            .redirectErrorStream(true);
                    pb.environment().put("EDA_MVP_LIVE_BASE_URL", base);
                    pb.environment().put("EDA_MVP_LIVE_TOKEN", adminToken);
                    pb.environment().put("EDA_MVP_PG_PORT", Integer.toString(pgPort));
                    pb.environment().put("EDA_MVP_PG_DB", pgDb);
                    pb.environment().put("EDA_MVP_PG_USER", user);
                    pb.environment().put("EDA_MVP_PLM_PORT", Integer.toString(plmPort));
                    var proc = pb.start();
                    proc.getOutputStream().close();
                    String out = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                    assertEquals(0, proc.waitFor(), "Stage 2 MVP live browser E2E failed:\n" + out);
                } else {
                    // Programmatic HTTP configuration fallback when running without --live-browser
                    configureViaHttp(client, json, base, adminToken, pgPort, pgDb, user, plmPort);
                }

                // Step 10a: Verify Open Data Service REST API returns canonical + cross-system associated records
                JsonNode mat1001 = getJson(client, json, base + "/api/data/models/material/records/MAT-1001", adminToken);
                assertEquals("航空铝合金板", mat1001.at("/fields/name/value").asText());
                assertEquals("128.5", mat1001.at("/fields/unit_price/value").asText());
                assertEquals(2, mat1001.get("associations").size());
                assertEquals("PRT-9001", mat1001.at("/associations/0/linkedRecordId").asText());
                assertEquals("已发布", mat1001.at("/associations/0/fields/status/value").asText());
                assertEquals("PRT-9002", mat1001.at("/associations/1/linkedRecordId").asText());
                assertEquals("研制中", mat1001.at("/associations/1/fields/status/value").asText());

                // Step 10b: Dual-side authorization & least-privilege checks:
                // erp-only reader sees ONLY `material` in /api/data/models (no `part` schema leak),
                // sees 0 infra endpoints/credentials in /api/mvp/datasources, and sees MAT-1001 with 0 PLM links!
                JsonNode erpModelsCatalog = getJson(client, json, base + "/api/data/models", erpOnlyToken);
                assertEquals(1, erpModelsCatalog.size());
                assertEquals("material", erpModelsCatalog.at("/0/modelId").asText());
                assertEquals(404, send(client, base + "/api/data/models/part/records", "GET", erpOnlyToken, null).statusCode());

                JsonNode erpDsCatalog = getJson(client, json, base + "/api/mvp/datasources", erpOnlyToken);
                assertEquals(0, erpDsCatalog.get("allowedEndpoints").size());
                assertEquals(0, erpDsCatalog.get("credentialRefs").size());
                assertEquals(1, erpDsCatalog.get("datasources").size());

                JsonNode erpOnlyView = getJson(client, json, base + "/api/data/models/material/records/MAT-1001", erpOnlyToken);
                assertEquals("航空铝合金板", erpOnlyView.at("/fields/name/value").asText());
                assertEquals(0, erpOnlyView.get("associations").size());

                // Verify search matches decoded field values only (not raw JSON metadata keys like "DECIMAL" or "STRING")
                assertEquals(0, getJson(client, json, base + "/api/data/models/material/records?q=DECIMAL", adminToken).size());

                // Step 10c: Mutate external ERP PostgreSQL table (update MAT-1001, delete MAT-1003,
                // insert MAT-1004 AND special-character primary key MAT-2001/REV%1)
                // and trigger deterministic scheduled occurrence tick + deduplication check!
                try (Connection c = DriverManager.getConnection(url, user, pass)) {
                    sql(c, "UPDATE erp_sim.erp_materials SET unit_price_text = '135.00' WHERE material_code = 'MAT-1001'");
                    sql(c, "DELETE FROM erp_sim.erp_materials WHERE material_code = 'MAT-1003'");
                    sql(c, "INSERT INTO erp_sim.erp_materials VALUES ('MAT-1004', '复合材料蒙皮', '890.25', TRUE)");
                    sql(c, "INSERT INTO erp_sim.erp_materials VALUES ('MAT-2001/REV%1', '特殊斜杠主键件', '19.80', TRUE)");
                }

                MvpScheduleService scheduler = context.getBean(MvpScheduleService.class);
                Instant tickBoundary = Instant.now().plusSeconds(65);
                assertEquals(1, scheduler.tickNow(tickBoundary), "first tick in window must trigger scheduled run");
                assertEquals(0, scheduler.tickNow(tickBoundary), "duplicate tick in same UTC window must be deduplicated");

                JsonNode updated1001 = getJson(client, json, base + "/api/data/models/material/records/MAT-1001", adminToken);
                assertEquals("135", updated1001.at("/fields/unit_price/value").asText());
                assertEquals(2, updated1001.get("associations").size());

                assertEquals(404, send(client, base + "/api/data/models/material/records/MAT-1003", "GET", adminToken, null).statusCode());
                JsonNode added1004 = getJson(client, json, base + "/api/data/models/material/records/MAT-1004", adminToken);
                assertEquals("890.25", added1004.at("/fields/unit_price/value").asText());

                // Query recordId containing '/' and '%' via safe query-parameter endpoint
                JsonNode specialKeyRec = getJson(
                        client, json,
                        base + "/api/data/models/material/record?recordId=MAT-2001%2FREV%251",
                        adminToken
                );
                assertEquals("MAT-2001/REV%1", specialKeyRec.get("recordId").asText());
                assertEquals("19.8", specialKeyRec.at("/fields/unit_price/value").asText());

                // Step 10d: Disabling PLM datasource must immediately hide PLM records & cross-system links
                // and quarantine dependent association rule on re-evaluation
                JsonNode plmDisabled = postEmpty(client, json, base + "/api/mvp/datasources/plm-rest/disable?expected=2", adminToken);
                assertEquals("DISABLED", plmDisabled.get("action").asText());
                assertEquals(0, getJson(client, json, base + "/api/data/models/part/records", adminToken).size());
                JsonNode matAfterPlmDisable = getJson(client, json, base + "/api/data/models/material/records/MAT-1001", adminToken);
                assertEquals(0, matAfterPlmDisable.get("associations").size());
                JsonNode evalQuarantined = postEmpty(client, json, base + "/api/mvp/associations/erp-plm-mat-part/evaluate", adminToken);
                assertEquals("QUARANTINED", evalQuarantined.at("/latestSnapshot/status").asText());
                assertEquals("DEPENDENCY_DISABLED", evalQuarantined.at("/latestSnapshot/reason").asText());
            }
        } finally {
            plmServer.stop(0);
        }
    }

    private static void configureViaHttp(
            HttpClient client, ObjectMapper json, String base, String token,
            int pgPort, String pgDb, String pgUser, int plmPort
    ) throws Exception {
        postJson(client, json, base + "/api/mvp/datasources", token, """
                {"id":"erp-pg","scopeKey":"erp","kind":"POSTGRES_JDBC","title":"ERP 物料主数据库","description":"","resourceType":"ErpMaterialRow",
                 "postgres":{"host":"127.0.0.1","port":%d,"database":"%s","schema":"erp_sim","table":"erp_materials","primaryKeyColumns":["material_code"],"username":"%s","credentialRef":"ERP_DB_PASSWORD"},
                 "expected":0}
                """.formatted(pgPort, pgDb, pgUser));
        postEmpty(client, json, base + "/api/mvp/datasources/erp-pg/publish?expected=1", token);

        postJson(client, json, base + "/api/mvp/datasources", token, """
                {"id":"plm-rest","scopeKey":"plm","kind":"REST_JSON","title":"PLM 零部件接口","description":"","resourceType":"PlmPartJson",
                 "rest":{"scheme":"http","host":"127.0.0.1","port":%d,"path":"/api/plm/parts","itemsPointer":"/items","idFields":["part_no"],"authMode":"BEARER","credentialRef":"PLM_API_TOKEN"},
                 "expected":0}
                """.formatted(plmPort));
        postEmpty(client, json, base + "/api/mvp/datasources/plm-rest/publish?expected=1", token);

        postJson(client, json, base + "/api/mvp/models", token, """
                {"id":"material","title":"标准物料模型","description":"","resourceType":"Material","expected":0,
                 "fields":[{"name":"material_code","type":"STRING","required":true,"nullable":false},
                           {"name":"name","type":"STRING","required":true,"nullable":false},
                           {"name":"unit_price","type":"DECIMAL","required":true,"nullable":false}]}
                """);
        postEmpty(client, json, base + "/api/mvp/models/material/publish?expected=1", token);

        postJson(client, json, base + "/api/mvp/models", token, """
                {"id":"part","title":"标准零部件模型","description":"","resourceType":"Part","expected":0,
                 "fields":[{"name":"part_no","type":"STRING","required":true,"nullable":false},
                           {"name":"title","type":"STRING","required":true,"nullable":false},
                           {"name":"material_code","type":"STRING","required":true,"nullable":false},
                           {"name":"status","type":"STRING","required":true,"nullable":false}]}
                """);
        postEmpty(client, json, base + "/api/mvp/models/part/publish?expected=1", token);

        JsonNode erpAssembled = postJson(client, json, base + "/api/mvp/mappings/assemble", token, """
                {"datasourceId":"erp-pg","modelId":"material","pipelineTitle":"ERP 物料同步管道","pipelineDescription":"","autoPublishPipeline":true,
                 "rules":[{"targetField":"material_code","sourceField":"material_code","operation":"COPY","onMissing":"ERROR","onNull":"ERROR"},
                          {"targetField":"name","sourceField":"material_name","operation":"TRIM_ASCII","onMissing":"ERROR","onNull":"ERROR"},
                          {"targetField":"unit_price","sourceField":"unit_price_text","operation":"STRING_TO_DECIMAL","onMissing":"ERROR","onNull":"ERROR"}]}
                """);
        String erpPid = erpAssembled.at("/pipeline/id").asText();
        putJson(client, json, base + "/api/mvp/schedules/" + erpPid, token,
                "{\"enabled\":true,\"intervalSeconds\":60,\"maxLatenessSeconds\":300}");
        postJson(client, json, base + "/api/control/pipelines/" + erpPid + "/runs", token,
                "{\"requestId\":\"" + UUID.randomUUID() + "\",\"version\":2}");

        JsonNode plmAssembled = postJson(client, json, base + "/api/mvp/mappings/assemble", token, """
                {"datasourceId":"plm-rest","modelId":"part","pipelineTitle":"PLM 零部件同步管道","pipelineDescription":"","autoPublishPipeline":true,
                 "rules":[{"targetField":"part_no","sourceField":"part_no","operation":"COPY","onMissing":"ERROR","onNull":"ERROR"},
                          {"targetField":"title","sourceField":"part_title","operation":"COPY","onMissing":"ERROR","onNull":"ERROR"},
                          {"targetField":"material_code","sourceField":"mat_code","operation":"COPY","onMissing":"ERROR","onNull":"ERROR"},
                          {"targetField":"status","sourceField":"lifecycle_state","operation":"DICTIONARY","onMissing":"ERROR","onNull":"ERROR",
                           "dictionary":{"REL":"已发布","WIP":"研制中"}}]}
                """);
        String plmPid = plmAssembled.at("/pipeline/id").asText();
        postJson(client, json, base + "/api/control/pipelines/" + plmPid + "/runs", token,
                "{\"requestId\":\"" + UUID.randomUUID() + "\",\"version\":2}");

        postJson(client, json, base + "/api/mvp/associations", token, """
                {"id":"erp-plm-mat-part","title":"物料关联设计零部件","description":"",
                 "leftBindingId":"erp-pg__material","rightBindingId":"plm-rest__part",
                 "fieldPairs":[{"leftField":"material_code","rightField":"material_code"}],
                 "cardinality":"ONE_TO_MANY","missingPolicy":"ALLOW_UNMATCHED","unmatchedPolicy":"ALLOW_UNMATCHED"}
                """);
    }

    private static HttpResponse<String> send(HttpClient client, String url, String method, String token, String body) throws Exception {
        var req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(90));
        if (token != null) req.header("Authorization", "Bearer " + token);
        if (body != null) req.header("Content-Type", "application/json");
        var publisher = body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body);
        return client.send(req.method(method, publisher).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode getJson(HttpClient c, ObjectMapper m, String url, String token) throws Exception {
        var res = send(c, url, "GET", token, null);
        assertEquals(200, res.statusCode(), res.body());
        return m.readTree(res.body());
    }

    private static JsonNode postJson(HttpClient c, ObjectMapper m, String url, String token, String body) throws Exception {
        var res = send(c, url, "POST", token, body);
        assertEquals(200, res.statusCode(), res.body());
        return m.readTree(res.body());
    }

    private static JsonNode putJson(HttpClient c, ObjectMapper m, String url, String token, String body) throws Exception {
        var res = send(c, url, "PUT", token, body);
        assertEquals(200, res.statusCode(), res.body());
        return m.readTree(res.body());
    }

    private static JsonNode postEmpty(HttpClient c, ObjectMapper m, String url, String token) throws Exception {
        var res = send(c, url, "POST", token, null);
        assertEquals(200, res.statusCode(), res.body());
        return m.readTree(res.body());
    }
}
