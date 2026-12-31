package com.eda.mvp;

import com.eda.config.ApiSecurityProperties;
import com.eda.config.ApiSecurityProperties.Grant;
import com.eda.config.ApiSecurityProperties.Role;
import com.eda.config.ApiSecurityProperties.Token;
import com.eda.config.MvpProperties;
import com.eda.control.PipelineCenter;
import com.eda.control.PipelineCenter.Launch;
import com.eda.control.PipelineCenter.Pipeline;
import com.eda.delivery.protocol.ReceiverProtocol;
import com.eda.product.BusinessTaskOccurrence;
import com.eda.product.BusinessTaskOccurrence.Identity;
import com.eda.product.BusinessTaskOccurrence.Schedule;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
@ConditionalOnProperty(prefix = "eda.mvp", name = "enabled", havingValue = "true")
public class MvpScheduleService {
    private static final Logger log = LoggerFactory.getLogger(MvpScheduleService.class);

    public record ScheduleRequest(boolean enabled, long intervalSeconds, long maxLatenessSeconds) {
        public ScheduleRequest {
            if (intervalSeconds < 60 || intervalSeconds > 30L * 24 * 3600) {
                throw new IllegalArgumentException("intervalSeconds must be between 60 and 2592000");
            }
            if (maxLatenessSeconds <= 0 || maxLatenessSeconds > 30L * 24 * 3600) {
                throw new IllegalArgumentException("maxLatenessSeconds must be between 1 and 2592000");
            }
        }
    }

    public record ScheduleView(
            String pipelineId,
            boolean enabled,
            long anchorEpoch,
            long intervalSeconds,
            long maxLatenessSeconds,
            String serviceActor,
            Long lastOccurrenceEpoch,
            String lastRunId,
            String lastStatus,
            String updatedBy,
            OffsetDateTime updatedAt
    ) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final PipelineCenter pipelineCenter;
    private final ApiSecurityProperties security;
    private final MvpProperties mvpProps;
    private final boolean testProfileBypass;

    public MvpScheduleService(
            JdbcTemplate jdbc,
            PlatformTransactionManager txManager,
            PipelineCenter pipelineCenter,
            ApiSecurityProperties security,
            MvpProperties mvpProps,
            Environment env,
            @Value("${eda.fixture-mode:false}") boolean fixtureMode
    ) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txManager);
        this.pipelineCenter = pipelineCenter;
        this.security = security;
        this.mvpProps = mvpProps;
        this.testProfileBypass = fixtureMode && security.allowTestFixture() && env.acceptsProfiles(Profiles.of("test"));
    }

    private Pipeline findVisiblePipeline(Token actor, String pipelineId) {
        return pipelineCenter.findVisibleById(actor, pipelineId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "pipeline not found"));
    }

    public Optional<ScheduleView> get(Token actor, String pipelineId) {
        MvpAuth.requireReader(actor);
        findVisiblePipeline(actor, pipelineId);
        return jdbc.query("SELECT * FROM eda_pipeline_schedule WHERE pipeline_id = ?", this::readRow, pipelineId)
                .stream().findFirst();
    }

    public ScheduleView configure(Token actor, String pipelineId, ScheduleRequest req) {
        MvpAuth.requireAdmin(actor);
        // Prevent privilege escalation: configuring an automated schedule requires INGESTOR + OPERATOR too
        if (!actor.roles().contains(Role.INGESTOR) || !actor.roles().contains(Role.OPERATOR)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "configuring automated schedule requires SOURCE_ADMIN, INGESTOR, and OPERATOR roles");
        }
        Pipeline p = findVisiblePipeline(actor, pipelineId);
        if (req.enabled() && p.active() == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "publish pipeline before enabling schedule");
        }
        long nowSec = Instant.now().truncatedTo(ChronoUnit.SECONDS).getEpochSecond();
        // Validate directly through BusinessTaskOccurrence.Schedule contract
        new Schedule(Instant.ofEpochSecond(nowSec), req.intervalSeconds(), Duration.ofSeconds(req.maxLatenessSeconds()));

        try {
            tx.executeWithoutResult(st -> {
                int updated = jdbc.update("""
                        UPDATE eda_pipeline_schedule
                        SET enabled = ?, anchor_epoch = ?, interval_seconds = ?, max_lateness_seconds = ?,
                            service_actor = ?, updated_by = ?, updated_at = CURRENT_TIMESTAMP
                        WHERE pipeline_id = ?
                        """, req.enabled(), nowSec, req.intervalSeconds(), req.maxLatenessSeconds(),
                        actor.principalId(), actor.principalId(), pipelineId);
                if (updated == 0) {
                    jdbc.update("""
                            INSERT INTO eda_pipeline_schedule(
                                pipeline_id, enabled, anchor_epoch, interval_seconds, max_lateness_seconds,
                                service_actor, updated_by
                            ) VALUES (?, ?, ?, ?, ?, ?, ?)
                            """, pipelineId, req.enabled(), nowSec, req.intervalSeconds(),
                            req.maxLatenessSeconds(), actor.principalId(), actor.principalId());
                }
            });
        } catch (DuplicateKeyException dup) {
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
        return jdbc.queryForObject("SELECT * FROM eda_pipeline_schedule WHERE pipeline_id = ?", this::readRow, pipelineId);
    }

    @Scheduled(fixedDelayString = "${eda.mvp.scheduler-poll-ms:5000}")
    public void scheduledPoll() {
        if (!mvpProps.schedulerEnabled()) return;
        tickNow(Instant.now());
    }

    /** Deterministic schedule evaluation tick; safe across restarts and duplicate calls. */
    public int tickNow(Instant trustedNow) {
        long nowEpoch = trustedNow.getEpochSecond();
        List<ScheduleView> activeSchedules = jdbc.query(
                "SELECT * FROM eda_pipeline_schedule WHERE enabled = TRUE ORDER BY pipeline_id LIMIT 200",
                this::readRow);
        int triggered = 0;
        for (ScheduleView sched : activeSchedules) {
            if (nowEpoch < sched.anchorEpoch()) continue;
            long steps = (nowEpoch - sched.anchorEpoch()) / sched.intervalSeconds();
            long occurrenceEpoch = sched.anchorEpoch() + steps * sched.intervalSeconds();
            Instant occInstant = Instant.ofEpochSecond(occurrenceEpoch);

            Schedule contract = new Schedule(
                    Instant.ofEpochSecond(sched.anchorEpoch()),
                    sched.intervalSeconds(),
                    Duration.ofSeconds(sched.maxLatenessSeconds())
            );
            if (!contract.boundary(occInstant)) continue;
            if (Duration.between(occInstant, trustedNow).compareTo(contract.maxLateness()) > 0) {
                continue;
            }

            Identity identity = BusinessTaskOccurrence.scheduledIdentity(sched.pipelineId(), occInstant);
            Optional<Token> liveActorOpt = resolveLiveActor(sched.serviceActor());
            if (liveActorOpt.isEmpty()) {
                updateScheduleOutcome(sched.pipelineId(), occurrenceEpoch, null, "AUTH_REVOKED");
                continue;
            }
            Token liveActor = liveActorOpt.get();
            if (!liveActor.roles().contains(Role.INGESTOR) || !liveActor.roles().contains(Role.OPERATOR)) {
                updateScheduleOutcome(sched.pipelineId(), occurrenceEpoch, null, "AUTH_REVOKED");
                continue;
            }

            Optional<Pipeline> visibleOpt = pipelineCenter.findVisibleById(liveActor, sched.pipelineId());
            if (visibleOpt.isEmpty()) {
                if (pipelineCenter.existsActivePipelineRecord(sched.pipelineId())) {
                    updateScheduleOutcome(sched.pipelineId(), occurrenceEpoch, null, "AUTH_REVOKED");
                }
                continue;
            }
            Pipeline pipeline = visibleOpt.get();
            if (pipeline.active() == null) {
                continue;
            }

            UUID requestId = UUID.nameUUIDFromBytes(identity.key().getBytes(StandardCharsets.UTF_8));
            String taskVer = computeTaskVersion(pipeline.id(), pipeline.active(), contract.digest());
            String descDigest = computeDescriptorDigest(identity.key(), taskVer, liveActor.principalId());

            boolean claimed = claimOccurrence(identity.key(), pipeline.id(), occurrenceEpoch,
                    taskVer, descDigest, liveActor.principalId(), requestId.toString());
            if (!claimed) continue;

            try {
                var run = pipelineCenter.start(liveActor, pipeline.id(), new Launch(requestId, pipeline.active()));
                updateScheduleOutcome(pipeline.id(), occurrenceEpoch, run.id(), run.result().state());
                triggered++;
            } catch (RuntimeException failure) {
                log.warn("scheduled run failed for pipeline {}: {}", pipeline.id(), failure.getClass().getSimpleName());
                updateScheduleOutcome(pipeline.id(), occurrenceEpoch, requestId.toString(), "FAILED");
            }
        }
        return triggered;
    }

    private boolean claimOccurrence(String occurrenceKey, String pipelineId, long occurrenceEpoch,
                                    String taskVersion, String descriptorDigest, String actor, String requestId) {
        try {
            return Boolean.TRUE.equals(tx.execute(st -> {
                var exists = jdbc.queryForList(
                        "SELECT occurrence_key FROM eda_task_occurrence WHERE occurrence_key = ? OR (pipeline_id = ? AND occurrence_epoch = ?)",
                        String.class, occurrenceKey, pipelineId, occurrenceEpoch);
                if (!exists.isEmpty()) return false;
                jdbc.update("""
                        INSERT INTO eda_task_occurrence(
                            occurrence_key, pipeline_id, occurrence_epoch, task_version,
                            descriptor_digest, actor, request_id
                        ) VALUES (?, ?, ?, ?, ?, ?, ?)
                        """, occurrenceKey, pipelineId, occurrenceEpoch, taskVersion, descriptorDigest, actor, requestId);
                return true;
            }));
        } catch (DuplicateKeyException dup) {
            return false;
        }
    }

    private void updateScheduleOutcome(String pipelineId, long occurrenceEpoch, String runId, String status) {
        jdbc.update("""
                UPDATE eda_pipeline_schedule
                SET last_occurrence_epoch = ?, last_run_id = ?, last_status = ?, updated_at = CURRENT_TIMESTAMP
                WHERE pipeline_id = ?
                """, occurrenceEpoch, runId, status, pipelineId);
    }

    private Optional<Token> resolveLiveActor(String principalId) {
        if ("test-fixture".equals(principalId) && testProfileBypass) {
            return Optional.of(new Token("test-fixture", "0".repeat(64),
                    Set.of(Role.values()), List.of(new Grant("*", "*", "*"))));
        }
        List<Token> matching = security.tokens().stream()
                .filter(t -> t.principalId().equals(principalId))
                .toList();
        if (matching.isEmpty()) return Optional.empty();
        Set<Role> mergedRoles = EnumSet.noneOf(Role.class);
        List<Grant> mergedGrants = new ArrayList<>();
        for (Token t : matching) {
            mergedRoles.addAll(t.roles());
            mergedGrants.addAll(t.grants());
        }
        if (mergedRoles.isEmpty() || mergedGrants.isEmpty()) return Optional.empty();
        return Optional.of(new Token(principalId, matching.get(0).sha256(), mergedRoles, mergedGrants));
    }

    private static String computeTaskVersion(String pipelineId, int activeRev, String scheduleDigest) {
        var d = new ReceiverProtocol.Digester("eda-mvp-scheduled-task-v1");
        d.add(pipelineId);
        d.add(Integer.toString(activeRev));
        d.add(scheduleDigest);
        return d.finish();
    }

    private static String computeDescriptorDigest(String occurrenceKey, String taskVer, String actor) {
        var d = new ReceiverProtocol.Digester("eda-mvp-occurrence-desc-v1");
        d.add(occurrenceKey);
        d.add(taskVer);
        d.add(actor);
        return d.finish();
    }

    private ScheduleView readRow(ResultSet rs, int idx) throws SQLException {
        return new ScheduleView(
                rs.getString("pipeline_id"),
                rs.getBoolean("enabled"),
                rs.getLong("anchor_epoch"),
                rs.getLong("interval_seconds"),
                rs.getLong("max_lateness_seconds"),
                rs.getString("service_actor"),
                rs.getObject("last_occurrence_epoch", Long.class),
                rs.getString("last_run_id"),
                rs.getString("last_status"),
                rs.getString("updated_by"),
                rs.getObject("updated_at", OffsetDateTime.class)
        );
    }
}
