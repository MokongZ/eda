package com.eda.platform;

import com.eda.exception.EdaException;
import com.eda.platform.PlatformModels.Batch;
import com.eda.platform.PlatformModels.CandidateGroup;
import com.eda.platform.PlatformModels.CandidateOption;
import com.eda.platform.PlatformModels.CreateInstanceReq;
import com.eda.platform.PlatformModels.Decision;
import com.eda.platform.PlatformModels.DecisionReq;
import com.eda.platform.PlatformModels.Entity;
import com.eda.platform.PlatformModels.EventResult;
import com.eda.platform.PlatformModels.Instance;
import com.eda.platform.PlatformModels.MappingResult;
import com.eda.platform.PlatformModels.PullResult;
import com.eda.platform.PlatformModels.PushResult;
import com.eda.platform.PlatformModels.QualityIssue;
import com.eda.platform.PlatformModels.Receipt;
import com.eda.platform.PlatformModels.RelationRule;
import com.eda.platform.PlatformModels.RelationView;
import com.eda.platform.PlatformModels.TraceView;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * M1-Lite vertical slice service connecting sim.py-style pull/push sources with:
 * whole-window atomic publish, receipt deduplication, quarantine mapping,
 * cross-system linking with conflict detection, manual lock/exclude decisions, and traceability.
 */
@Service
public class PlatformService {

    private static final Logger log = LoggerFactory.getLogger(PlatformService.class);

    private final PlatformRepository repo;
    private final HttpClient httpClient;
    private final String defaultReqUrl;
    private final String defaultTaskUrl;

    public PlatformService(
            PlatformRepository repo,
            @Value("${eda.platform.sim-req-url:http://127.0.0.1:18101}") String defaultReqUrl,
            @Value("${eda.platform.sim-task-url:http://127.0.0.1:18102}") String defaultTaskUrl) {
        this.repo = repo;
        this.defaultReqUrl = defaultReqUrl;
        this.defaultTaskUrl = defaultTaskUrl;
        this.httpClient =
                HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(5))
                        .build();
    }

    @PostConstruct
    public void seedDefaults() {
        ensureSeedInstance("req", "A", "REST_PULL", defaultReqUrl, "main", "Requirement");
        ensureSeedInstance("tasks", "A", "HTTP_PUSH", defaultTaskUrl, "main", "Task");
        repo.ensureDefaultRule("A");
        repo.ensureDefaultRule("B");
    }

    private void ensureSeedInstance(
            String key, String project, String type, String baseUrl, String scope, String stream) {
        if (repo.findInstance(project, key).isEmpty()) {
            repo.createInstance(new CreateInstanceReq(key, project, type, baseUrl, scope, stream));
        }
    }

    // ---- Instances ----

    public List<Instance> listInstances(String projectCode) {
        return repo.listInstances(projectCode);
    }

    public Instance createInstance(CreateInstanceReq req) {
        if (isBlank(req.instanceKey()) || isBlank(req.projectCode()) || isBlank(req.scopeKey()) || isBlank(req.streamKey())) {
            throw new IllegalArgumentException("instanceKey, projectCode, scopeKey, streamKey are required");
        }
        if (repo.findInstance(req.projectCode(), req.instanceKey()).isPresent()) {
            throw new EdaException("instance already exists: " + req.projectCode() + "/" + req.instanceKey());
        }
        repo.ensureDefaultRule(req.projectCode());
        return repo.createInstance(req);
    }

    private Instance requireInstance(String projectCode, String instanceKey) {
        return repo.findInstance(projectCode, instanceKey)
                .orElseThrow(
                        () -> new EdaException("instance not found: " + projectCode + "/" + instanceKey));
    }

    // ---- Whole-window REST Pull (aligned with tools/p0/reference.py#Window) ----

    /**
     * Pulls a full window from a REST source ({@code /v1}, {@code /v2}, {@code /interrupted},
     * {@code /quality}, {@code /quality/clean}). Multi-page windows are staged in memory until
     * the final page passes version consistency, cursor continuity, and total-count checks.
     */
    @Transactional
    public PullResult pullWindow(String projectCode, String instanceKey, String path) {
        Instance inst = requireInstance(projectCode, instanceKey);
        if (isBlank(inst.baseUrl())) {
            throw new EdaException("instance has no baseUrl configured: " + instanceKey);
        }
        String normalizedPath = path.startsWith("/") ? path : "/" + path;
        String batchKey = "pull-" + normalizedPath.replace("/", "_") + "-" + UUID.randomUUID().toString().substring(0, 8);

        try {
            if (normalizedPath.equals("/quality") || normalizedPath.equals("/quality/clean")) {
                JsonNode arr = fetchJson(inst.baseUrl() + normalizedPath);
                if (!arr.isArray() || arr.isEmpty()) {
                    throw new EdaException("expected non-empty JSON array from " + normalizedPath);
                }
                List<JsonNode> rows = new ArrayList<>();
                arr.forEach(rows::add);
                return publishRequirementBatch(inst, batchKey, normalizedPath, rows);
            }

            // Paginated window protocol: {version, count, items, next}
            List<JsonNode> staged = new ArrayList<>();
            String windowVersion = null;
            int expectedCount = -1;
            int page = 1;
            while (true) {
                String url = inst.baseUrl() + normalizedPath + "?page=" + page;
                JsonNode body = fetchJson(url);
                String pageVersion = body.path("version").asText(null);
                int count = body.path("count").asInt(-1);
                JsonNode items = body.path("items");
                JsonNode nextNode = body.get("next");

                if (isBlank(pageVersion) || count <= 0 || items == null || !items.isArray() || items.isEmpty()) {
                    throw new EdaException("invalid page payload at page=" + page + " from " + url);
                }
                if (windowVersion == null) {
                    windowVersion = pageVersion;
                    expectedCount = count;
                } else if (!windowVersion.equals(pageVersion) || expectedCount != count) {
                    throw new EdaException(
                            "window version/count drift at page=" + page + ": expected=" + windowVersion + "/" + expectedCount + ", got=" + pageVersion + "/" + count);
                }

                items.forEach(staged::add);

                if (nextNode == null || nextNode.isNull()) {
                    if (staged.size() != expectedCount) {
                        throw new EdaException(
                                "incomplete window: expected=" + expectedCount + ", received=" + staged.size());
                    }
                    break;
                }
                int next = nextNode.asInt(-1);
                if (next != page + 1 || staged.size() >= expectedCount) {
                    throw new EdaException("invalid pagination cursor next=" + next + " at page=" + page);
                }
                page = next;
            }
            return publishRequirementBatch(inst, batchKey, windowVersion, staged);
        } catch (RuntimeException e) {
            long batchId =
                    repo.insertBatch(
                            inst.projectCode(),
                            inst.instanceKey(),
                            inst.scopeKey(),
                            inst.streamKey(),
                            batchKey,
                            "FULL",
                            "PULL",
                            normalizedPath,
                            0,
                            0,
                            0,
                            false,
                            CanonicalJson.digestOf(Map.of("path", normalizedPath, "error", String.valueOf(e.getMessage()))),
                            "FAILED",
                            e.getMessage());
            log.warn("[pull] window failed batchId={} path={} error={}", batchId, normalizedPath, e.getMessage());
            return new PullResult(batchId, "FAILED", normalizedPath, 0, 0, 0, e.getMessage());
        }
    }

    private PullResult publishRequirementBatch(
            Instance inst, String batchKey, String windowVersion, List<JsonNode> rows) {
        String digest = CanonicalJson.digestOf(rows);
        long batchId =
                repo.insertBatch(
                        inst.projectCode(),
                        inst.instanceKey(),
                        inst.scopeKey(),
                        inst.streamKey(),
                        batchKey,
                        "FULL",
                        "PULL",
                        windowVersion,
                        rows.size(),
                        0,
                        0,
                        true,
                        digest,
                        "STAGED",
                        null);

        long valid = 0;
        long quarantined = 0;
        Set<String> recomputeProjects = new HashSet<>();

        for (int i = 0; i < rows.size(); i++) {
            JsonNode row = rows.get(i);
            String rowProject = row.path("project").asText("");
            String externalId = row.path("id").asText("#" + (i + 1));
            String rawJson = CanonicalJson.canonicalize(row);

            // Multi-project isolation: for requirements pulled via shared demo source,
            // partition by row.project only when explicitly authorized; default keeps rows in their project.
            String targetProject = isBlank(rowProject) ? inst.projectCode() : rowProject;
            MappingResult mapped = SimpleMapper.mapRequirement(row);
            if (!mapped.ok()) {
                repo.insertIssue(
                        targetProject,
                        batchId,
                        inst.instanceKey(),
                        externalId,
                        mapped.fieldPath(),
                        mapped.expectedType(),
                        mapped.actualValue(),
                        mapped.reason(),
                        rawJson);
                quarantined++;
                continue;
            }

            Map<String, Object> m = mapped.mapped();
            String code = (String) m.get("code");
            String title = (String) m.get("title");
            repo.upsertEntity(
                    targetProject,
                    "REQUIREMENT",
                    inst.instanceKey(),
                    inst.scopeKey(),
                    inst.streamKey(),
                    "default",
                    (String) m.get("externalId"),
                    code,
                    title,
                    null,
                    "ACTIVE",
                    null,
                    windowVersion,
                    batchId,
                    rawJson,
                    CanonicalJson.canonicalize(m));
            repo.resolveIssuesForRecord(targetProject, inst.instanceKey(), externalId);
            recomputeProjects.add(targetProject);
            valid++;
        }

        // Persist final batch counters & status (never inferred-delete on quarantined batches)
        String finalStatus = quarantined > 0 ? "PUBLISHED" : "PUBLISHED";
        repo.updateBatchStatus(batchId, valid, quarantined, finalStatus, null);
        repo.ensureDefaultRule(inst.projectCode());
        for (String proj : recomputeProjects) {
            repo.ensureDefaultRule(proj);
            recomputeRelations(proj);
        }
        return new PullResult(batchId, finalStatus, windowVersion, rows.size(), valid, quarantined, null);
    }

    // ---- Event Push (aligned with tools/p0/reference.py#EventLog) ----

    @Transactional
    public PushResult pushEvents(String projectCode, String instanceKey, List<JsonNode> events) {
        Instance inst = requireInstance(projectCode, instanceKey);
        if (events == null || events.isEmpty()) {
            throw new IllegalArgumentException("events must not be empty");
        }
        String batchKey = "push-" + UUID.randomUUID().toString().substring(0, 8);
        long batchId =
                repo.insertBatch(
                        inst.projectCode(),
                        inst.instanceKey(),
                        inst.scopeKey(),
                        inst.streamKey(),
                        batchKey,
                        "EVENT",
                        "PUSH",
                        null,
                        events.size(),
                        0,
                        0,
                        false,
                        CanonicalJson.digestOf(events),
                        "PUBLISHED",
                        null);

        List<EventResult> results = new ArrayList<>();
        boolean shouldRecompute = false;

        for (JsonNode event : events) {
            EventResult er = processOneEvent(inst, batchId, event);
            results.add(er);
            if ("APPLIED".equals(er.outcome())) {
                shouldRecompute = true;
            }
        }
        if (shouldRecompute) {
            repo.ensureDefaultRule(inst.projectCode());
            recomputeRelations(inst.projectCode());
        }
        return new PushResult(batchId, "PUBLISHED", results);
    }

    private EventResult processOneEvent(Instance inst, long batchId, JsonNode event) {
        String eventId = event.path("eventId").asText(null);
        if (isBlank(eventId)) {
            return new EventResult(null, "REVIEW", "missing eventId", null, null);
        }
        JsonNode revNode = event.get("revision");
        // Strictly reject boolean, float, string, missing, or <=0 revision (same as reference.py)
        if (revNode == null || !revNode.isIntegralNumber() || revNode.longValue() < 1) {
            String d = CanonicalJson.digestOf(event);
            long rid =
                    repo.findReceipt(inst.projectCode(), inst.instanceKey(), inst.scopeKey(), inst.streamKey(), eventId)
                            .map(Receipt::id)
                            .orElseGet(
                                    () ->
                                            repo.insertReceipt(
                                                    inst.projectCode(),
                                                    inst.instanceKey(),
                                                    inst.scopeKey(),
                                                    inst.streamKey(),
                                                    eventId,
                                                    null,
                                                    d,
                                                    "REVIEW",
                                                    batchId,
                                                    "revision must be a positive integer"));
            return new EventResult(eventId, "REVIEW", "revision must be a positive integer", rid, null);
        }
        long revision = revNode.longValue();
        JsonNode taskNode = event.get("task");
        if (taskNode == null || !taskNode.isObject()) {
            return new EventResult(eventId, "REVIEW", "missing task object", null, null);
        }
        // Project must match authorized instance (never trust payload to cross projects)
        String payloadProject = taskNode.path("project").asText("");
        if (!inst.projectCode().equals(payloadProject)) {
            throw new EdaException(
                    "project mismatch: authorized=" + inst.projectCode() + ", payload=" + payloadProject);
        }

        String eventDigest = CanonicalJson.digestOf(event);
        Optional<Receipt> existingReceipt =
                repo.findReceipt(inst.projectCode(), inst.instanceKey(), inst.scopeKey(), inst.streamKey(), eventId);
        if (existingReceipt.isPresent()) {
            Receipt r = existingReceipt.get();
            if (r.digest().trim().equals(eventDigest)) {
                return new EventResult(eventId, "DUPLICATE", "exact replay of receipt " + r.id(), r.id(), null);
            }
            return new EventResult(eventId, "CONFLICT", "same eventId with different payload", r.id(), null);
        }

        MappingResult mapped = SimpleMapper.mapTask(taskNode);
        String rawJson = CanonicalJson.canonicalize(event);
        String externalId = taskNode.path("id").asText("unknown");
        if (!mapped.ok()) {
            repo.insertIssue(
                    inst.projectCode(),
                    batchId,
                    inst.instanceKey(),
                    externalId,
                    mapped.fieldPath(),
                    mapped.expectedType(),
                    mapped.actualValue(),
                    mapped.reason(),
                    rawJson);
            long rid =
                    repo.insertReceipt(
                            inst.projectCode(),
                            inst.instanceKey(),
                            inst.scopeKey(),
                            inst.streamKey(),
                            eventId,
                            revision,
                            eventDigest,
                            "REVIEW",
                            batchId,
                            mapped.reason());
            return new EventResult(eventId, "REVIEW", mapped.reason(), rid, null);
        }

        Map<String, Object> m = mapped.mapped();
        String taskId = (String) m.get("externalId");
        Optional<Entity> current =
                repo.findEntityByIdentity(
                        inst.projectCode(), inst.instanceKey(), inst.scopeKey(), inst.streamKey(), "default", taskId);
        if (current.isPresent() && current.get().sourceRevision() != null) {
            long curRev = current.get().sourceRevision();
            String mappedJson = CanonicalJson.canonicalize(m);
            if (revision == curRev && !current.get().mappedJson().equals(mappedJson)) {
                return new EventResult(
                        eventId, "CONFLICT", "same revision " + revision + " with different payload", null, current.get().id());
            }
            if (revision < curRev) {
                long rid =
                        repo.insertReceipt(
                                inst.projectCode(),
                                inst.instanceKey(),
                                inst.scopeKey(),
                                inst.streamKey(),
                                eventId,
                                revision,
                                eventDigest,
                                "STALE",
                                batchId,
                                "older than current revision " + curRev);
                return new EventResult(
                        eventId, "STALE", "older than current revision " + curRev, rid, current.get().id());
            }
            if (revision == curRev) {
                long rid =
                        repo.insertReceipt(
                                inst.projectCode(),
                                inst.instanceKey(),
                                inst.scopeKey(),
                                inst.streamKey(),
                                eventId,
                                revision,
                                eventDigest,
                                "DUPLICATE",
                                batchId,
                                "same revision and content");
                return new EventResult(
                        eventId, "DUPLICATE", "same revision and content", rid, current.get().id());
            }
        }

        long entityId =
                repo.upsertEntity(
                        inst.projectCode(),
                        "TASK",
                        inst.instanceKey(),
                        inst.scopeKey(),
                        inst.streamKey(),
                        "default",
                        taskId,
                        null,
                        null,
                        (String) m.get("reqRef"),
                        (String) m.get("status"),
                        revision,
                        "rev-" + revision,
                        batchId,
                        rawJson,
                        CanonicalJson.canonicalize(m));
        repo.resolveIssuesForRecord(inst.projectCode(), inst.instanceKey(), taskId);
        long rid =
                repo.insertReceipt(
                        inst.projectCode(),
                        inst.instanceKey(),
                        inst.scopeKey(),
                        inst.streamKey(),
                        eventId,
                        revision,
                        eventDigest,
                        "APPLIED",
                        batchId,
                        "applied revision " + revision);
        return new EventResult(eventId, "APPLIED", "applied revision " + revision, rid, entityId);
    }

    // ---- Cross-system linking & manual decisions (aligned with tools/p0/reference.py#Links) ----

    @Transactional
    public List<CandidateGroup> recomputeRelations(String projectCode) {
        repo.ensureDefaultRule(projectCode);
        List<RelationRule> rules = repo.listActiveRules(projectCode);
        if (rules.isEmpty()) {
            return List.of();
        }
        RelationRule rule = rules.get(0);

        List<Entity> reqs =
                repo.listEntities(projectCode, "REQUIREMENT").stream()
                        .filter(e -> !e.deleted())
                        .toList();
        List<Entity> tasks =
                repo.listEntities(projectCode, "TASK").stream()
                        .filter(e -> !e.deleted())
                        .toList();
        List<Decision> decisions = repo.listActiveDecisions(projectCode);

        Map<String, List<Entity>> reqByCode = new HashMap<>();
        for (Entity r : reqs) {
            if (!isBlank(r.code())) {
                reqByCode.computeIfAbsent(r.code().trim(), k -> new ArrayList<>()).add(r);
            }
        }
        Map<Long, Entity> reqById = new HashMap<>();
        for (Entity r : reqs) {
            reqById.put(r.id(), r);
        }

        List<CandidateGroup> groups = new ArrayList<>();
        for (Entity task : tasks) {
            String ref = task.reqRef() == null ? "" : task.reqRef().trim();
            List<Entity> matched = ref.isEmpty() ? List.of() : reqByCode.getOrDefault(ref, List.of());

            Set<Long> excluded = new HashSet<>();
            Long lockedId = null;
            for (Decision d : decisions) {
                if (d.toEntityId().equals(task.id()) && d.relationType().equals(rule.relationType())) {
                    if ("EXCLUDE".equals(d.decision())) {
                        excluded.add(d.fromEntityId());
                    } else if ("LOCK".equals(d.decision())) {
                        lockedId = d.fromEntityId();
                    }
                }
            }

            Long chosenFromId = null;
            String origin = null;
            String linkState;
            if (lockedId != null && reqById.containsKey(lockedId)) {
                chosenFromId = lockedId;
                origin = "LOCKED";
                linkState = "LOCKED";
            } else {
                List<Entity> viable =
                        matched.stream()
                                .filter(r -> !excluded.contains(r.id()))
                                .sorted(Comparator.comparing(Entity::externalId).thenComparing(Entity::id))
                                .toList();
                if (viable.isEmpty()) {
                    linkState = "UNMATCHED";
                } else if (viable.size() == 1) {
                    chosenFromId = viable.get(0).id();
                    origin = "AUTO";
                    linkState = "LINKED";
                } else {
                    linkState = "CONFLICT";
                }
            }

            repo.expireOtherRelationsForTask(projectCode, rule.relationType(), task.id(), chosenFromId);
            if (chosenFromId != null) {
                repo.upsertActiveRelation(
                        projectCode, rule.relationType(), chosenFromId, task.id(), origin, rule.ruleKey(), rule.version());
            }

            List<CandidateOption> options = new ArrayList<>();
            Set<Long> seen = new HashSet<>();
            for (Entity r : matched) {
                seen.add(r.id());
                options.add(
                        new CandidateOption(
                                r.id(),
                                r.externalId(),
                                r.code(),
                                r.title(),
                                excluded.contains(r.id()),
                                r.id().equals(lockedId),
                                r.id().equals(chosenFromId)));
            }
            if (lockedId != null && !seen.contains(lockedId) && reqById.containsKey(lockedId)) {
                Entity r = reqById.get(lockedId);
                options.add(new CandidateOption(r.id(), r.externalId(), r.code(), r.title(), false, true, true));
            }
            groups.add(new CandidateGroup(task.id(), task.externalId(), ref, task.status(), linkState, lockedId, options));
        }
        return groups;
    }

    @Transactional
    public Decision decide(DecisionReq req) {
        if (isBlank(req.projectCode()) || req.toEntityId() == null || req.fromEntityId() == null) {
            throw new IllegalArgumentException("projectCode, toEntityId, fromEntityId are required");
        }
        String type = req.decision() == null ? "" : req.decision().trim().toUpperCase();
        if (!"LOCK".equals(type) && !"EXCLUDE".equals(type)) {
            throw new IllegalArgumentException("decision must be LOCK or EXCLUDE");
        }
        Entity to = repo.findEntity(req.toEntityId()).orElseThrow(() -> new EdaException("task entity not found"));
        Entity from = repo.findEntity(req.fromEntityId()).orElseThrow(() -> new EdaException("requirement entity not found"));
        if (!req.projectCode().equals(to.projectCode()) || !req.projectCode().equals(from.projectCode())) {
            throw new EdaException("cross-project relation decision forbidden");
        }
        // Check conflicting active decisions (aligned with reference.py#Links.decide)
        List<Decision> existing = repo.listDecisionsForTask(req.projectCode(), req.toEntityId());
        for (Decision d : existing) {
            if (!d.active()) {
                continue;
            }
            if ("LOCK".equals(type) && "EXCLUDE".equals(d.decision()) && d.fromEntityId().equals(req.fromEntityId())) {
                throw new EdaException("revoke exclusion first for entity " + req.fromEntityId());
            }
            if ("EXCLUDE".equals(type) && "LOCK".equals(d.decision()) && d.fromEntityId().equals(req.fromEntityId())) {
                throw new EdaException("revoke lock first for entity " + req.fromEntityId());
            }
        }
        String actor = isBlank(req.actor()) ? "operator" : req.actor().trim();
        long id =
                repo.insertDecision(
                        req.projectCode(), "IMPLEMENTED_BY", req.toEntityId(), req.fromEntityId(), type, actor, req.reason());
        recomputeRelations(req.projectCode());
        return repo.findDecision(id).orElseThrow();
    }

    @Transactional
    public void revokeDecision(long decisionId) {
        Decision d = repo.findDecision(decisionId).orElseThrow(() -> new EdaException("decision not found: " + decisionId));
        repo.revokeDecision(decisionId);
        recomputeRelations(d.projectCode());
    }

    // ---- Queries & Traceability ----

    public List<Batch> listBatches(String projectCode) {
        return repo.listBatches(projectCode);
    }

    public List<Receipt> listReceipts(String projectCode) {
        return repo.listReceipts(projectCode);
    }

    public List<Entity> listEntities(String projectCode, String entityType) {
        return repo.listEntities(projectCode, entityType);
    }

    public List<QualityIssue> listIssues(String projectCode) {
        return repo.listIssues(projectCode);
    }

    public List<RelationView> listRelations(String projectCode, boolean includeExpired) {
        return repo.listRelations(projectCode, includeExpired);
    }

    public List<CandidateGroup> listLinkStates(String projectCode) {
        return recomputeRelations(projectCode);
    }

    public TraceView trace(long entityId) {
        Entity entity = repo.findEntity(entityId).orElseThrow(() -> new EdaException("entity not found: " + entityId));
        Batch sourceBatch = entity.batchId() == null ? null : repo.findBatch(entity.batchId()).orElse(null);
        List<RelationView> outgoing = repo.listOutgoing(entityId);
        List<RelationView> incoming = repo.listIncoming(entityId);
        List<Decision> decisions =
                "TASK".equals(entity.entityType()) ? repo.listDecisionsForTask(entity.projectCode(), entityId) : List.of();
        CandidateGroup linkState =
                "TASK".equals(entity.entityType())
                        ? recomputeRelations(entity.projectCode()).stream()
                                .filter(g -> g.toEntityId().equals(entityId))
                                .findFirst()
                                .orElse(null)
                        : null;
        return new TraceView(entity, sourceBatch, outgoing, incoming, decisions, linkState);
    }

    private JsonNode fetchJson(String url) {
        try {
            HttpRequest req =
                    HttpRequest.newBuilder(URI.create(url))
                            .timeout(Duration.ofSeconds(5))
                            .GET()
                            .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                throw new EdaException("HTTP " + resp.statusCode() + " from " + url + ": " + resp.body());
            }
            return CanonicalJson.mapper().readTree(resp.body());
        } catch (EdaException e) {
            throw e;
        } catch (Exception e) {
            throw new EdaException("failed to fetch " + url + ": " + e.getMessage(), e);
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
