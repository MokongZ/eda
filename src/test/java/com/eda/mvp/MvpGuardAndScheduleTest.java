package com.eda.mvp;

import com.eda.config.ApiSecurityProperties;
import com.eda.config.ApiSecurityProperties.Grant;
import com.eda.config.ApiSecurityProperties.Role;
import com.eda.config.ApiSecurityProperties.Token;
import com.eda.config.MvpProperties;
import com.eda.control.ExecutionPort;
import com.eda.control.PipelineCenter;
import com.eda.domain.enums.AccessMode;
import java.net.InetAddress;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.*;

class MvpGuardAndScheduleTest {
    private static InetAddress ip(String literal) {
        try {
            return InetAddress.getByName(literal);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    @Test void endpointGuardBlocksEmptyAllowlistMetadataIpAndUnlistedPorts() {
        var emptyGuard = new EndpointGuard(
                new MvpProperties(true, true, false, 5000, List.of(), Map.of()),
                true,
                k -> null
        );
        assertThrows(IllegalArgumentException.class, () -> emptyGuard.checkTcpEndpoint("127.0.0.1", 5432));

        var strictGuard = new EndpointGuard(
                new MvpProperties(true, true, false, 5000, List.of("127.0.0.1:5432", "[::1]:5433"), Map.of("DB_PASS", "secret-val")),
                true,
                k -> null
        );
        var pinnedV4 = assertDoesNotThrow(() -> strictGuard.checkTcpEndpoint("127.0.0.1", 5432));
        assertEquals("127.0.0.1", pinnedV4.dialUriHost());

        var pinnedV6 = assertDoesNotThrow(() -> strictGuard.checkTcpEndpoint("::1", 5433));
        assertEquals("[0:0:0:0:0:0:0:1]", EndpointGuard.formatUriHost(pinnedV6.pinnedAddress().getHostAddress()));
        assertDoesNotThrow(() -> strictGuard.checkHttpEndpoint("http", "[::1]", 5433));

        assertThrows(IllegalArgumentException.class, () -> strictGuard.checkTcpEndpoint("127.0.0.1", 8080));
        assertThrows(IllegalArgumentException.class, () -> strictGuard.checkTcpEndpoint("169.254.169.254", 80));
        assertThrows(IllegalArgumentException.class, () -> strictGuard.checkTcpEndpoint("0.0.0.0", 5432));
        assertThrows(IllegalArgumentException.class, () -> strictGuard.checkTcpEndpoint("0.0.0.1", 5432));
        assertEquals("secret-val", strictGuard.resolveSecret("DB_PASS"));
        assertThrows(IllegalArgumentException.class, () -> strictGuard.resolveSecret("lower_case_bad"));
        assertThrows(IllegalArgumentException.class, () -> strictGuard.resolveSecret("MISSING_SLOT"));
    }

    @Test void endpointGuardBlocksDnsRebindingAcrossIpv4CgnatIpv6UlaImdsAndNat64() {
        AtomicReference<InetAddress[]> resolvedRef = new AtomicReference<>();
        var guard = new EndpointGuard(
                new MvpProperties(true, false, false, 5000, List.of("api.partner.example:443"), Map.of()),
                false,
                k -> null,
                host -> resolvedRef.get()
        );

        // Global IP succeeds and pins the exact resolved InetAddress
        resolvedRef.set(new InetAddress[]{ip("93.184.216.34")});
        var ok = guard.checkHttpEndpoint("https", "api.partner.example", 443);
        assertEquals("93.184.216.34", ok.pinnedAddress().getHostAddress());

        // Plain HTTP to external host is always rejected
        assertThrows(IllegalArgumentException.class, () -> guard.checkHttpEndpoint("http", "api.partner.example", 443));

        // Every internal / metadata / special-purpose rebinding target must be rejected
        String[] rebindingTargets = {
                "127.0.0.1",
                "0.0.0.1",
                "10.0.0.8",
                "172.16.5.4",
                "192.168.1.10",
                "100.100.100.200",         // Alibaba Cloud CGNAT IMDS
                "169.254.169.254",         // AWS/GCP/Azure IPv4 IMDS
                "::ffff:169.254.169.254",  // IPv4-mapped IPv6 IMDS
                "::1",                     // IPv6 loopback
                "fd00:ec2::254",           // AWS IPv6 IMDS
                "fd12:3456:789a::1",       // RFC 4193 IPv6 ULA
                "fe80::1",                 // IPv6 link-local
                "64:ff9b::a9fe:a9fe",      // NAT64 wrapping 169.254.169.254
                "64:ff9b::0808:0808"       // NAT64 prefix
        };
        for (String target : rebindingTargets) {
            resolvedRef.set(new InetAddress[]{ip(target)});
            assertThrows(IllegalArgumentException.class,
                    () -> guard.checkHttpEndpoint("https", "api.partner.example", 443),
                    "expected DNS rebinding block for " + target);
        }
    }

    @Test void postgresAndRestConfigsRejectInjectionTraversalBadHostsAndOversizedPaths() {
        assertThrows(IllegalArgumentException.class, () -> new PostgresJdbcSource.Config(
                "127.0.0.1", 5432, "eda;DROP TABLE x", "public", "t", List.of("id"), "u", "DB_PASS"
        ));
        assertThrows(IllegalArgumentException.class, () -> new PostgresJdbcSource.Config(
                "127.0.0.1", 5432, "eda", "public", "bad-table-name", List.of("id"), "u", "DB_PASS"
        ));
        assertThrows(IllegalArgumentException.class, () -> new PostgresJdbcSource.Config(
                "bad host/with/slash", 5432, "eda", "public", "tbl", List.of("id"), "u", "DB_PASS"
        ));
        assertThrows(IllegalArgumentException.class, () -> new RestJsonSource.Config(
                "http", "127.0.0.1", 8080, "/api/../secret", "", List.of("id"), RestJsonSource.AuthMode.NONE, null
        ));
        assertThrows(IllegalArgumentException.class, () -> new RestJsonSource.Config(
                "ftp", "127.0.0.1", 8080, "/api/items", "", List.of("id"), RestJsonSource.AuthMode.NONE, null
        ));
        // > 256 bytes path rejected up-front so PlatformWireV2.Key container limit is never exceeded
        assertThrows(IllegalArgumentException.class, () -> new RestJsonSource.Config(
                "https", "127.0.0.1", 8443, "/" + "a".repeat(260), "", List.of("id"), RestJsonSource.AuthMode.NONE, null
        ));
    }

    @Test void scheduleServiceDeduplicatesWindowMergesPrincipalGrantsAndRevokesRemovedActors() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:sched_test_" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("db/schema.sql")).execute(ds);

        JdbcTemplate jdbc = new JdbcTemplate(ds);
        DataSourceTransactionManager txMgr = new DataSourceTransactionManager(ds);
        AtomicInteger executions = new AtomicInteger();

        ExecutionPort fakeMvpPort = new ExecutionPort() {
            @Override public String id() { return "mvp-v1"; }
            @Override public List<Choice> choices(Token actor) {
                return actor.allows("src-a", "domain_a", "item")
                        ? List.of(new Choice("mvp-v1", "src-a", "domain_a", AccessMode.BATCH, "item"))
                        : List.of();
            }
            @Override public String resolve(Token actor, Route r) {
                if (!actor.allows(r.source(), r.scope(), r.target())) throw new IllegalArgumentException("denied");
                return "b".repeat(64);
            }
            @Override public Result start(Token actor, Route r, String expected, String key) {
                int seq = executions.incrementAndGet();
                return new Result("run-" + seq, (long) seq, "FINISHED");
            }
            @Override public Result inspect(Token actor, Route r, String nativeId, Long sequence) {
                return new Result(nativeId, sequence, "FINISHED");
            }
            @Override public Result recover(Token actor, Route r, String p, String key, String nativeId, Long seq, RecoveryAction act) {
                return inspect(actor, r, nativeId, seq);
            }
        };

        PipelineCenter center = new PipelineCenter(jdbc, txMgr, List.of(fakeMvpPort));
        Token admin = new Token("svc-scheduler", "1".repeat(64),
                Set.of(Role.SOURCE_ADMIN, Role.INGESTOR, Role.OPERATOR, Role.OBSERVER),
                List.of(new Grant("src-a", "domain_a", "item")));

        var draft = center.save(admin, null, new PipelineCenter.Draft(
                new ExecutionPort.Route("mvp-v1", "src-a", "domain_a", AccessMode.BATCH, "item"),
                "Scheduled Sync", "", 0));
        var published = center.transition(admin, draft.id(), 1, true);

        // Split roles/grants across two tokens sharing principalId="svc-scheduler" to verify live grant merging
        ApiSecurityProperties liveSec = new ApiSecurityProperties(false, List.of(
                new Token("svc-scheduler", "1".repeat(64), Set.of(Role.SOURCE_ADMIN, Role.OBSERVER, Role.INGESTOR),
                        List.of(new Grant("other", "other", "*"))),
                new Token("svc-scheduler", "2".repeat(64), Set.of(Role.OPERATOR),
                        List.of(new Grant("src-a", "domain_a", "item")))
        ));
        MvpProperties mvpProps = new MvpProperties(true, false, false, 5000, List.of(), Map.of());
        MvpScheduleService schedSvc = new MvpScheduleService(
                jdbc, txMgr, center, liveSec, mvpProps, new MockEnvironment(), false);

        var configured = schedSvc.configure(admin, published.id(),
                new MvpScheduleService.ScheduleRequest(true, 60, 120));
        Instant window1 = Instant.ofEpochSecond(configured.anchorEpoch() + 60);

        assertEquals(1, schedSvc.tickNow(window1));
        assertEquals(1, executions.get());
        // Duplicate poll in same window is deduplicated via eda_task_occurrence
        assertEquals(0, schedSvc.tickNow(window1.plusSeconds(15)));
        assertEquals(1, executions.get());

        // Now revoke route grant from svc-scheduler and verify next window records AUTH_REVOKED without executing
        ApiSecurityProperties revokedSec = new ApiSecurityProperties(false, List.of(
                new Token("svc-scheduler", "1".repeat(64), Set.of(Role.INGESTOR, Role.OPERATOR, Role.OBSERVER),
                        List.of(new Grant("ungranted-src", "other", "*")))
        ));
        MvpScheduleService revokedSchedSvc = new MvpScheduleService(
                jdbc, txMgr, center, revokedSec, mvpProps, new MockEnvironment(), false);

        Instant window2 = Instant.ofEpochSecond(configured.anchorEpoch() + 120);
        assertEquals(0, revokedSchedSvc.tickNow(window2));
        assertEquals(1, executions.get());
        assertEquals("AUTH_REVOKED", schedSvc.get(admin, published.id()).orElseThrow().lastStatus());
    }
}
